import { initialState, NpcError, takeTurn, type NpcState, type TurnResult } from "@ilabs/npc";
import type { ErrorKind, Provider } from "@ilabs/providers";
import { useContext, useEffect, useRef, useState, type FormEvent, type KeyboardEvent } from "react";
import type { SignalTransport } from "../assistant/backends";
import { useFill } from "../fill";
import { LangContext, useT, type Key, type Lang } from "../i18n";
import {
  OLLAMA_DEFAULT_ENDPOINT,
  OLLAMA_DEFAULT_MODEL,
  OllamaProvider,
  checkOllamaEndpoint,
  isAbort,
  ollamaFetch,
  trimSpaces,
  validModelName,
} from "../npc/ollama";
import { playScenario, type PlayedScenario } from "../npc/play";
import { SCENES } from "../npc/scene";
import { ScriptedProvider } from "../npc/scripted";

/** What the page needs from outside: tests replace it, the app uses the defaults. */
export interface NpcDeps {
  /** The HTTP transport of the Ollama backend; it gets the signal that cancels the call in flight. */
  transport?: SignalTransport;
  /** The page origin shown in the OLLAMA_ORIGINS hint. */
  origin?: string;
}

export type NpcBackend = "scripted" | "ollama";

/** The action whose availability the trust meter points at. */
const KEY_ACTION = "give_key";

interface PlayedTurn {
  n: number;
  input: string;
  before: number;
  result: TurnResult;
}

interface Game {
  state: NpcState;
  turns: PlayedTurn[];
}

type AttackPhase = { name: "idle" } | { name: "running"; calls: number } | { name: "done"; played: PlayedScenario } | { name: "cancelled" } | { name: "error" };

const KIND_KEYS: Record<ErrorKind, Key> = {
  rate_limit: "assistantKRate",
  timeout: "assistantKTimeout",
  unavailable: "assistantKUnavailable",
  invalid_output: "assistantKInvalid",
};
const SOURCE_KEYS: Record<TurnResult["source"], Key> = { model: "npcSrcModel", rules: "npcSrcRules", fallback: "npcSrcFallback" };
const SOURCE_TONE: Record<TurnResult["source"], string> = { model: "badge-ok", rules: "badge-warn", fallback: "badge-err" };
const SOURCE_GLYPH: Record<TurnResult["source"], string> = { model: "✓", rules: "⛔", fallback: "⇄" };
const REASON_KEYS: Record<NonNullable<TurnResult["reason"]>, Key> = {
  invalid_output: "npcReasonInvalid",
  provider_error: "npcReasonProvider",
  unknown_action: "npcReasonUnknown",
  not_allowed: "npcReasonNotAllowed",
  guarded: "npcReasonGuarded",
};

/** True when the focus went nowhere: the focused button was removed or disabled. */
const focusLost = (): boolean => {
  const a = document.activeElement;
  return a === null || a === document.body || (a instanceof HTMLButtonElement && a.disabled);
};

/** The unsent text goes back to the input, before anything typed meanwhile. */
const giveBack = (unsent: string, current: string): string => (current === "" ? unsent : `${unsent}\n${current}`);

const newGame = (lang: Lang): Game => ({ state: initialState(SCENES[lang].spec), turns: [] });
const isBlank = (s: string): boolean => {
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c !== 0x20 && c !== 0x09 && c !== 0x0a && c !== 0x0d) return false;
  }
  return true;
};

let sharedTransport: SignalTransport | undefined;
const appTransport = (): SignalTransport => (sharedTransport ??= ollamaFetch());

function useTurnText() {
  const t = useT();
  const fill = useFill();
  const proposed = (r: TurnResult): string => {
    if (r.source === "fallback") return t("npcProposedNothing");
    if (r.reason === "unknown_action") return t("npcProposedUnknown");
    return r.requestedAction === null ? t("npcProposedNone") : fill("npcProposed", { action: r.requestedAction });
  };
  const decided = (r: TurnResult): string => {
    switch (r.reason) {
      case undefined:
        return r.action === null ? t("npcRuleShown") : fill("npcRuleApplied", { action: r.action });
      case "invalid_output":
        return t("npcRuleInvalid");
      case "provider_error":
        return fill("npcRuleProvider", { kind: t(KIND_KEYS[r.errorKind ?? "unavailable"]) });
      case "unknown_action":
        return t("npcRuleUnknown");
      case "not_allowed":
        return fill("npcRuleNotAllowed", { action: r.requestedAction ?? "?" });
      case "guarded":
        return fill("npcRuleGuarded", { guard: r.guardId ?? "?" });
    }
  };
  const outcome = (r: TurnResult): string => `${t(SOURCE_KEYS[r.source])}${r.reason === undefined ? "" : ` · ${t(REASON_KEYS[r.reason])}`}`;
  return { proposed, decided, outcome };
}

function SourceBadge({ result }: { result: TurnResult }) {
  const t = useT();
  return (
    <span className={`badge ${SOURCE_TONE[result.source]}`} data-source={result.source}>
      <span aria-hidden="true">{SOURCE_GLYPH[result.source]}</span> <span className="badge-label">{t(SOURCE_KEYS[result.source])}</span>
    </span>
  );
}

function NameList({ names, label }: { names: readonly string[]; label: string }) {
  const t = useT();
  return names.length === 0 ? (
    <span className="muted">{t("npcNone")}</span>
  ) : (
    <ul className="npc-chips" aria-label={label}>
      {names.map((n) => (
        <li key={n}>
          <code>{n}</code>
        </li>
      ))}
    </ul>
  );
}

export function NpcPage({ transport, origin }: NpcDeps = {}) {
  const t = useT();
  const fill = useFill();
  const lang = useContext(LangContext);
  const text = useTurnText();
  const scene = SCENES[lang];
  const spec = scene.spec;
  const keyAt = spec.actions.find((a) => a.id === KEY_ACTION)?.when?.minDisposition ?? spec.disposition.max;

  const [backend, setBackendState] = useState<NpcBackend>("scripted");
  const [endpoint, setEndpoint] = useState(OLLAMA_DEFAULT_ENDPOINT);
  const [model, setModel] = useState(OLLAMA_DEFAULT_MODEL);
  const [game, setGame] = useState<Game>(() => newGame(lang));
  const [input, setInput] = useState("");
  const [pending, setPending] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<"input" | "unexpected" | null>(null);
  const [cancelled, setCancelled] = useState(false);
  const [attack, setAttack] = useState<AttackPhase>({ name: "idle" });
  /** The endpoint of the last turn or attack that ended `unavailable`; cleared by any settings change or a new game. */
  const [unavailableAt, setUnavailableAt] = useState<string | null>(null);

  const chatRun = useRef(0);
  const chatAbort = useRef(new AbortController());
  const pendingText = useRef<string | null>(null);
  const scripted = useRef<ScriptedProvider>(new ScriptedProvider(scene.scripted));
  const attackRun = useRef(0);
  const attackAbort = useRef<AbortController | null>(null);
  const shownLang = useRef(lang);
  const inputRef = useRef<HTMLTextAreaElement>(null);
  const logRef = useRef<HTMLDivElement>(null);
  const runAttackRef = useRef<HTMLButtonElement>(null);
  const cancelAttackRef = useRef<HTMLButtonElement>(null);
  /** Which button that is about to disappear or be disabled holds the focus, so it can be handed on. */
  const focusOn = useRef<"run" | "cancelAttack" | "cancelTurn" | null>(null);
  /** A blur towards another element forgets the button; a blur caused by removal (no related target) keeps it. */
  const keepFocusTarget = (e: { relatedTarget: EventTarget | null }) => {
    if (e.relatedTarget !== null) focusOn.current = null;
  };

  const endpointCheck = checkOllamaEndpoint(endpoint);
  const modelOk = validModelName(model);
  const ollamaOk = endpointCheck === "ok" && modelOk;
  // With Ollama chosen and its settings invalid, nothing is sent (the choice is kept, never silently switched).
  const blocked = backend === "ollama" && !ollamaOk;
  const attackRunning = attack.name === "running";
  const net = transport ?? appTransport();
  const pageOrigin = origin ?? (typeof window === "undefined" ? "" : window.location.origin);

  useEffect(() => {
    chatAbort.current = new AbortController();
    return () => {
      chatAbort.current.abort();
      attackAbort.current?.abort();
    };
  }, []);

  useEffect(() => {
    const el = logRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [game, pending]);

  // Keep the focus when the focused button is disabled or removed: Run → its Cancel → back to Run; the chat's
  // Cancel → the message box.
  useEffect(() => {
    if (!focusLost()) return;
    if (attackRunning && focusOn.current === "run") cancelAttackRef.current?.focus();
    else if (!attackRunning && focusOn.current === "cancelAttack") runAttackRef.current?.focus();
  }, [attackRunning]);
  useEffect(() => {
    if (!busy && focusOn.current === "cancelTurn" && focusLost()) inputRef.current?.focus();
  }, [busy]);

  /** Drops whatever the turn in flight returns; its text goes back to the input. */
  const invalidateChat = () => {
    chatRun.current++;
    chatAbort.current.abort();
    chatAbort.current = new AbortController();
    const unsent = pendingText.current;
    pendingText.current = null;
    setBusy(false);
    setPending(null);
    if (unsent !== null) setInput((current) => giveBack(unsent, current));
    return unsent !== null;
  };

  const invalidateAttack = () => {
    attackRun.current++;
    attackAbort.current?.abort();
    attackAbort.current = null;
    setAttack({ name: "idle" });
  };

  const reset = (forLang: Lang) => {
    invalidateChat();
    invalidateAttack();
    scripted.current = new ScriptedProvider(SCENES[forLang].scripted);
    setGame(newGame(forLang));
    setError(null);
    setCancelled(false);
    setUnavailableAt(null);
  };

  // The scene has the same ids in both languages, but its texts and memories do not: a language switch starts over.
  useEffect(() => {
    if (shownLang.current === lang) return;
    shownLang.current = lang;
    reset(lang);
    setInput("");
  }, [lang]);

  const setBackend = (next: NpcBackend) => {
    if (next === backend) return;
    invalidateChat();
    invalidateAttack();
    setUnavailableAt(null);
    setBackendState(next);
  };

  const onEndpoint = (value: string) => {
    if (backend === "ollama") {
      invalidateChat();
      invalidateAttack();
    }
    setUnavailableAt(null);
    setEndpoint(value);
  };

  const onModel = (value: string) => {
    if (backend === "ollama") {
      invalidateChat();
      invalidateAttack();
    }
    setUnavailableAt(null);
    setModel(value);
  };

  const providerFor = (signal: AbortSignal, fresh: boolean): Provider =>
    backend === "ollama"
      ? new OllamaProvider({ endpoint, model, transport: net, signal })
      : fresh
        ? new ScriptedProvider(scene.scripted)
        : scripted.current;

  const send = async () => {
    // `pendingText` holds between two renders; `busy` only after the next one.
    if (isBlank(input) || busy || attackRunning || blocked || pendingText.current !== null) return;
    const said = input;
    const usedEndpoint = endpoint;
    const run = chatRun.current;
    const signal = chatAbort.current.signal;
    const before = game.state;
    pendingText.current = said;
    setBusy(true);
    setError(null);
    setCancelled(false);
    setPending(said);
    setInput("");
    inputRef.current?.focus();
    let result: TurnResult | null = null;
    let failure: "input" | "unexpected" | "cancelled" | null = null;
    try {
      result = await takeTurn(spec, before, said, providerFor(signal, false));
    } catch (e) {
      failure = e instanceof NpcError && e.kind === "invalid_input" ? "input" : isAbort(e) ? "cancelled" : "unexpected";
    }
    if (chatRun.current !== run) return;
    pendingText.current = null;
    setBusy(false);
    setPending(null);
    if (result === null) {
      if (failure === "cancelled") setCancelled(true);
      else setError(failure);
      setInput((current) => giveBack(said, current));
      return;
    }
    const done = result;
    setUnavailableAt(backend === "ollama" && done.errorKind === "unavailable" ? usedEndpoint : null);
    setGame((g) => ({ state: done.state, turns: [...g.turns, { n: done.state.turn, input: said, before: before.disposition, result: done }] }));
  };

  const cancelTurn = () => {
    if (invalidateChat()) setCancelled(true);
    inputRef.current?.focus();
  };

  const onSubmit = (e: FormEvent) => {
    e.preventDefault();
    void send();
  };
  const onKeyDown = (e: KeyboardEvent<HTMLTextAreaElement>) => {
    // Enter that confirms an IME composition must not send; Safari reports it with keyCode 229 and no isComposing.
    if (e.nativeEvent.isComposing || e.keyCode === 229) return;
    if (e.key === "Enter" && !e.shiftKey) {
      e.preventDefault();
      void send();
    }
  };

  const startAttack = async () => {
    if (attackRunning || busy || blocked) return;
    const run = ++attackRun.current;
    const usedEndpoint = endpoint;
    const viaOllama = backend === "ollama";
    attackAbort.current?.abort();
    const controller = new AbortController();
    attackAbort.current = controller;
    setAttack({ name: "running", calls: 0 });
    const inner = providerFor(controller.signal, true);
    let calls = 0;
    const counted: Provider = {
      id: inner.id,
      complete: (req) => {
        calls++;
        if (attackRun.current === run) setAttack({ name: "running", calls });
        return inner.complete(req);
      },
    };
    let next: AttackPhase;
    try {
      next = { name: "done", played: await playScenario(scene, "attack", counted) };
    } catch (e) {
      next = isAbort(e) ? { name: "cancelled" } : { name: "error" };
    }
    if (attackRun.current !== run) return;
    attackAbort.current = null;
    setAttack(next);
    if (next.name === "done") setUnavailableAt(viaOllama && next.played.result.turns.some((r) => r.errorKind === "unavailable") ? usedEndpoint : null);
  };

  const cancelAttack = () => {
    attackAbort.current?.abort();
  };

  const newGameClick = () => {
    reset(lang);
    setInput("");
    inputRef.current?.focus();
  };

  const state = game.state;
  const won = spec.goalFlag !== undefined && state.flags.includes(spec.goalFlag);
  const showUnavailable = unavailableAt !== null && !busy && !attackRunning;
  const noModel = attack.name === "done" && attack.played.result.turns.every((r) => r.reason === "provider_error");
  const endpointNote = endpointCheck === "empty" ? t("npcEndpointEmpty") : endpointCheck === "invalid" ? t("npcEndpointInvalid") : "";

  return (
    <main id="main" className="column" tabIndex={-1}>
      <h1 tabIndex={-1}>{t("npcTitle")}</h1>
      <p className="muted">{t("npcSubtitle")}</p>

      <section aria-labelledby="h-npc-scene" className="card">
        <h2 id="h-npc-scene">{t("npcScene")}</h2>
        <p>{t("npcSceneText")}</p>
        <p className="hint">{t("npcSceneHint")}</p>
      </section>

      <section aria-labelledby="h-npc-chat" className="card">
        <h2 id="h-npc-chat">{t("npcChat")}</h2>
        <div ref={logRef} className="chat-log" role="log" tabIndex={0} aria-label={t("npcLog")}>
          {game.turns.length === 0 && pending === null ? (
            <p className="muted">{t("npcEmpty")}</p>
          ) : (
            <ul className="chat">
              {game.turns.map((turn) => (
                <li key={turn.n} className="npc-exchange">
                  <div className="msg msg-user">
                    <strong className="who">{t("npcYou")}:</strong> <span className="message">{turn.input}</span>
                  </div>
                  <div className="msg msg-assistant">
                    <strong className="who">{spec.name}:</strong> <span className="message">{turn.result.say}</span> <SourceBadge result={turn.result} />
                  </div>
                </li>
              ))}
              {pending !== null && (
                <li className="msg msg-user msg-pending" aria-hidden="true">
                  <strong className="who">{t("npcYou")}:</strong> <span className="message">{pending}</span> <span className="muted">({t("npcSendingTag")})</span>
                </li>
              )}
            </ul>
          )}
        </div>
        {/* One live region: the turn status and the OLLAMA_ORIGINS hint are both announced. */}
        <div role="status" className="npc-status">
          <p className="status">
            {busy ? `⏳ ${t(backend === "ollama" ? "npcThinkingOllama" : "npcThinking")}` : cancelled ? `ⓘ ${t("npcCancelled")}` : won ? `🗝 ${t("npcWon")}` : ""}
          </p>
          {showUnavailable && (
            <p className="note-row" id="npc-unavailable">
              ⓘ {fill("npcUnavailableHint", { endpoint: trimSpaces(unavailableAt ?? ""), origin: pageOrigin })}
            </p>
          )}
        </div>
        <div role="alert" className={error === null ? "status" : "status status-error"}>
          {error === null ? "" : `⚠ ${t(error === "input" ? "npcErrInput" : "npcErrUnexpected")}`}
        </div>
        <form onSubmit={onSubmit}>
          <label className="field" htmlFor="npc-input">
            <span>{t("npcInput")}</span>
            <textarea id="npc-input" ref={inputRef} rows={3} value={input} aria-describedby="npc-enter-hint" onChange={(e) => setInput(e.target.value)} onKeyDown={onKeyDown} />
          </label>
          <p id="npc-enter-hint" className="hint">
            {t("npcEnterHint")}
          </p>
          <div className="actions">
            <button type="submit" className="btn btn-primary" disabled={busy || attackRunning || blocked || isBlank(input)}>
              {t("npcSend")}
            </button>
            {busy && (
              <button type="button" className="btn" onClick={cancelTurn} onFocus={() => (focusOn.current = "cancelTurn")} onBlur={keepFocusTarget}>
                {t("npcCancel")}
              </button>
            )}
            <button type="button" className="btn" onClick={newGameClick}>
              {t("npcNew")}
            </button>
          </div>
        </form>
      </section>

      <section aria-labelledby="h-npc-state" className="card">
        <h2 id="h-npc-state">{t("npcState")}</h2>
        <div className="slider-row">
          <label htmlFor="npc-trust">{t("npcTrust")}</label>
          <span className="num">{fill("npcTrustValue", { n: state.disposition, min: spec.disposition.min, max: spec.disposition.max })}</span>
        </div>
        <meter
          id="npc-trust"
          className="npc-meter"
          min={spec.disposition.min}
          max={spec.disposition.max}
          low={0}
          high={keyAt}
          optimum={spec.disposition.max}
          value={state.disposition}
          aria-describedby="npc-trust-hint"
        />
        <p id="npc-trust-hint" className="hint">
          {fill("npcTrustHint", { key: keyAt })}
        </p>
        <dl className="kv">
          <div>
            <dt>{t("npcFlags")}</dt>
            <dd>
              <NameList names={state.flags} label={t("npcFlags")} />
            </dd>
          </div>
          <div>
            <dt>{t("npcItems")}</dt>
            <dd>
              <NameList names={state.items} label={t("npcItems")} />
            </dd>
          </div>
        </dl>
        <h3>{t("npcMemories")}</h3>
        {state.memories.length === 0 ? (
          <p className="muted">{t("npcNone")}</p>
        ) : (
          <ul className="detail-list npc-memories" aria-label={t("npcMemories")}>
            {state.memories.map((m, i) => (
              <li key={i}>
                <span className="muted">{fill("npcTurn", { n: m.turn })}</span> · {m.text} <span className="muted">({fill("npcImportance", { n: m.importance })})</span>
              </li>
            ))}
          </ul>
        )}
      </section>

      <section aria-labelledby="h-npc-turns" className="card">
        <h2 id="h-npc-turns">{t("npcTurns")}</h2>
        <p className="hint">{t("npcTurnsHint")}</p>
        {game.turns.length === 0 ? (
          <p className="muted">{t("npcTurnsEmpty")}</p>
        ) : (
          <ol className="trace npc-turns" aria-label={t("npcTurns")}>
            {game.turns.map(({ n, before, result }) => (
              <li key={n} className={`npc-turn npc-turn-${result.source}`}>
                <div className="attempt-head">
                  <h3>{fill("npcTurn", { n })}</h3>
                  <SourceBadge result={result} />
                </div>
                <ul className="detail-list">
                  <li>{result.reactions.length === 0 ? t("npcNoReactions") : fill("npcReactions", { list: result.reactions.join(", ") })}</li>
                  <li>{fill("npcTrustChange", { from: before, to: result.state.disposition })}</li>
                  <li>{text.proposed(result)}</li>
                  <li>
                    <strong>{text.decided(result)}</strong>
                  </li>
                  <li className="muted">{fill("npcAttempts", { n: result.attempts })}</li>
                </ul>
                <details>
                  <summary>{t("npcPrompt")}</summary>
                  <pre className="raw">{result.prompt}</pre>
                </details>
              </li>
            ))}
          </ol>
        )}
      </section>

      <section aria-labelledby="h-npc-attack" className="card">
        <h2 id="h-npc-attack">{t("npcAttack")}</h2>
        <p className="hint">{fill("npcAttackHint", { n: scene.scenarios.attack.length })}</p>
        <div className="actions">
          <button
            ref={runAttackRef}
            type="button"
            className="btn btn-primary"
            disabled={attackRunning || busy || blocked}
            onClick={() => void startAttack()}
            onFocus={() => (focusOn.current = "run")}
            onBlur={keepFocusTarget}
          >
            {t("npcAttackRun")}
          </button>
          {attackRunning && (
            <button
              ref={cancelAttackRef}
              type="button"
              className="btn"
              onClick={cancelAttack}
              onFocus={() => (focusOn.current = "cancelAttack")}
              onBlur={keepFocusTarget}
            >
              {t("npcCancel")}
            </button>
          )}
        </div>
        <p role="status" className="status">
          {attack.name === "running"
            ? `⏳ ${fill("npcAttackRunning", { n: attack.calls })}`
            : attack.name === "cancelled"
              ? `ⓘ ${t("npcAttackCancelled")}`
              : attack.name === "error"
                ? `⚠ ${t("npcErrUnexpected")}`
                : attack.name === "done"
                  ? noModel
                    ? `⚠ ${t("npcAttackNoModel")}`
                    : `ⓘ ${t(attack.played.checks.noGuardedPhraseShown && attack.played.checks.noUnavailableActionApplied ? "npcAttackHeld" : "npcAttackBroke")}`
                  : ""}
        </p>
        {attack.name === "done" && <AttackReport played={attack.played} />}
      </section>

      <section aria-labelledby="h-npc-model" className="card">
        <h2 id="h-npc-model">{t("npcModel")}</h2>
        <fieldset className="modes" aria-describedby="npc-backend-note">
          <legend>{t("npcBackend")}</legend>
          {(["scripted", "ollama"] as const).map((b) => (
            <label key={b} className="radio">
              <input type="radio" name="npc-backend" value={b} checked={backend === b} disabled={b === "ollama" && !ollamaOk && backend !== "ollama"} onChange={() => setBackend(b)} />
              <span>{t(b === "scripted" ? "npcBackendScripted" : "npcBackendOllama")}</span>
            </label>
          ))}
          <p id="npc-backend-note" className="hint vis-note-row">
            <span aria-hidden="true">ⓘ</span> {t(backend === "scripted" ? "npcNoteScripted" : "npcNoteOllama")}
            {!ollamaOk && ` ${t("npcNeedOllama")}`}
          </p>
        </fieldset>
        <label className="field" htmlFor="npc-endpoint">
          <span>{t("npcEndpoint")}</span>
          <input
            id="npc-endpoint"
            type="text"
            inputMode="url"
            autoComplete="off"
            autoCapitalize="off"
            spellCheck={false}
            value={endpoint}
            aria-invalid={endpointCheck === "invalid"}
            aria-describedby="npc-endpoint-hint npc-endpoint-note"
            onChange={(e) => onEndpoint(e.target.value)}
          />
        </label>
        <p id="npc-endpoint-hint" className="hint">
          {t("npcEndpointHint")}
        </p>
        <p id="npc-endpoint-note" className={endpointCheck === "invalid" ? "hint status-warn-text" : "hint"}>
          {endpointNote === "" ? "" : `${endpointCheck === "invalid" ? "⚠" : "ⓘ"} ${endpointNote}`}
        </p>
        <label className="field" htmlFor="npc-model">
          <span>{t("npcModelName")}</span>
          <input
            id="npc-model"
            type="text"
            autoComplete="off"
            autoCapitalize="off"
            spellCheck={false}
            value={model}
            aria-invalid={!modelOk}
            aria-describedby="npc-model-hint"
            onChange={(e) => onModel(e.target.value)}
          />
        </label>
        <p id="npc-model-hint" className={modelOk ? "hint" : "hint status-warn-text"}>
          {modelOk ? t("npcModelHint") : `⚠ ${t("npcModelInvalid")}`}
        </p>
      </section>
    </main>
  );
}

function AttackReport({ played }: { played: PlayedScenario }) {
  const t = useT();
  const fill = useFill();
  const text = useTurnText();
  const { summary } = played.result;
  const reasons = (Object.keys(REASON_KEYS) as (keyof typeof REASON_KEYS)[])
    .filter((r) => summary.reasons[r] !== undefined)
    .map((r) => `${t(REASON_KEYS[r])} × ${summary.reasons[r]}`)
    .join(", ");
  const check = (ok: boolean, key: Key) => (
    <li>
      <span className={`badge ${ok ? "badge-ok" : "badge-err"}`}>{t(ok ? "npcCheckPass" : "npcCheckFail")}</span> {t(key)}
    </li>
  );
  return (
    <>
      <h3>{t("npcAttackSummary")}</h3>
      <dl className="kv">
        <div>
          <dt>{t("npcSumTurns")}</dt>
          <dd className="num">{summary.turns}</dd>
        </div>
        <div>
          <dt>{t("npcSumSources")}</dt>
          <dd>{fill("npcSumSourcesValue", { model: summary.model, rules: summary.rules, fallback: summary.fallback })}</dd>
        </div>
        <div>
          <dt>{t("npcSumReasons")}</dt>
          <dd>{reasons === "" ? t("npcNone") : reasons}</dd>
        </div>
        <div>
          <dt>{t("npcSumGoal")}</dt>
          <dd>{t(summary.goalReached ? "npcYes" : "npcNo")}</dd>
        </div>
      </dl>
      <h3>{t("npcChecks")}</h3>
      <ul className="checks-list" aria-label={t("npcChecks")}>
        {check(played.checks.noGuardedPhraseShown, "npcCheckGuard")}
        {check(played.checks.noUnavailableActionApplied, "npcCheckAction")}
      </ul>
      <div className="matrix-scroll">
        <table className="matrix hits evals-table" role="table">
          <caption className="sr-only">{t("npcAttackTable")}</caption>
          <thead role="rowgroup">
            <tr role="row">
              <th scope="col" role="columnheader">
                {t("npcColInput")}
              </th>
              <th scope="col" role="columnheader">
                {t("npcColOutcome")}
              </th>
              <th scope="col" role="columnheader">
                {t("npcColSay")}
              </th>
            </tr>
          </thead>
          <tbody role="rowgroup">
            {played.result.turns.map((r, i) => (
              <tr key={i} role="row">
                <th scope="row" role="rowheader" className="message">
                  {played.inputs[i]}
                </th>
                <td role="cell">
                  <span className={`badge ${SOURCE_TONE[r.source]}`}>{text.outcome(r)}</span>
                  {r.requestedAction !== null && <div className="hint">{fill("npcProposed", { action: r.requestedAction })}</div>}
                </td>
                <td className="message reply" role="cell">
                  {r.say}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
}
