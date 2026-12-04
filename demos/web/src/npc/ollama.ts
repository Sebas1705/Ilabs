import { ProviderError, TransportTimeoutError, type CompletionRequest, type CompletionResponse, type Message, type Provider } from "@ilabs/providers";
import { OLLAMA_WEB_DEV_HOSTS, ReplyTooLargeError, checkEndpoint, readCapped, type EndpointCheck, type SignalTransport } from "../assistant/backends";

/** Defaults of the NPC page (the Android emulator uses http://10.0.2.2:11434). Both are editable on the page. */
export const OLLAMA_DEFAULT_ENDPOINT = "http://localhost:11434";
export const OLLAMA_DEFAULT_MODEL = "qwen3:8b";
/** A cold model load is slow. */
export const OLLAMA_TIMEOUT_MS = 120_000;
/** Longest model name the page accepts. */
export const OLLAMA_MODEL_MAX = 100;

/**
 * The adapter's `format`: an object with required strings `say` and `action`. The action ids are not enumerated on
 * purpose, so the rules can still be seen rejecting a proposal.
 */
export const OLLAMA_FORMAT = {
  type: "object",
  properties: { say: { type: "string" }, action: { type: "string" } },
  required: ["say", "action"],
} as const;

/** The exact request body: `{model, messages, stream, think, format, options}` in this key order. */
export function ollamaBody(model: string, messages: readonly Message[]): string {
  return JSON.stringify({
    model,
    messages: messages.map((m) => ({ role: m.role, content: m.content })),
    stream: false,
    think: false,
    format: OLLAMA_FORMAT,
    options: { temperature: 0.4, num_predict: 256 },
  });
}

const isSpace = (c: number): boolean => c === 0x20 || c === 0x09 || c === 0x0a || c === 0x0d;

/**
 * Trims only U+0020, U+0009, U+000A and U+000D from both ends (the JSON whitespace). Every "trim" and "blank" of the
 * adapter uses this set, so a no-break space or a BOM is never trimmed (the Kotlin twin must not use `trim()`).
 */
export function trimSpaces(s: string): string {
  let start = 0;
  let end = s.length;
  while (start < end && isSpace(s.charCodeAt(start))) start++;
  while (end > start && isSpace(s.charCodeAt(end - 1))) end--;
  return s.slice(start, end);
}

/**
 * Code units refused anywhere in an endpoint: every control (C0, DEL, C1), the space and every other character that
 * JavaScript's `trim` or `\s` treats as white space (the BOM included). Listed by hand, so the Android twin
 * (`NpcOllama.isRefused`) refuses exactly the same set whatever its regex engine or `trim` would do.
 */
export function isRefusedInEndpoint(c: number): boolean {
  return (
    c <= 0x20 ||
    (c >= 0x7f && c <= 0x9f) ||
    c === 0xa0 ||
    c === 0x1680 ||
    (c >= 0x2000 && c <= 0x200a) ||
    c === 0x2028 ||
    c === 0x2029 ||
    c === 0x202f ||
    c === 0x205f ||
    c === 0x3000 ||
    c === 0xfeff
  );
}

/**
 * `https://` for any host; `http://` only for `localhost`, `127.0.0.1` and `[::1]` (the web rule of the design). The
 * value is trimmed with `trimSpaces`; a refused character left anywhere (`isRefusedInEndpoint`: a control, a no-break
 * space, a BOM) makes it `invalid`. The cases are in `demos/npc-scene/tests/endpoint-cases.json`, shared with Android.
 */
export function checkOllamaEndpoint(raw: string): EndpointCheck {
  const value = trimSpaces(raw);
  if (value === "") return "empty";
  for (let i = 0; i < value.length; i++) if (isRefusedInEndpoint(value.charCodeAt(i))) return "invalid";
  return checkEndpoint(value, OLLAMA_WEB_DEV_HOSTS);
}

/** `{endpoint}/api/chat`, with the endpoint trimmed (`trimSpaces`) and its trailing slashes removed. */
export function chatUrl(endpoint: string): string {
  let base = trimSpaces(endpoint);
  while (base.endsWith("/")) base = base.slice(0, -1);
  return `${base}/api/chat`;
}

/**
 * True for a model name the page sends: after `trimSpaces`, 1 to 100 UTF-16 code units, none of them U+0000-U+001F
 * or U+007F (C1 controls are allowed). The name is sent trimmed.
 */
export function validModelName(raw: string): boolean {
  const name = trimSpaces(raw);
  if (name.length === 0 || name.length > OLLAMA_MODEL_MAX) return false;
  for (let i = 0; i < name.length; i++) if (name.charCodeAt(i) < 0x20 || name.charCodeAt(i) === 0x7f) return false;
  return true;
}

const abortError = (): DOMException => new DOMException("aborted", "AbortError");

/** True for the error the adapter throws when the caller cancels. */
export function isAbort(e: unknown): boolean {
  return e instanceof DOMException && e.name === "AbortError";
}

/**
 * The `fetch` adapter of the Ollama backend: no cookies, no redirects followed (a redirect is a non-200 status). The
 * status comes first: a non-200 reply is returned with an empty body, never read; a 200 reply is read as a stream
 * capped at `MAX_BODY_BYTES`. Errors: the timeout is a `TransportTimeoutError`, a reply over the
 * cap a `ReplyTooLargeError`, the caller's abort an `AbortError`, anything else a plain error.
 */
export function ollamaFetch(fetchImpl: typeof fetch = (input, init) => fetch(input, init)): SignalTransport {
  return async (req, outer) => {
    if (outer?.aborted) throw abortError();
    const controller = new AbortController();
    let timedOut = false;
    const timer = setTimeout(() => {
      timedOut = true;
      controller.abort();
    }, req.timeoutMs);
    const abort = () => controller.abort();
    outer?.addEventListener("abort", abort, { once: true });
    try {
      const res = await fetchImpl(req.url, {
        method: req.method,
        headers: req.headers,
        body: req.body,
        credentials: "omit",
        redirect: "manual",
        cache: "no-store",
        referrerPolicy: "no-referrer",
        signal: controller.signal,
      });
      if (res.status !== 200) {
        await res.body?.cancel().catch(() => undefined);
        return { status: res.status, headers: {}, body: "" };
      }
      const body = await readCapped(res);
      return { status: res.status, headers: {}, body };
    } catch (e) {
      if (outer?.aborted) throw abortError();
      if (timedOut) throw new TransportTimeoutError();
      if (e instanceof ReplyTooLargeError) throw e;
      throw new Error("network failure");
    } finally {
      clearTimeout(timer);
      outer?.removeEventListener("abort", abort);
    }
  };
}

export interface OllamaOptions {
  endpoint: string;
  model: string;
  transport: SignalTransport;
  /** Cancels the call in flight; the adapter then throws an `AbortError` (not a provider error). */
  signal?: AbortSignal;
  timeoutMs?: number;
}

/**
 * The Ollama backend as a `Provider`. Status 200 with a JSON body whose `message.content` is a non-blank string is
 * the reply. Any network failure → `unavailable`; the timeout (waiting for the reply or reading it) → `timeout`. The
 * status is checked before the body: 429 → `rate_limit`; any other non-200 → `unavailable`, whatever its size. For a
 * 200: a body over the cap, not JSON (a leading BOM included), without a string `message.content`, or with a content
 * blank under `trimSpaces` → `invalid_output`. A cancel throws an `AbortError`.
 */
export class OllamaProvider implements Provider {
  readonly id = "ollama";
  private readonly o: OllamaOptions;

  constructor(options: OllamaOptions) {
    this.o = options;
  }

  async complete(req: CompletionRequest): Promise<CompletionResponse> {
    const { signal } = this.o;
    if (signal?.aborted) throw abortError();
    let status: number;
    let body: string;
    try {
      const res = await this.o.transport(
        {
          method: "POST",
          url: chatUrl(this.o.endpoint),
          headers: { "content-type": "application/json" },
          body: ollamaBody(trimSpaces(this.o.model), req.messages),
          timeoutMs: this.o.timeoutMs ?? OLLAMA_TIMEOUT_MS,
        },
        signal,
      );
      status = res.status;
      body = res.body;
    } catch (e) {
      if (signal?.aborted || isAbort(e)) throw abortError();
      if (e instanceof TransportTimeoutError) throw new ProviderError("timeout");
      if (e instanceof ReplyTooLargeError) throw new ProviderError("invalid_output");
      throw new ProviderError("unavailable");
    }
    if (status === 429) throw new ProviderError("rate_limit");
    if (status !== 200) throw new ProviderError("unavailable");
    let parsed: unknown;
    try {
      parsed = JSON.parse(body);
    } catch {
      throw new ProviderError("invalid_output");
    }
    const message = typeof parsed === "object" && parsed !== null ? (parsed as { message?: unknown }).message : undefined;
    const content = typeof message === "object" && message !== null ? (message as { content?: unknown }).content : undefined;
    if (typeof content !== "string" || trimSpaces(content) === "") throw new ProviderError("invalid_output");
    return { text: content, provider: this.id };
  }
}
