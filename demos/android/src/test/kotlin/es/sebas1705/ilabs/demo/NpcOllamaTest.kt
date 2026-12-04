package es.sebas1705.ilabs.demo

import com.sun.net.httpserver.HttpServer
import es.sebas1705.ilabs.npc.TurnReason
import es.sebas1705.ilabs.npc.TurnSource
import es.sebas1705.ilabs.npc.initialState
import es.sebas1705.ilabs.npc.takeTurn
import es.sebas1705.ilabs.providers.CompletionRequest
import es.sebas1705.ilabs.providers.ErrorKind
import es.sebas1705.ilabs.providers.HttpResponse
import es.sebas1705.ilabs.providers.HttpTransport
import es.sebas1705.ilabs.providers.Message
import es.sebas1705.ilabs.providers.ProviderException
import es.sebas1705.ilabs.providers.Role
import es.sebas1705.ilabs.providers.TransportTimeoutException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NpcOllamaTest {
    private val messages = listOf(Message(Role.SYSTEM, "You are Maren."), Message(Role.USER, "Hola, ¿qué tal?"))

    private fun reply(content: Any?, status: Int = 200): Step {
        val c = when (content) {
            is String -> JsonPrimitive(content).toString()
            null -> "null"
            else -> content.toString()
        }
        return Step.Respond(HttpResponse(status, emptyMap(), """{"model":"qwen3:8b","message":{"role":"assistant","content":$c},"done":true}"""))
    }

    private fun provider(transport: HttpTransport) = OllamaProvider("http://localhost:11434/", " qwen3:8b ", transport)

    private fun kindOf(transport: HttpTransport): String = runBlocking {
        try {
            provider(transport).complete(CompletionRequest(messages))
            "ok"
        } catch (e: ProviderException) {
            e.kind.wire
        }
    }

    // ---- request ----

    @Test
    fun theRequestIsExactlyTheBodyOfTheDesignPostedToApiChatWithA120sTimeout() = runBlocking {
        val t = ScriptedTransport(reply("""{"say":"hi","action":"none"}"""))
        provider(t).complete(CompletionRequest(messages, 50))
        assertEquals(1, t.requests.size)
        val req = t.requests[0]
        assertEquals("http://localhost:11434/api/chat", req.url)
        assertEquals(mapOf("content-type" to "application/json"), req.headers)
        assertEquals(120_000L, req.timeoutMs)
        assertEquals(
            """{"model":"qwen3:8b","messages":[{"role":"system","content":"You are Maren."},{"role":"user","content":"Hola, ¿qué tal?"}],""" +
                """"stream":false,"think":false,"format":{"type":"object","properties":{"say":{"type":"string"},"action":{"type":"string"}},"required":["say","action"]},""" +
                """"options":{"temperature":0.4,"num_predict":256}}""",
            req.body,
        )
        assertEquals(
            """{"model":"m","messages":[],"stream":false,"think":false,"format":{"type":"object","properties":{"say":{"type":"string"},"action":{"type":"string"}},"required":["say","action"]},"options":{"temperature":0.4,"num_predict":256}}""",
            NpcOllama.body("m", emptyList()),
        )
    }

    @Test
    fun theEndpointIsJoinedWithoutDoubledSlashes() {
        assertEquals("https://h.example/ollama/api/chat", NpcOllama.chatUrl(" https://h.example/ollama// "))
        assertEquals("http://127.0.0.1:11434/api/chat", NpcOllama.chatUrl("http://127.0.0.1:11434"))
    }

    @Test
    fun onlyRoleAndContentOfEachMessageAreSentAndTheModelIsTrimmedOfJsonWhiteSpaceOnly() = runBlocking {
        val t = ScriptedTransport(reply("x"))
        OllamaProvider("http://localhost:11434", " \tqwen3:8b\r\n", t).complete(CompletionRequest(listOf(Message(Role.ASSISTANT, "c"))))
        val body = Json.parseToJsonElement(t.requests[0].body).jsonObject
        assertEquals("qwen3:8b", body.getValue("model").let { (it as JsonPrimitive).content })
        assertEquals(1, body.getValue("messages").jsonArray.size)
        assertEquals(setOf("role", "content"), body.getValue("messages").jsonArray[0].jsonObject.keys)
        // A no-break space is not trimmed (and the name is still valid): it is sent as it is.
        val nbsp = ScriptedTransport(reply("x"))
        OllamaProvider("http://localhost:11434", "\u00A0qwen3:8b", nbsp).complete(CompletionRequest(listOf(Message(Role.USER, "c"))))
        assertEquals("\u00A0qwen3:8b", (Json.parseToJsonElement(nbsp.requests[0].body).jsonObject.getValue("model") as JsonPrimitive).content)
    }

    // ---- reply mapping ----

    @Test
    fun aGood200ReplyIsMessageContent() = runBlocking {
        val r = provider(ScriptedTransport(reply("""{"say":"Hola","action":"none"}"""))).complete(CompletionRequest(messages))
        assertEquals("""{"say":"Hola","action":"none"}""", r.text)
        assertEquals("ollama", r.provider)
    }

    @Test
    fun everyStatusAndBodyMapsToItsKind() {
        val cases = listOf(
            status(429) to "rate_limit",
            status(500, """{"error":"boom"}""") to "unavailable",
            status(404, """{"error":"model not found"}""") to "unavailable",
            status(302) to "unavailable",
            status(0) to "unavailable",
            status(201) to "unavailable",
            status(200, "<html>") to "invalid_output",
            status(200, "") to "invalid_output",
            status(200, """{"done":true}""") to "invalid_output",
            status(200, """{"message":null}""") to "invalid_output",
            status(200, "[]") to "invalid_output",
            status(200, "\uFEFF" + """{"message":{"content":"x"}}""") to "invalid_output",
            reply("") to "invalid_output",
            reply("  \n ") to "invalid_output",
            reply(" \t\r\n") to "invalid_output",
            reply(42) to "invalid_output",
            reply(null) to "invalid_output",
        )
        for ((step, kind) in cases) assertEquals("$step", kind, kindOf(ScriptedTransport(step)))
        // Blank means only spaces, tabs and line breaks: a no-break space, a BOM or a control character is a (strange) reply.
        for (odd in listOf("\u00A0", "\uFEFF", "\u001F")) assertEquals("ok", kindOf(ScriptedTransport(reply(odd))))
    }

    @Test
    fun transportFailuresMapToTheirKindsAndTheStatusOfAnOversizedReplyComesFirst() {
        assertEquals("unavailable", kindOf(ScriptedTransport(Step.Fail(IOException("network failure")))))
        assertEquals("unavailable", kindOf(ScriptedTransport(Step.Fail(IOException("endpoint not allowed")))))
        assertEquals("timeout", kindOf(ScriptedTransport(Step.Fail(TransportTimeoutException("timeout")))))
        assertEquals("invalid_output", kindOf(ScriptedTransport(Step.Fail(ResponseTooLargeException(200)))))
        assertEquals("rate_limit", kindOf(ScriptedTransport(Step.Fail(ResponseTooLargeException(429)))))
        assertEquals("unavailable", kindOf(ScriptedTransport(Step.Fail(ResponseTooLargeException(500)))))
    }

    @Test
    fun aCancellationIsNotAProviderErrorAndPropagatesOutOfTakeTurn() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val gated = GatedTransport(gate, reply("x"))
        val call = async { provider(gated).complete(CompletionRequest(messages)) }
        while (gated.requests.isEmpty()) yield()
        call.cancel()
        try {
            call.await()
            fail("expected a cancellation")
        } catch (e: CancellationException) {
            // expected: the screen drops the turn
        }
        // The transport that cancels itself also stays a cancellation through the rules.
        val spec = SCENES.getValue(NpcLang.ES).spec
        val cancelling = HttpTransport { throw CancellationException("cancelled") }
        try {
            takeTurn(spec, initialState(spec), "Hola", provider(cancelling))
            fail("expected a cancellation")
        } catch (e: CancellationException) {
            // expected
        }
    }

    @Test
    fun behindTheRulesARealLookingReplyIsAModelTurnAndADownServerAFallbackTurn() = runBlocking {
        val spec = SCENES.getValue(NpcLang.EN).spec
        val turn = takeTurn(spec, initialState(spec), "Hello!", provider(ScriptedTransport(reply("""{"say":"Good day, traveller.","action":"none"}"""))))
        assertEquals(TurnSource.MODEL, turn.source)
        assertEquals("Good day, traveller.", turn.say)
        val failed = takeTurn(spec, initialState(spec), "Hello!", provider(ScriptedTransport(Step.Fail(IOException("down")))))
        assertEquals(TurnSource.FALLBACK, failed.source)
        assertEquals(TurnReason.PROVIDER_ERROR, failed.reason)
        assertEquals(ErrorKind.UNAVAILABLE, failed.errorKind)
        assertEquals(1, failed.attempts)
    }

    // ---- endpoint and model rules ----

    @Test
    fun theAndroidEndpointRuleAllowsHttpOnlyForLocalhostLoopbackAndTheEmulatorHost() {
        // The table both demos share (the web twin reads the same file).
        val cases = Json.parseToJsonElement(SCENE_FILES.read("tests/endpoint-cases.json")).jsonObject.getValue("cases").jsonArray.map {
            it.jsonObject.getValue("endpoint").jsonPrimitive.content to it.jsonObject.getValue("android").jsonPrimitive.content
        }
        assertTrue(cases.size >= 30)
        for ((endpoint, want) in cases) {
            val got = when (NpcOllama.checkEndpoint(endpoint)) {
                EndpointCheck.Empty -> "empty"
                EndpointCheck.Invalid -> "invalid"
                is EndpointCheck.Ok -> "ok"
            }
            assertEquals(endpoint, want, got)
        }
        assertEquals("http://h.example/api/chat", NpcOllama.chatUrl("\thttp://h.example/ "))
        assertEquals("http://10.0.2.2:11434", NpcOllama.DEFAULT_ENDPOINT)
        assertEquals("qwen3:8b", NpcOllama.DEFAULT_MODEL)
    }

    @Test
    fun modelNamesAreOneToOneHundredUtf16UnitsWithoutC0OrDel() {
        assertTrue(NpcOllama.validModelName("qwen3:8b"))
        assertTrue(NpcOllama.validModelName("  llama3.2:3b-instruct-q4_K_M "))
        assertFalse(NpcOllama.validModelName(""))
        assertFalse(NpcOllama.validModelName("   "))
        // Only spaces, tabs and line breaks are trimmed: a BOM or a no-break space is a (valid) character of the name.
        assertTrue(NpcOllama.validModelName("\uFEFF"))
        assertTrue(NpcOllama.validModelName("\u00A0"))
        assertTrue(NpcOllama.validModelName(" \tqwen\r\n"))
        assertTrue(NpcOllama.validModelName("a".repeat(100)))
        assertFalse(NpcOllama.validModelName("a".repeat(101)))
        assertFalse(NpcOllama.validModelName("😀".repeat(51)))
        assertFalse(NpcOllama.validModelName("qwen\n3"))
        assertFalse(NpcOllama.validModelName("qwen\u007F3"))
        // C1 controls are not refused, as on the web.
        assertTrue(NpcOllama.validModelName("qwen\u00853"))
    }

    // ---- the real transport against a local server ----

    @Test
    fun throughTheRealTransportTheStatusComesFirstAndAnOversized200IsRefused() = runBlocking {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val cap = UrlConnectionTransport.DEFAULT_MAX_BODY_BYTES
        server.createContext("/") { ex ->
            try {
                ex.requestBody.readBytes()
                val big = ByteArray(cap + 1) { 'x'.code.toByte() }
                when (ex.requestURI.path) {
                    "/big500/api/chat" -> { ex.sendResponseHeaders(500, 0); ex.responseBody.use { it.write(big) } }
                    "/big429/api/chat" -> { ex.sendResponseHeaders(429, 0); ex.responseBody.use { it.write(big) } }
                    "/big200/api/chat" -> { ex.sendResponseHeaders(200, 0); ex.responseBody.use { it.write(big) } }
                    else -> { ex.sendResponseHeaders(200, (cap + 1).toLong()); ex.responseBody.use { it.write(big, 0, 10) } }
                }
            } catch (_: IOException) {
            } finally {
                ex.close()
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            // The transport the screen uses: a reply that is not 200 is never read.
            val transport = UrlConnectionTransport(Dispatchers.IO, readNon200Bodies = false)
            assertEquals("", transport.send(es.sebas1705.ilabs.providers.HttpRequest("$base/big500/api/chat", emptyMap(), "{}", 10_000)).body)
            fun kind(path: String): String = runBlocking {
                try {
                    OllamaProvider("$base/$path", "m", transport).complete(CompletionRequest(messages))
                    "ok"
                } catch (e: ProviderException) {
                    e.kind.wire
                }
            }
            assertEquals("unavailable", kind("big500"))
            assertEquals("rate_limit", kind("big429"))
            assertEquals("invalid_output", kind("big200"))
            assertEquals("invalid_output", kind("declared"))
        } finally {
            server.stop(0)
        }
    }
}
