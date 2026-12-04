package es.sebas1705.ilabs.demo

import es.sebas1705.ilabs.providers.CompletionRequest
import es.sebas1705.ilabs.providers.CompletionResponse
import es.sebas1705.ilabs.providers.ErrorKind
import es.sebas1705.ilabs.providers.HttpRequest
import es.sebas1705.ilabs.providers.HttpTransport
import es.sebas1705.ilabs.providers.Message
import es.sebas1705.ilabs.providers.Provider
import es.sebas1705.ilabs.providers.ProviderException
import es.sebas1705.ilabs.providers.Role
import es.sebas1705.ilabs.providers.TransportTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The Ollama backend of the NPC screen, the twin of `demos/web/src/npc/ollama.ts` (the scene README describes both). Not
 * part of the npc contract: each demo has its own adapter and its own tests.
 */
object NpcOllama {
    /** The host machine seen from the Android emulator (the web page uses `http://localhost:11434`). Editable on the screen. */
    const val DEFAULT_ENDPOINT = "http://10.0.2.2:11434"
    const val DEFAULT_MODEL = "qwen3:8b"

    /** A cold model load is slow. */
    const val TIMEOUT_MS = 120_000L

    /** Longest model name the screen accepts (after trimming). */
    const val MODEL_MAX = 100

    /**
     * The adapter's `format`: an object with required strings `say` and `action`. The action ids are not enumerated on
     * purpose, so the rules can still be seen rejecting a proposal.
     */
    val FORMAT: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("say") { put("type", "string") }
            putJsonObject("action") { put("type", "string") }
        }
        putJsonArray("required") {
            add("say")
            add("action")
        }
    }

    private fun wire(role: Role): String = when (role) {
        Role.SYSTEM -> "system"
        Role.USER -> "user"
        Role.ASSISTANT -> "assistant"
    }

    /** The exact request body: `{model, messages, stream, think, format, options}` in this key order, messages with only role and content. */
    fun body(model: String, messages: List<Message>): String = buildJsonObject {
        put("model", model)
        putJsonArray("messages") {
            for (m in messages) addJsonObject {
                put("role", wire(m.role))
                put("content", m.content)
            }
        }
        put("stream", false)
        put("think", false)
        put("format", FORMAT)
        putJsonObject("options") {
            put("temperature", 0.4)
            put("num_predict", 256)
        }
    }.toString()

    /**
     * `https://` for any host; `http://` only for `localhost`, `127.0.0.1` and `10.0.2.2` (the Android rule of the design,
     * which is the Assistant's gateway rule: same shape checks, no user, query or fragment). The value is trimmed with
     * [trimSpaces]; a refused character left anywhere ([isRefused]: a control, a no-break space, a BOM) makes it invalid.
     * With those gone, Kotlin's `trim()` and Java's ASCII-only `\s` behave like JavaScript's, so the web rule and this one
     * agree on every case of `demos/npc-scene/tests/endpoint-cases.json` (both test suites read it).
     */
    fun checkEndpoint(raw: String): EndpointCheck {
        val value = trimSpaces(raw)
        if (value.isEmpty()) return EndpointCheck.Empty
        if (value.any(::isRefused)) return EndpointCheck.Invalid
        return AssistantEndpoint.check(value)
    }

    /**
     * Refused anywhere in an endpoint: every control (C0, DEL, C1), the space and every other character that JavaScript's
     * `trim` or `\s` treats as white space (the BOM included). The same hand-written list as the web's `isRefusedInEndpoint`.
     */
    fun isRefused(c: Char): Boolean = c.code <= 0x20 || c.code in 0x7F..0x9F || isJsSpace(c)

    /** `{endpoint}/api/chat`, with the endpoint trimmed ([trimSpaces]) and its trailing slashes removed. */
    fun chatUrl(endpoint: String): String = trimSpaces(endpoint).trimEnd('/') + "/api/chat"

    /**
     * True for a model name the screen sends: after [trimSpaces], 1 to 100 UTF-16 code units, none of them U+0000-U+001F
     * or U+007F (C1 controls are allowed). The name is sent trimmed.
     */
    fun validModelName(raw: String): Boolean {
        val name = trimSpaces(raw)
        if (name.isEmpty() || name.length > MODEL_MAX) return false
        return name.none { it.code < 0x20 || it.code == 0x7f }
    }

    private fun isSpace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'

    /**
     * Trims only U+0020, U+0009, U+000A and U+000D (the JSON white space) from both ends. Every trim and blank check of
     * the adapter uses this set, as the web twin's `trimSpaces` does; Kotlin's `trim()` would also take a no-break space.
     */
    fun trimSpaces(s: String): String = s.trim(::isSpace)

    /** The white space JavaScript's `String.prototype.trim` and `\s` match (part of [isRefused]). */
    private fun isJsSpace(c: Char): Boolean = when (c) {
        '\t', '\n', '\u000B', '\u000C', '\r', ' ', '\u00A0', '\u1680', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000', '\uFEFF' -> true
        else -> c in '\u2000'..'\u200A'
    }
}

/**
 * The Ollama backend as a [Provider]. Status 200 with a JSON body whose `message.content` is a non-blank string is the
 * reply. 429 is `rate_limit`; any other status and any network failure `unavailable`; the timeout `timeout`; an
 * unreadable body (a leading byte order mark included), a 200 body over the transport's cap or an empty reply
 * `invalid_output`. The status is checked before the size, so an oversized error page keeps its status's kind. A cancellation of the caller is
 * not a provider error: it propagates, so `takeTurn` does not turn it into a fallback line.
 */
class OllamaProvider(
    private val endpoint: String,
    private val model: String,
    private val transport: HttpTransport,
    private val timeoutMs: Long = NpcOllama.TIMEOUT_MS,
) : Provider {
    override val id: String = ID

    override suspend fun complete(req: CompletionRequest): CompletionResponse {
        val response = try {
            transport.send(
                HttpRequest(
                    url = NpcOllama.chatUrl(endpoint),
                    headers = mapOf("content-type" to "application/json"),
                    body = NpcOllama.body(NpcOllama.trimSpaces(model), req.messages),
                    timeoutMs = timeoutMs,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: TransportTimeoutException) {
            throw ProviderException(ErrorKind.TIMEOUT)
        } catch (e: ResponseTooLargeException) {
            // The status decides first: an oversized error page is still the error it reports.
            throw ProviderException(statusKind(e.status) ?: ErrorKind.INVALID_OUTPUT)
        } catch (e: Exception) {
            throw ProviderException(ErrorKind.UNAVAILABLE)
        }
        statusKind(response.status)?.let { throw ProviderException(it) }
        val parsed = try {
            Json.parseToJsonElement(response.body)
        } catch (e: Exception) {
            throw ProviderException(ErrorKind.INVALID_OUTPUT)
        }
        val message = (parsed as? JsonObject)?.get("message") as? JsonObject
        val content = (message?.get("content") as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (content == null || NpcOllama.trimSpaces(content).isEmpty()) throw ProviderException(ErrorKind.INVALID_OUTPUT)
        return CompletionResponse(content, ID)
    }

    companion object {
        const val ID = "ollama"

        /** 429 is `rate_limit`, any other status but 200 `unavailable` (a redirect too: none is followed); 200 is null. */
        internal fun statusKind(status: Int): ErrorKind? = when (status) {
            200 -> null
            429 -> ErrorKind.RATE_LIMIT
            else -> ErrorKind.UNAVAILABLE
        }
    }
}
