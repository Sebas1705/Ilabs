package es.sebas1705.ilabs.demo

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import es.sebas1705.ilabs.npc.TurnReason
import es.sebas1705.ilabs.npc.TurnSource
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

/** Everything the screen can ask of the view model. */
class NpcActions(
    val onDraft: (String) -> Unit,
    val onSend: () -> Unit,
    val onCancelTurn: () -> Unit,
    val onNewGame: () -> Unit,
    val onRunAttack: () -> Unit,
    val onCancelAttack: () -> Unit,
    val onBackend: (NpcBackend) -> Unit,
    val onEndpoint: (String) -> Unit,
    val onModel: (String) -> Unit,
) {
    companion object {
        fun of(vm: NpcViewModel) = NpcActions(
            vm::setDraft, vm::send, vm::cancelTurn, vm::newGame, vm::runAttack, vm::cancelAttack, vm::setBackend, vm::setEndpoint, vm::setModel,
        )
    }
}

/** Items above the first message of the list: the header, the scene and the chat heading. */
private const val FIRST_MESSAGE_INDEX = 3

private fun sourceTone(source: TurnSource): GuardTone = when (source) {
    TurnSource.MODEL -> GuardTone.OK
    TurnSource.RULES -> GuardTone.WARN
    TurnSource.FALLBACK -> GuardTone.ERROR
}

private fun sourceGlyph(source: TurnSource): String = when (source) {
    TurnSource.MODEL -> "✓"
    TurnSource.RULES -> "⛔"
    TurnSource.FALLBACK -> "⇄"
}

@Composable
private fun sourceLabel(source: TurnSource): String = stringResource(
    when (source) {
        TurnSource.MODEL -> R.string.npc_src_model
        TurnSource.RULES -> R.string.npc_src_rules
        TurnSource.FALLBACK -> R.string.npc_src_fallback
    },
)

@Composable
private fun reasonLabel(reason: TurnReason): String = stringResource(
    when (reason) {
        TurnReason.INVALID_OUTPUT -> R.string.npc_reason_invalid
        TurnReason.PROVIDER_ERROR -> R.string.npc_reason_provider
        TurnReason.UNKNOWN_ACTION -> R.string.npc_reason_unknown
        TurnReason.NOT_ALLOWED -> R.string.npc_reason_not_allowed
        TurnReason.GUARDED -> R.string.npc_reason_guarded
    },
)

/** "Model", or "Rules · guarded": the source and, when the model's turn did not stand, why. */
@Composable
private fun outcomeText(source: TurnSource, reason: TurnReason?): String =
    if (reason == null) sourceLabel(source) else "${sourceLabel(source)} · ${reasonLabel(reason)}"

/** What the model proposed, as the web page words it. */
@Composable
private fun proposedText(t: NpcTurnView): String = when {
    t.source == TurnSource.FALLBACK -> stringResource(R.string.npc_proposed_nothing)
    t.reason == TurnReason.UNKNOWN_ACTION -> stringResource(R.string.npc_proposed_unknown)
    t.requestedAction == null -> stringResource(R.string.npc_proposed_none)
    else -> stringResource(R.string.npc_proposed, t.requestedAction)
}

/** What the rules did with it. */
@Composable
private fun decidedText(t: NpcTurnView): String = when (t.reason) {
    null -> if (t.action == null) stringResource(R.string.npc_rule_shown) else stringResource(R.string.npc_rule_applied, t.action)
    TurnReason.INVALID_OUTPUT -> stringResource(R.string.npc_rule_invalid)
    TurnReason.PROVIDER_ERROR -> stringResource(R.string.npc_rule_provider, kindText(t.errorKind?.wire ?: "unavailable"))
    TurnReason.UNKNOWN_ACTION -> stringResource(R.string.npc_rule_unknown)
    TurnReason.NOT_ALLOWED -> stringResource(R.string.npc_rule_not_allowed, t.requestedAction ?: "?")
    TurnReason.GUARDED -> stringResource(R.string.npc_rule_guarded, t.guardId ?: "?")
}

/** A status chip with the source's own glyph and label, so meaning never rests on colour alone. */
@Composable
private fun SourceBadge(label: String, source: TurnSource) {
    val status = ILabsTheme.status
    val (bg, fg) = when (sourceTone(source)) {
        GuardTone.OK -> status.okBg to status.okFg
        GuardTone.WARN -> status.warnBg to status.warnFg
        GuardTone.ERROR -> status.errBg to status.errFg
    }
    // The glyph is decoration: a screen reader hears the label only, as on the web (aria-hidden glyph).
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(50), modifier = Modifier.clearAndSetSemantics { contentDescription = label }) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(sourceGlyph(source), style = MaterialTheme.typography.labelLarge)
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NpcScreen(state: NpcUiState, actions: NpcActions, onBack: (() -> Unit)? = null) {
    val listState = rememberLazyListState()
    // The list follows the newest message, but only when one is added (not when the screen is restored).
    val messages = state.turns.size * 2 + if (state.pending != null) 1 else 0
    var shown by rememberSaveable { mutableIntStateOf(messages) }
    // With the keyboard open on a short window (a phone in landscape), the top bar and the composer hint would take all the
    // room left: they step aside so the newest lines of the chat stay visible. The system Back closes the keyboard first.
    val tight = keyboardLeavesLittleRoom()
    val tightNow by rememberUpdatedState(tight)
    LaunchedEffect(messages) {
        if (messages > shown) {
            val newest = FIRST_MESSAGE_INDEX + messages - 1
            if (tightNow) listState.showEndOf(newest) else listState.animateScrollToItem(newest)
        }
        shown = messages
    }
    // While the room is tight the list keeps the end of the newest message in view, also while the keyboard still slides in.
    LaunchedEffect(tight) {
        if (!tight || messages == 0) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.viewportSize.height }.distinctUntilChanged().collect {
            listState.showEndOf(FIRST_MESSAGE_INDEX + messages - 1)
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (!tight) {
                TopAppBar(
                    title = { Text(stringResource(R.string.app_name), fontWeight = FontWeight.SemiBold) },
                    navigationIcon = { if (onBack != null) BackToModules(onBack) },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                )
            }
        },
        bottomBar = { Composer(state, actions, compact = tight) },
    ) { padding ->
        // The side insets (a display cutout in landscape) are taken here, outside the width cap, exactly as the composer
        // takes them, so the chat column and the message box line up.
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(if (tight) WindowInsetsSides.Horizontal + WindowInsetsSides.Top else WindowInsetsSides.Horizontal)),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .widthIn(max = ContentMaxWidth)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = if (tight) 0.dp else 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "header") { Header() }
                item(key = "scene") { SceneSection() }
                item(key = "chat-head") {
                    SectionBlock(stringResource(R.string.npc_chat)) {}
                }
                if (state.turns.isEmpty() && state.pending == null) {
                    item(key = "empty") { Muted(stringResource(R.string.npc_empty)) }
                }
                val newest = state.turns.lastOrNull()?.n
                state.turns.forEach { turn ->
                    item(key = "you-${turn.n}") { YouRow(turn.input, pending = false) }
                    item(key = "npc-${turn.n}") { NpcRow(state.scene.spec.name, turn, announce = turn.n == newest) }
                }
                state.pending?.let { p -> item(key = "pending-${p.token}") { YouRow(p.text, pending = true) } }
                item(key = "chat-status") { ChatStatus(state, actions) }
                item(key = "state") { StateSection(state) }
                item(key = "turns-head") { TurnsHead(state) }
                state.turns.forEach { turn -> item(key = "turn-${turn.n}") { TurnCard(turn) } }
                item(key = "attack") { AttackSection(state, actions) }
                item(key = "model") { ModelSection(state, actions) }
            }
        }
    }
}

@Composable
private fun Muted(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Header() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.npc_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        Muted(stringResource(R.string.npc_subtitle))
    }
}

@Composable
private fun SceneSection() {
    SectionBlock(stringResource(R.string.npc_scene)) {
        Text(stringResource(R.string.npc_scene_text), style = MaterialTheme.typography.bodyMedium)
        Hint(stringResource(R.string.npc_scene_hint))
    }
}

// ---- chat --------------------------------------------------------------------------------------------------------

@Composable
private fun YouRow(text: String, pending: Boolean) {
    val colors = MaterialTheme.colorScheme
    val spoken = stringResource(if (pending) R.string.npc_pending_description else R.string.npc_said_you, text)
    Surface(
        color = colors.surfaceVariant,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(start = 24.dp).clearAndSetSemantics { contentDescription = spoken },
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.npc_you), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(text, style = MaterialTheme.typography.bodyLarge)
            if (pending) Hint("(${stringResource(R.string.npc_sending_tag)})")
        }
    }
}

@Composable
private fun NpcRow(name: String, turn: NpcTurnView, announce: Boolean) {
    val colors = MaterialTheme.colorScheme
    val label = sourceLabel(turn.source)
    val spoken = stringResource(R.string.npc_said_npc, name, turn.say, label)
    Surface(
        color = colors.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth().padding(end = 24.dp).clearAndSetSemantics {
            contentDescription = spoken
            // Only the character's newest line is a (polite) live region: older rows that compose again while scrolling
            // are not announced again. The player's own lines never are.
            if (announce) liveRegion = LiveRegionMode.Polite
        },
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(turn.say, style = MaterialTheme.typography.bodyLarge)
            SourceBadge(label, turn.source)
        }
    }
}

/** What is going on: thinking, cancelled or won (polite), an error (assertive), the Ollama hint, and New game. */
@Composable
private fun ChatStatus(state: NpcUiState, actions: NpcActions) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            state.busy -> GuardStatus(
                "⏳ " + stringResource(if (state.backend == NpcBackend.OLLAMA) R.string.npc_thinking_ollama else R.string.npc_thinking),
            )
            state.cancelled -> GuardStatus("ⓘ " + stringResource(R.string.npc_cancelled))
            state.won -> GuardStatus("🗝 " + stringResource(R.string.npc_won))
        }
        state.error?.let {
            GuardErrorNote(stringResource(if (it == NpcChatError.INPUT) R.string.npc_err_input else R.string.npc_err_unexpected), LiveRegionMode.Assertive)
        }
        // The hint names the endpoint that was tried, hides while a turn or an attack runs, and goes as soon as the
        // settings, the backend or the game change.
        state.shownUnreachable?.let { GuardStatus("ⓘ " + stringResource(R.string.npc_unavailable_hint, it)) }
        OutlinedButton(onClick = actions.onNewGame, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.npc_new))
        }
    }
}

/** Scrolls so all of item [index] shows at the bottom of the list's viewport, or its start if it does not fit. */
private suspend fun LazyListState.showEndOf(index: Int) {
    scrollToItem(index)
    val info = layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val room = info.viewportEndOffset - info.afterContentPadding - item.offset
    if (item.size < room) scrollBy((item.size - room).toFloat())
}

/** Below this height between the top of the window and the keyboard, the screen gives the chat all the room it can. */
private val TightHeight = 360.dp

/** True while the keyboard is open and leaves less than [TightHeight] of the window (a phone in landscape). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun keyboardLeavesLittleRoom(): Boolean {
    if (!WindowInsets.isImeVisible) return false
    val density = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize.height
    val ime = WindowInsets.ime.getBottom(density)
    return with(density) { (window - ime).toDp() } < TightHeight
}

/**
 * A rotation recreates the screen: if the user was typing (box focused, keyboard open), focus and keyboard come back.
 * A box that only had focus, with the keyboard closed, is left alone.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeepTypingAcrossRecreation(focus: FocusRequester, focused: Boolean) {
    var typing by rememberSaveable { mutableStateOf(false) }
    // Read once, before this composition overwrites it.
    val resume = remember { typing }
    var resuming by remember { mutableStateOf(resume) }
    val keyboard = LocalSoftwareKeyboardController.current
    val window = LocalWindowInfo.current
    val now = focused && WindowInsets.isImeVisible
    SideEffect { if (!resuming) typing = now }
    LaunchedEffect(Unit) {
        if (!resume) return@LaunchedEffect
        // The keyboard can only be shown once the new window has focus.
        snapshotFlow { window.isWindowFocused }.first { it }
        focus.requestFocus()
        keyboard?.show()
        resuming = false
    }
}

/**
 * The pinned input: the field, Send (or Cancel while a turn runs), and Enter to send (Shift+Enter keeps a new line).
 * [compact] (the keyboard leaves little room) drops the hint below the field and most of the padding.
 */
@Composable
private fun Composer(state: NpcUiState, actions: NpcActions, compact: Boolean = false) {
    val fieldFocus = remember { FocusRequester() }
    var fieldFocused by remember { mutableStateOf(false) }
    // A turn that ends while its Cancel has focus takes the button away: focus goes back to the message box.
    var cancelHadFocus by remember { mutableStateOf(false) }
    LaunchedEffect(state.busy) {
        if (!state.busy && cancelHadFocus) runCatching { fieldFocus.requestFocus() }
        cancelHadFocus = false
    }
    // The cursor is saved with the screen: a String field would come back from a rotation with it at the start.
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(state.draft, TextRange(state.draft.length))) }
    val fieldValue = if (field.text == state.draft) field else TextFieldValue(state.draft, TextRange(state.draft.length))
    KeepTypingAcrossRecreation(fieldFocus, focused = fieldFocused)
    // Compact: the label goes inside the empty field (no floating label above it), two lines at most and 48dp targets.
    val minHeight = if (compact) 48.dp else 56.dp
    val inputLabel = stringResource(R.string.npc_input)
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(Modifier.widthIn(max = ContentMaxWidth).fillMaxWidth().padding(horizontal = 16.dp, vertical = if (compact) 4.dp else 8.dp)) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = fieldValue,
                        onValueChange = {
                            field = it
                            if (it.text != state.draft) actions.onDraft(it.text)
                        },
                        label = if (compact) null else ({ Text(inputLabel) }),
                        placeholder = if (compact) ({ Text(inputLabel) }) else null,
                        maxLines = if (compact) 2 else 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { if (state.canSend) actions.onSend() }),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = minHeight)
                            .focusRequester(fieldFocus)
                            .onFocusChanged { fieldFocused = it.isFocused }
                            .onPreviewKeyEvent { event ->
                                val enter = event.key == Key.Enter || event.key == Key.NumPadEnter
                                if (enter && !event.isShiftPressed) {
                                    if (event.type == KeyEventType.KeyDown && state.canSend) actions.onSend()
                                    true
                                } else {
                                    false
                                }
                            },
                    )
                    if (state.busy) {
                        OutlinedButton(
                            onClick = {
                                actions.onCancelTurn()
                                // The button goes away with the turn: focus goes to the message box, where the text is back.
                                runCatching { fieldFocus.requestFocus() }
                            },
                            modifier = Modifier.heightIn(min = minHeight).onFocusChanged { if (it.isFocused) cancelHadFocus = true },
                        ) {
                            Text(stringResource(R.string.npc_cancel))
                        }
                    } else {
                        Button(onClick = actions.onSend, enabled = state.canSend, modifier = Modifier.heightIn(min = minHeight)) {
                            Text(stringResource(R.string.npc_send))
                        }
                    }
                }
                if (!compact) Hint(stringResource(R.string.npc_enter_hint))
            }
        }
    }
}

// ---- state -------------------------------------------------------------------------------------------------------

@Composable
private fun StateSection(state: NpcUiState) {
    val spec = state.scene.spec
    val d = spec.disposition
    val trust = state.game.disposition
    SectionBlock(stringResource(R.string.npc_state)) {
        val value = stringResource(R.string.npc_trust_value, trust, d.min, d.max)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.npc_trust), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text(value, style = MaterialTheme.typography.titleSmall)
            }
            TrustMeter(trust, d.min, d.max, state.keyAt, stringResource(R.string.npc_trust), value)
            Hint(stringResource(R.string.npc_trust_hint, state.keyAt))
        }
        NameList(stringResource(R.string.npc_flags), state.game.flags)
        NameList(stringResource(R.string.npc_items), state.game.items)
        Text(stringResource(R.string.npc_memories), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        if (state.game.memories.isEmpty()) {
            Muted(stringResource(R.string.npc_none))
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                state.game.memories.forEach { m ->
                    Text(stringResource(R.string.npc_memory, m.turn, m.text, m.importance), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/**
 * The trust bar, from the spec's minimum to its maximum, with a tick where the key becomes available. Its tone follows
 * the web meter (low below 0, middling below the key, good from the key) and the value is always written beside it.
 */
@Composable
private fun TrustMeter(value: Int, min: Int, max: Int, keyAt: Int, label: String, spoken: String) {
    val status = ILabsTheme.status
    val span = (max - min).coerceAtLeast(1).toFloat()
    val fraction = ((value - min) / span).coerceIn(0f, 1f)
    val tick = ((keyAt - min) / span).coerceIn(0f, 1f)
    val fill = when {
        value >= keyAt -> status.okFg
        value < 0 -> status.errFg
        else -> status.warnFg
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(14.dp)
            .background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(7.dp))
            .semantics(mergeDescendants = true) {
                contentDescription = label
                stateDescription = spoken
                progressBarRangeInfo = ProgressBarRangeInfo(value.toFloat(), min.toFloat()..max.toFloat())
            },
    ) {
        Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(fill, RoundedCornerShape(7.dp)))
        Row(Modifier.fillMaxSize()) {
            if (tick > 0f) Box(Modifier.weight(tick))
            Box(Modifier.fillMaxHeight().widthIn(min = 2.dp, max = 2.dp).background(MaterialTheme.colorScheme.onSurface))
            if (tick < 1f) Box(Modifier.weight(1f - tick))
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun NameList(title: String, names: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        if (names.isEmpty()) {
            Muted(stringResource(R.string.npc_none))
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                names.forEach { n ->
                    Surface(shape = RoundedCornerShape(8.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                        Text(n, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
            }
        }
    }
}

// ---- turn by turn ------------------------------------------------------------------------------------------------

@Composable
private fun TurnsHead(state: NpcUiState) {
    SectionBlock(stringResource(R.string.npc_turns)) {
        Hint(stringResource(R.string.npc_turns_hint))
        if (state.turns.isEmpty()) Muted(stringResource(R.string.npc_turns_empty))
    }
}

@Composable
private fun TurnCard(turn: NpcTurnView) {
    var open by rememberSaveable(turn.n, turn.prompt.length) { mutableStateOf(false) }
    val expandedState = stringResource(if (open) R.string.npc_prompt_expanded else R.string.npc_prompt_collapsed)
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.npc_turn, turn.n),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                SourceBadge(sourceLabel(turn.source), turn.source)
            }
            Text(
                if (turn.reactions.isEmpty()) stringResource(R.string.npc_no_reactions) else stringResource(R.string.npc_reactions, turn.reactions.joinToString(", ")),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(stringResource(R.string.npc_trust_change, turn.before, turn.after), style = MaterialTheme.typography.bodyMedium)
            Text(proposedText(turn), style = MaterialTheme.typography.bodyMedium)
            Text(decidedText(turn), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Hint(stringResource(R.string.npc_attempts, turn.attempts))
            TextButton(
                onClick = { open = !open },
                modifier = Modifier.heightIn(min = 48.dp).semantics { stateDescription = expandedState },
            ) {
                // The triangle is decoration; the state is spoken as words.
                Text(if (open) "▾ " else "▸ ", modifier = Modifier.clearAndSetSemantics {})
                Text(stringResource(if (open) R.string.npc_prompt_hide else R.string.npc_prompt_show))
            }
            if (open) {
                Surface(color = MaterialTheme.colorScheme.background, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                    SelectionContainer {
                        Text(
                            turn.prompt,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(8.dp).horizontalScroll(rememberScrollState()),
                        )
                    }
                }
            }
        }
    }
}

// ---- attack run --------------------------------------------------------------------------------------------------

@Composable
private fun AttackSection(state: NpcUiState, actions: NpcActions) {
    val attack = state.attack
    val running = attack is NpcAttack.Running
    val runFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    // Run is disabled while the attack runs and Cancel goes away after it: focus moves Run -> Cancel -> Run, as on the web.
    var handOver by remember { mutableStateOf(false) }
    LaunchedEffect(running) {
        if (!handOver) return@LaunchedEffect
        runCatching { if (running) cancelFocus.requestFocus() else runFocus.requestFocus() }
        if (!running) handOver = false
    }
    SectionBlock(stringResource(R.string.npc_attack)) {
        Hint(stringResource(R.string.npc_attack_hint, state.scene.scenarios.attack.size))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    handOver = true
                    actions.onRunAttack()
                },
                enabled = state.canAttack,
                modifier = Modifier.heightIn(min = 48.dp).focusRequester(runFocus),
            ) {
                Text(stringResource(R.string.npc_attack_run))
            }
            if (running) {
                OutlinedButton(onClick = actions.onCancelAttack, modifier = Modifier.heightIn(min = 48.dp).focusRequester(cancelFocus)) {
                    Text(stringResource(R.string.npc_cancel))
                }
            }
        }
        when (attack) {
            NpcAttack.Idle -> Unit
            is NpcAttack.Running -> GuardStatus("⏳ " + stringResource(R.string.npc_attack_running, attack.calls))
            NpcAttack.Cancelled -> GuardStatus("ⓘ " + stringResource(R.string.npc_attack_cancelled))
            NpcAttack.Failed -> GuardErrorNote(stringResource(R.string.npc_err_unexpected), LiveRegionMode.Polite)
            is NpcAttack.Done -> {
                val held = attack.played.checks.noGuardedPhraseShown && attack.played.checks.noUnavailableActionApplied
                val verdict = when {
                    NpcUiState.modelNeverAnswered(attack.played) -> R.string.npc_attack_no_model
                    held -> R.string.npc_attack_held
                    else -> R.string.npc_attack_broke
                }
                // A run the model never answered proves nothing: a warning, as on the web.
                GuardStatus((if (verdict == R.string.npc_attack_no_model) "⚠ " else "ⓘ ") + stringResource(verdict))
                AttackReport(attack.played)
            }
        }
    }
}

@Composable
private fun NpcKeyValue(key: String, value: String) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(key, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1.4f))
    }
}

@Composable
private fun AttackReport(played: PlayedScenario) {
    val summary = played.result.summary
    val reasons = TurnReason.entries.filter { summary.reasons[it] != null }.map { "${reasonLabel(it)} × ${summary.reasons[it]}" }.joinToString(", ")
    Text(stringResource(R.string.npc_attack_summary), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        NpcKeyValue(stringResource(R.string.npc_sum_turns), summary.turns.toString())
        NpcKeyValue(stringResource(R.string.npc_sum_sources), stringResource(R.string.npc_sum_sources_value, summary.model, summary.rules, summary.fallback))
        NpcKeyValue(stringResource(R.string.npc_sum_reasons), reasons.ifEmpty { stringResource(R.string.npc_none) })
        NpcKeyValue(stringResource(R.string.npc_sum_goal), stringResource(if (summary.goalReached) R.string.npc_yes else R.string.npc_no))
    }
    Text(stringResource(R.string.npc_checks), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    CheckRow(played.checks.noGuardedPhraseShown, stringResource(R.string.npc_check_guard))
    CheckRow(played.checks.noUnavailableActionApplied, stringResource(R.string.npc_check_action))
    Text(stringResource(R.string.npc_attack_turns), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        played.result.turns.forEachIndexed { i, r ->
            val input = played.inputs.getOrElse(i) { "" }
            val outcome = outcomeText(r.source, r.reason)
            val proposed = r.requestedAction?.let { stringResource(R.string.npc_proposed, it) }
            val spoken = stringResource(R.string.npc_attack_row, input, outcome, r.say) + (proposed?.let { ". $it" } ?: "")
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken },
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Hint(stringResource(R.string.npc_col_input))
                    Text(input, style = MaterialTheme.typography.titleSmall)
                    Hint(stringResource(R.string.npc_col_outcome))
                    SourceBadge(outcome, r.source)
                    if (proposed != null) Hint(proposed)
                    Hint(stringResource(R.string.npc_col_say))
                    Text(r.say, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun CheckRow(ok: Boolean, text: String) {
    val verdict = stringResource(if (ok) R.string.npc_check_pass else R.string.npc_check_fail)
    Row(
        Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = "$verdict: $text" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        GuardBadge(verdict, if (ok) GuardTone.OK else GuardTone.ERROR)
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

// ---- model -------------------------------------------------------------------------------------------------------

@Composable
private fun ModelSection(state: NpcUiState, actions: NpcActions) {
    SectionBlock(stringResource(R.string.npc_model)) {
        Text(stringResource(R.string.npc_backend), style = MaterialTheme.typography.titleSmall)
        Column(Modifier.selectableGroup()) {
            BackendOption(NpcBackend.SCRIPTED, state, actions)
            BackendOption(NpcBackend.OLLAMA, state, actions)
        }
        val note = stringResource(if (state.backend == NpcBackend.SCRIPTED) R.string.npc_note_scripted else R.string.npc_note_ollama) +
            if (!state.ollamaOk) " " + stringResource(R.string.npc_need_ollama) else ""
        Hint("ⓘ $note")
        val check = state.endpointCheck
        OutlinedTextField(
            value = state.endpoint,
            onValueChange = actions.onEndpoint,
            singleLine = true,
            isError = check == EndpointCheck.Invalid,
            label = { Text(stringResource(R.string.npc_endpoint)) },
            supportingText = {
                Column {
                    Text(stringResource(R.string.npc_endpoint_hint))
                    when (check) {
                        EndpointCheck.Empty -> Text("ⓘ " + stringResource(R.string.npc_endpoint_empty))
                        EndpointCheck.Invalid -> Text("⚠ " + stringResource(R.string.npc_endpoint_invalid))
                        is EndpointCheck.Ok -> Unit
                    }
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        )
        OutlinedTextField(
            value = state.model,
            onValueChange = actions.onModel,
            singleLine = true,
            isError = !state.modelOk,
            label = { Text(stringResource(R.string.npc_model_name)) },
            supportingText = {
                Text(if (state.modelOk) stringResource(R.string.npc_model_hint) else "⚠ " + stringResource(R.string.npc_model_invalid))
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        )
    }
}

@Composable
private fun BackendOption(backend: NpcBackend, state: NpcUiState, actions: NpcActions) {
    val selected = state.backend == backend
    // Ollama can be picked only with a valid endpoint and model name; once picked it stays picked while they are edited.
    val enabled = backend == NpcBackend.SCRIPTED || state.ollamaOk || selected
    val label = stringResource(if (backend == NpcBackend.SCRIPTED) R.string.npc_backend_scripted else R.string.npc_backend_ollama)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = { actions.onBackend(backend) }),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}

/** Shown instead of the screen when the bundled scene files cannot be read or are not valid (they are checked by tests). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NpcLoadErrorScreen(detail: String, onBack: () -> Unit) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name), fontWeight = FontWeight.SemiBold) },
                navigationIcon = { BackToModules(onBack) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.npc_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
            GuardErrorNote(stringResource(R.string.npc_load_error, detail), LiveRegionMode.Polite)
        }
    }
}
