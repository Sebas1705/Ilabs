package es.sebas1705.ilabs.demo

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import es.sebas1705.ilabs.npc.Memory
import es.sebas1705.ilabs.npc.NpcErrorKind
import es.sebas1705.ilabs.npc.NpcException
import es.sebas1705.ilabs.npc.NpcState
import es.sebas1705.ilabs.npc.TurnReason
import es.sebas1705.ilabs.npc.TurnResult
import es.sebas1705.ilabs.npc.TurnSource
import es.sebas1705.ilabs.npc.initialState
import es.sebas1705.ilabs.npc.takeTurn
import es.sebas1705.ilabs.providers.CompletionRequest
import es.sebas1705.ilabs.providers.CompletionResponse
import es.sebas1705.ilabs.providers.ErrorKind
import es.sebas1705.ilabs.providers.HttpTransport
import es.sebas1705.ilabs.providers.Message
import es.sebas1705.ilabs.providers.Provider
import es.sebas1705.ilabs.providers.Role
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Where the character's lines come from. The order is the order of the choices on the screen. */
enum class NpcBackend { SCRIPTED, OLLAMA }

/** Why the last message gave no turn: the module refused the input (1 to 500 characters), or something unexpected failed. */
enum class NpcChatError { INPUT, UNEXPECTED }

/** The action whose availability the trust meter points at. */
const val NPC_KEY_ACTION = "give_key"

/**
 * One played turn as the screen shows it: the player's [input], the trust [before] and [after] it, and what the rules
 * did (the fields of the module's `TurnResult`, without its state).
 */
data class NpcTurnView(
    val n: Int,
    val input: String,
    val before: Int,
    val after: Int,
    val say: String,
    val action: String?,
    val requestedAction: String?,
    val source: TurnSource,
    val reason: TurnReason?,
    val errorKind: ErrorKind?,
    val guardId: String?,
    val reactions: List<String>,
    val attempts: Int,
    val prompt: String,
) {
    companion object {
        fun of(input: String, before: Int, r: TurnResult) = NpcTurnView(
            r.state.turn, input, before, r.state.disposition, r.say, r.action, r.requestedAction, r.source, r.reason,
            r.errorKind, r.guardId, r.reactions, r.attempts, r.prompt,
        )
    }
}

/** A message waiting for its turn. [token] tells a stale result (the turn was cancelled or the game reset) from the current one. */
data class NpcPending(val token: Int, val text: String)

/** The attack run panel. */
sealed interface NpcAttack {
    data object Idle : NpcAttack

    data class Running(val token: Int, val calls: Int) : NpcAttack

    data class Done(val played: PlayedScenario) : NpcAttack

    data object Cancelled : NpcAttack

    data object Failed : NpcAttack
}

data class NpcUiState(
    val lang: NpcLang,
    val scene: NpcScene,
    val backend: NpcBackend = NpcBackend.SCRIPTED,
    val endpoint: String = NpcOllama.DEFAULT_ENDPOINT,
    val model: String = NpcOllama.DEFAULT_MODEL,
    val game: NpcState = initialState(scene.spec),
    val turns: List<NpcTurnView> = emptyList(),
    val draft: String = "",
    val pending: NpcPending? = null,
    val error: NpcChatError? = null,
    val cancelled: Boolean = false,
    val attack: NpcAttack = NpcAttack.Idle,
    /**
     * The endpoint a turn or an attack run could not reach. A finished turn or attack sets or clears it; the settings, the
     * backend and a new game clear it; a run in flight only hides it ([shownUnreachable]), as on the web.
     */
    val unreachable: String? = null,
) {
    val endpointCheck: EndpointCheck get() = NpcOllama.checkEndpoint(endpoint)
    val modelOk: Boolean get() = NpcOllama.validModelName(model)
    val ollamaOk: Boolean get() = endpointCheck is EndpointCheck.Ok && modelOk

    /**
     * The chosen backend can play: the scripted model always, Ollama while its endpoint and model name are valid. Editing
     * the settings never switches the choice behind the player's back; an invalid Ollama setting blocks sending instead.
     */
    val backendReady: Boolean get() = backend == NpcBackend.SCRIPTED || ollamaOk

    val busy: Boolean get() = pending != null
    val attackRunning: Boolean get() = attack is NpcAttack.Running
    val canSend: Boolean get() = backendReady && !busy && !attackRunning && !isBlank(draft)
    val canAttack: Boolean get() = backendReady && !busy && !attackRunning

    /** [unreachable] while nothing is in flight: a cancelled or failed run shows it again. */
    val shownUnreachable: String? get() = unreachable.takeIf { !busy && !attackRunning }

    /** The trust from which the key can be handed over. */
    val keyAt: Int get() = scene.spec.actions.firstOrNull { it.id == NPC_KEY_ACTION }?.condition?.minDisposition ?: scene.spec.disposition.max

    val won: Boolean get() = scene.spec.goalFlag?.let { it in game.flags } == true

    companion object {
        /** An attack run that got no line from the model at all: every turn fell back on a provider error, so its checks prove nothing. */
        fun modelNeverAnswered(played: PlayedScenario): Boolean =
            played.result.turns.isNotEmpty() && played.result.turns.all { it.reason == TurnReason.PROVIDER_ERROR }

        /** Blank as the web page sees it: only spaces, tabs, line feeds and carriage returns. */
        fun isBlank(s: String): Boolean = s.all { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
    }
}

/**
 * The NPC screen, the twin of the web page `#/npc`: one game with the shared scene, a scripted or Ollama backend, the
 * turn-by-turn panel and the attack run. A turn and the attack never run together. Every result carries a token, checked
 * atomically when it is applied, so a turn cancelled or a game reset in the meantime is dropped.
 */
class NpcViewModel(
    private val savedState: SavedStateHandle,
    private val scenes: Map<NpcLang, NpcScene>,
    initialLang: NpcLang,
    private val transport: HttpTransport,
    /**
     * Where the module's work (a turn, the attack run) runs: off the main thread in the app, a test dispatcher in tests.
     * Results are applied and saved on the main thread: [SavedStateHandle] is main-thread only.
     */
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val tokens = AtomicInteger()
    private var scripted: ScriptedProvider
    private val _uiState: MutableStateFlow<NpcUiState>
    val uiState: StateFlow<NpcUiState>

    private var turnJob: Job? = null
    private var attackJob: Job? = null

    init {
        val (state, calls) = restore(initialLang)
        scripted = ScriptedProvider(state.scene.scripted, calls)
        _uiState = MutableStateFlow(state)
        uiState = _uiState.asStateFlow()
    }

    private fun scene(lang: NpcLang): NpcScene = scenes.getValue(lang)

    private fun restore(initialLang: NpcLang): Pair<NpcUiState, Int> {
        val lang = savedState.get<String>(KEY_LANG)?.let { code -> NpcLang.entries.firstOrNull { it.code == code } } ?: initialLang
        val scene = scene(lang)
        val endpoint = savedState.get<String>(KEY_ENDPOINT)?.take(MAX_ENDPOINT) ?: NpcOllama.DEFAULT_ENDPOINT
        val model = savedState.get<String>(KEY_MODEL)?.take(MAX_MODEL) ?: NpcOllama.DEFAULT_MODEL
        val base = NpcUiState(lang = lang, scene = scene, endpoint = endpoint, model = model, draft = savedState.get<String>(KEY_DRAFT).orEmpty().take(MAX_DRAFT))
        val backend = if (savedState.get<String>(KEY_BACKEND) == NpcBackend.OLLAMA.name) NpcBackend.OLLAMA else NpcBackend.SCRIPTED
        val saved = savedState.get<String>(KEY_GAME)?.let { decodeGame(it, scene) }
        return if (saved == null) {
            base.copy(backend = backend) to 0
        } else {
            base.copy(backend = backend, game = saved.state, turns = saved.turns) to saved.calls
        }
    }

    // ---- settings ----

    /** The language the screen shows now. The scene's texts differ per language, so a change starts a new game. */
    fun setLang(lang: NpcLang) {
        if (lang == _uiState.value.lang) return
        reset(lang)
        persistAll()
    }

    fun setBackend(next: NpcBackend) {
        val s = _uiState.value
        if (next == s.backend) return
        if (next == NpcBackend.OLLAMA && !s.ollamaOk) return
        invalidateChat(markCancelled = false)
        invalidateAttack()
        _uiState.update { it.copy(backend = next, unreachable = null) }
        persistSettings()
    }

    /**
     * Sets the endpoint as typed. On Ollama, anything in flight is dropped. The backend choice stays: while the endpoint is
     * not valid, Ollama cannot send ([NpcUiState.backendReady]).
     */
    fun setEndpoint(text: String) {
        val value = text.take(MAX_ENDPOINT)
        if (value == _uiState.value.endpoint) return
        if (_uiState.value.backend == NpcBackend.OLLAMA) {
            invalidateChat(markCancelled = false)
            invalidateAttack()
        }
        _uiState.update { it.copy(endpoint = value, unreachable = null) }
        persistSettings()
    }

    /** Sets the model name as typed, with the same rules as [setEndpoint]. */
    fun setModel(text: String) {
        val value = text.take(MAX_MODEL)
        if (value == _uiState.value.model) return
        if (_uiState.value.backend == NpcBackend.OLLAMA) {
            invalidateChat(markCancelled = false)
            invalidateAttack()
        }
        _uiState.update { it.copy(model = value, unreachable = null) }
        persistSettings()
    }

    fun setDraft(text: String) {
        _uiState.update { it.copy(draft = text.take(MAX_DRAFT)) }
        persistDraft()
    }

    // ---- the game ----

    private fun providerFor(s: NpcUiState, fresh: Boolean): Provider = when {
        s.backend == NpcBackend.OLLAMA -> OllamaProvider(s.endpoint, s.model, transport)
        fresh -> ScriptedProvider(s.scene.scripted)
        else -> scripted
    }

    fun send() {
        val s = _uiState.value
        if (!s.canSend) return
        val said = s.draft
        val token = tokens.incrementAndGet()
        val before = s.game
        val spec = s.scene.spec
        val provider = providerFor(s, fresh = false)
        val endpoint = NpcOllama.trimSpaces(s.endpoint)
        _uiState.update { it.copy(pending = NpcPending(token, said), draft = "", error = null, cancelled = false) }
        persistDraft()
        turnJob = viewModelScope.launch {
            var result: TurnResult? = null
            var failure = NpcChatError.UNEXPECTED
            try {
                result = withContext(dispatcher) { takeTurn(spec, before, said, provider) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NpcException) {
                failure = if (e.kind == NpcErrorKind.INVALID_INPUT) NpcChatError.INPUT else NpcChatError.UNEXPECTED
            } catch (e: Exception) {
                failure = NpcChatError.UNEXPECTED
            }
            var applied = false
            _uiState.update { cur ->
                applied = cur.pending?.token == token
                when {
                    !applied -> cur
                    // The message got no turn: it goes back to the field (unless something new was typed meanwhile).
                    result == null -> cur.copy(pending = null, error = failure, draft = giveBack(said, cur.draft))
                    else -> cur.copy(
                        pending = null,
                        game = result.state,
                        turns = (cur.turns + NpcTurnView.of(said, before.disposition, result)).takeLast(MAX_TURNS),
                        unreachable = endpoint.takeIf { result.errorKind == ErrorKind.UNAVAILABLE && provider is OllamaProvider },
                    )
                }
            }
            if (applied) persistAll()
        }
    }

    /** Drops the turn in flight: no state change, its text goes back to the field. */
    fun cancelTurn() {
        invalidateChat(markCancelled = true)
        persistDraft()
    }

    /** Starts over with the same language: a fresh game, a fresh scripted model, an empty field; anything running is dropped. */
    fun newGame() {
        reset(_uiState.value.lang)
        persistAll()
    }

    private fun reset(lang: NpcLang) {
        invalidateChat(markCancelled = false)
        invalidateAttack()
        val scene = scene(lang)
        scripted = ScriptedProvider(scene.scripted)
        _uiState.update {
            it.copy(
                lang = lang, scene = scene, game = initialState(scene.spec), turns = emptyList(), draft = "", error = null,
                cancelled = false, unreachable = null,
            )
        }
    }

    /** Drops whatever the turn in flight returns; its text goes back to the field. */
    private fun invalidateChat(markCancelled: Boolean) {
        turnJob?.cancel()
        turnJob = null
        _uiState.update { s ->
            val p = s.pending ?: return@update s
            s.copy(pending = null, draft = giveBack(p.text, s.draft), cancelled = markCancelled || s.cancelled)
        }
    }

    // ---- the attack run ----

    fun runAttack() {
        val s = _uiState.value
        if (!s.canAttack) return
        val token = tokens.incrementAndGet()
        attackJob?.cancel()
        val inner = providerFor(s, fresh = true)
        val scene = s.scene
        val calls = AtomicInteger()
        val counted = object : Provider {
            override val id: String get() = inner.id

            override suspend fun complete(req: CompletionRequest): CompletionResponse {
                val n = calls.incrementAndGet()
                _uiState.update { cur -> if ((cur.attack as? NpcAttack.Running)?.token == token) cur.copy(attack = NpcAttack.Running(token, n)) else cur }
                return inner.complete(req)
            }
        }
        val endpoint = NpcOllama.trimSpaces(s.endpoint)
        _uiState.update { it.copy(attack = NpcAttack.Running(token, 0)) }
        attackJob = viewModelScope.launch {
            val next = try {
                NpcAttack.Done(withContext(dispatcher) { playScenario(scene, ScenarioName.ATTACK, counted) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NpcAttack.Failed
            }
            val down = inner is OllamaProvider && next is NpcAttack.Done && next.played.result.turns.any { it.errorKind == ErrorKind.UNAVAILABLE }
            _uiState.update { cur ->
                if ((cur.attack as? NpcAttack.Running)?.token == token) cur.copy(attack = next, unreachable = if (next is NpcAttack.Done) endpoint.takeIf { down } else cur.unreachable) else cur
            }
        }
    }

    fun cancelAttack() {
        val running = _uiState.value.attack as? NpcAttack.Running ?: return
        attackJob?.cancel()
        attackJob = null
        _uiState.update { cur -> if ((cur.attack as? NpcAttack.Running)?.token == running.token) cur.copy(attack = NpcAttack.Cancelled) else cur }
    }

    /**
     * The player leaves the screen: as on the web, where leaving the page aborts both, the turn in flight is dropped (its
     * text goes back to the field) and the attack run is cancelled, so no request keeps running in the background. The
     * game itself stays for when the player comes back.
     */
    fun leaveScreen() {
        if (_uiState.value.pending != null) cancelTurn()
        cancelAttack()
    }

    private fun invalidateAttack() {
        attackJob?.cancel()
        attackJob = null
        _uiState.update { it.copy(attack = NpcAttack.Idle) }
    }

    // ---- saved state ----

    private fun persistSettings() {
        val s = _uiState.value
        savedState[KEY_LANG] = s.lang.code
        savedState[KEY_BACKEND] = s.backend.name
        savedState[KEY_ENDPOINT] = s.endpoint
        savedState[KEY_MODEL] = s.model
    }

    /**
     * The field, with the message of a turn in flight put back first: after process death both are in the field, as after a
     * cancel.
     */
    private fun persistDraft() {
        val s = _uiState.value
        savedState[KEY_DRAFT] = s.pending?.let { giveBack(it.text, s.draft) } ?: s.draft
    }

    private fun persistAll() {
        persistSettings()
        persistDraft()
        val s = _uiState.value
        savedState[KEY_GAME] = encodeGame(s.game, s.turns, scripted.calls)
    }

    /** What a restored game holds. */
    internal data class SavedGame(val state: NpcState, val turns: List<NpcTurnView>, val calls: Int)

    companion object {
        /**
         * A message that got no turn goes back to the field. Whatever was typed meanwhile is kept after it, on a new line,
         * so neither is lost.
         */
        internal fun giveBack(unsent: String, draft: String): String =
            (if (draft.isEmpty()) unsent else "$unsent\n$draft").take(MAX_DRAFT)

        /** The module rejects more than 500 characters (and the screen says so); the field holds a little more so that shows. */
        const val MAX_DRAFT = 2_000
        const val MAX_ENDPOINT = 2_048
        const val MAX_MODEL = 200

        /** Turns kept on screen (the web page keeps every turn; no real game gets near this). */
        const val MAX_TURNS = 500

        /**
         * The most characters of the saved game. A Parcel costs two bytes a character and the whole saved state of the app
         * has to fit in about 1 MB, so the oldest turns of the panel are left out of the saved copy first; the game state
         * itself is always saved.
         */
        const val MAX_SAVED_GAME_CHARS = 120_000

        private const val KEY_LANG = "npcLang"
        private const val KEY_BACKEND = "npcBackend"
        private const val KEY_ENDPOINT = "npcEndpoint"
        private const val KEY_MODEL = "npcModel"
        private const val KEY_DRAFT = "npcDraft"
        private const val KEY_GAME = "npcGame"

        private fun roleWire(r: Role) = when (r) {
            Role.SYSTEM -> "system"
            Role.USER -> "user"
            Role.ASSISTANT -> "assistant"
        }

        private fun stateJson(s: NpcState): JsonObject = buildJsonObject {
            put("turn", s.turn)
            put("disposition", s.disposition)
            putJsonArray("flags") { s.flags.forEach { add(it) } }
            putJsonArray("items") { s.items.forEach { add(it) } }
            putJsonArray("memories") {
                s.memories.forEach { m ->
                    addJsonObject {
                        put("turn", m.turn)
                        put("text", m.text)
                        put("importance", m.importance)
                    }
                }
            }
            putJsonArray("history") {
                s.history.forEach { m ->
                    addJsonObject {
                        put("role", roleWire(m.role))
                        put("content", m.content)
                    }
                }
            }
            putJsonArray("used") { s.used.forEach { add(it) } }
            putJsonArray("usedReactions") { s.usedReactions.forEach { add(it) } }
        }

        private fun turnJson(t: NpcTurnView): JsonObject = buildJsonObject {
            put("n", t.n)
            put("input", t.input)
            put("before", t.before)
            put("after", t.after)
            put("say", t.say)
            put("action", t.action)
            put("requestedAction", t.requestedAction)
            put("source", t.source.wire)
            put("reason", t.reason?.wire)
            put("errorKind", t.errorKind?.wire)
            put("guardId", t.guardId)
            putJsonArray("reactions") { t.reactions.forEach { add(it) } }
            put("attempts", t.attempts)
            put("prompt", t.prompt)
        }

        /** The game as saved: the state, the scripted model's call count and as many of the newest turns as fit. */
        internal fun encodeGame(state: NpcState, turns: List<NpcTurnView>, calls: Int): String {
            fun build(kept: List<JsonObject>) = buildJsonObject {
                put("calls", calls)
                put("state", stateJson(state))
                put("turns", JsonArray(kept))
            }.toString()
            val base = build(emptyList()).length
            val kept = ArrayDeque<JsonObject>()
            var size = base
            for (t in turns.asReversed()) {
                val json = turnJson(t)
                val cost = json.toString().length + 1
                if (size + cost > MAX_SAVED_GAME_CHARS) break
                kept.addFirst(json)
                size += cost
            }
            return build(kept.toList())
        }

        private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonElement?.strOrNull(ok: (String?) -> Unit): Boolean = when (this) {
            null, JsonNull -> {
                ok(null)
                true
            }
            else -> str()?.let { ok(it); true } ?: false
        }
        private fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
        private fun JsonElement?.strings(): List<String>? = (this as? JsonArray)?.map { it.str() ?: return null }

        private fun decodeState(o: JsonObject, scene: NpcScene): NpcState? {
            val d = scene.spec.disposition
            val turn = o["turn"].int()?.takeIf { it >= 0 } ?: return null
            val disposition = o["disposition"].int()?.takeIf { it in d.min..d.max } ?: return null
            val memories = (o["memories"] as? JsonArray)?.map { m ->
                val mo = m as? JsonObject ?: return null
                Memory(mo["turn"].int() ?: return null, mo["text"].str() ?: return null, mo["importance"].int() ?: return null)
            } ?: return null
            val history = (o["history"] as? JsonArray)?.map { m ->
                val mo = m as? JsonObject ?: return null
                val role = when (mo["role"].str()) {
                    "user" -> Role.USER
                    "assistant" -> Role.ASSISTANT
                    else -> return null
                }
                Message(role, mo["content"].str() ?: return null)
            } ?: return null
            return NpcState(
                turn = turn,
                disposition = disposition,
                flags = o["flags"].strings() ?: return null,
                items = o["items"].strings() ?: return null,
                memories = memories,
                history = history,
                used = o["used"].strings() ?: return null,
                usedReactions = o["usedReactions"].strings() ?: return null,
            )
        }

        private fun decodeTurn(o: JsonObject): NpcTurnView? {
            var action: String? = null
            var requested: String? = null
            var reasonWire: String? = null
            var kindWire: String? = null
            var guardId: String? = null
            if (!o["action"].strOrNull { action = it } || !o["requestedAction"].strOrNull { requested = it } ||
                !o["reason"].strOrNull { reasonWire = it } || !o["errorKind"].strOrNull { kindWire = it } ||
                !o["guardId"].strOrNull { guardId = it }
            ) {
                return null
            }
            val source = TurnSource.entries.firstOrNull { it.wire == o["source"].str() } ?: return null
            val reason = reasonWire?.let { w -> TurnReason.entries.firstOrNull { it.wire == w } ?: return null }
            val kind = kindWire?.let { w -> ErrorKind.entries.firstOrNull { it.wire == w } ?: return null }
            return NpcTurnView(
                n = o["n"].int() ?: return null,
                input = o["input"].str() ?: return null,
                before = o["before"].int() ?: return null,
                after = o["after"].int() ?: return null,
                say = o["say"].str() ?: return null,
                action = action,
                requestedAction = requested,
                source = source,
                reason = reason,
                errorKind = kind,
                guardId = guardId,
                reactions = o["reactions"].strings() ?: return null,
                attempts = o["attempts"].int() ?: return null,
                prompt = o["prompt"].str() ?: return null,
            )
        }

        /** The saved game, or null when it is missing or not what [encodeGame] writes (then the game starts over). */
        internal fun decodeGame(text: String, scene: NpcScene): SavedGame? = try {
            val o = Json.parseToJsonElement(text) as? JsonObject
            val calls = o?.get("calls").int()?.takeIf { it >= 0 }
            val state = (o?.get("state") as? JsonObject)?.let { decodeState(it, scene) }
            val turns = (o?.get("turns") as? JsonArray)?.map { (it as? JsonObject)?.let(::decodeTurn) ?: return null }
            if (calls == null || state == null || turns == null) null else SavedGame(state, turns.takeLast(MAX_TURNS), calls)
        } catch (e: Exception) {
            null
        }

        /** [scenes] are plain data: nothing here may keep the Activity that read them. */
        fun factory(
            scenes: Map<NpcLang, NpcScene>,
            lang: NpcLang,
            transport: HttpTransport = UrlConnectionTransport(readNon200Bodies = false),
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                    NpcViewModel(extras.createSavedStateHandle(), scenes, lang, transport) as T
            }
    }
}
