import { initialState, takeTurn } from "@ilabs/npc";
import { ProviderError, TransportTimeoutError, type HttpRequest, type HttpResponse } from "@ilabs/providers";
import { MAX_BODY_BYTES, ReplyTooLargeError, type SignalTransport } from "../assistant/backends";
import endpointCases from "../../../npc-scene/tests/endpoint-cases.json";
import { chatUrl, checkOllamaEndpoint, isAbort, OllamaProvider, ollamaBody, ollamaFetch, OLLAMA_TIMEOUT_MS, trimSpaces, validModelName } from "./ollama";
import { SCENES } from "./scene";

const MESSAGES = [
  { role: "system" as const, content: "You are Maren." },
  { role: "user" as const, content: "Hola, ¿qué tal?" },
];
const reply = (content: unknown, status = 200): HttpResponse => ({ status, headers: {}, body: JSON.stringify({ model: "qwen3:8b", message: { role: "assistant", content }, done: true }) });

function fake(steps: (HttpResponse | Error)[]): { transport: SignalTransport; requests: HttpRequest[]; signals: (AbortSignal | undefined)[] } {
  const requests: HttpRequest[] = [];
  const signals: (AbortSignal | undefined)[] = [];
  let i = 0;
  const transport: SignalTransport = async (req, signal) => {
    requests.push(req);
    signals.push(signal);
    const step = steps[i++] ?? new Error("script ended");
    if (step instanceof Error) throw step;
    return step;
  };
  return { transport, requests, signals };
}

async function kindOf(p: Promise<unknown>): Promise<string> {
  try {
    await p;
    return "ok";
  } catch (e) {
    if (e instanceof ProviderError) return e.kind;
    if (isAbort(e)) return "abort";
    throw e;
  }
}

const provider = (transport: SignalTransport, signal?: AbortSignal) =>
  new OllamaProvider({ endpoint: "http://localhost:11434/", model: " qwen3:8b ", transport, ...(signal ? { signal } : {}) });

describe("Ollama request", () => {
  it("is exactly the body of the design, posted to {endpoint}/api/chat with a 120 s timeout", async () => {
    const f = fake([reply('{"say":"hi","action":"none"}')]);
    await provider(f.transport).complete({ messages: MESSAGES, maxTokens: 50 });
    expect(f.requests).toHaveLength(1);
    const req = f.requests[0]!;
    expect(req.method).toBe("POST");
    expect(req.url).toBe("http://localhost:11434/api/chat");
    expect(req.headers).toEqual({ "content-type": "application/json" });
    expect(req.timeoutMs).toBe(OLLAMA_TIMEOUT_MS);
    expect(OLLAMA_TIMEOUT_MS).toBe(120_000);
    expect(req.body).toBe(
      '{"model":"qwen3:8b","messages":[{"role":"system","content":"You are Maren."},{"role":"user","content":"Hola, ¿qué tal?"}],' +
        '"stream":false,"think":false,"format":{"type":"object","properties":{"say":{"type":"string"},"action":{"type":"string"}},"required":["say","action"]},' +
        '"options":{"temperature":0.4,"num_predict":256}}',
    );
    expect(ollamaBody("m", [])).toBe(
      '{"model":"m","messages":[],"stream":false,"think":false,"format":{"type":"object","properties":{"say":{"type":"string"},"action":{"type":"string"}},"required":["say","action"]},"options":{"temperature":0.4,"num_predict":256}}',
    );
  });

  it("joins the endpoint without doubled slashes", () => {
    expect(chatUrl(" https://h.example/ollama// ")).toBe("https://h.example/ollama/api/chat");
    expect(chatUrl("http://127.0.0.1:11434")).toBe("http://127.0.0.1:11434/api/chat");
  });

  it("passes only role and content of each message", async () => {
    const f = fake([reply("x")]);
    const extra = { role: "user" as const, content: "c", name: "secret" } as unknown as (typeof MESSAGES)[number];
    await provider(f.transport).complete({ messages: [extra] });
    expect(JSON.parse(f.requests[0]!.body).messages).toEqual([{ role: "user", content: "c" }]);
  });
});

describe("Ollama reply mapping", () => {
  it("returns message.content of a 200 reply", async () => {
    const f = fake([reply('{"say":"Hola","action":"none"}')]);
    await expect(provider(f.transport).complete({ messages: MESSAGES })).resolves.toEqual({ text: '{"say":"Hola","action":"none"}', provider: "ollama" });
  });

  it.each([
    ["429 is rate_limit", { status: 429, headers: {}, body: "" }, "rate_limit"],
    ["500 is unavailable", { status: 500, headers: {}, body: '{"error":"boom"}' }, "unavailable"],
    ["404 (model not pulled) is unavailable", { status: 404, headers: {}, body: '{"error":"model not found"}' }, "unavailable"],
    ["a redirect is unavailable", { status: 302, headers: {}, body: "" }, "unavailable"],
    ["an opaque redirect (status 0) is unavailable", { status: 0, headers: {}, body: "" }, "unavailable"],
    ["201 is unavailable", { status: 201, headers: {}, body: "" }, "unavailable"],
    ["a body that is not JSON is invalid_output", { status: 200, headers: {}, body: "<html>" }, "invalid_output"],
    ["an empty body is invalid_output", { status: 200, headers: {}, body: "" }, "invalid_output"],
    ["no message is invalid_output", { status: 200, headers: {}, body: '{"done":true}' }, "invalid_output"],
    ["null message is invalid_output", { status: 200, headers: {}, body: '{"message":null}' }, "invalid_output"],
    ["a JSON array body is invalid_output", { status: 200, headers: {}, body: "[]" }, "invalid_output"],
    ["empty content is invalid_output", reply(""), "invalid_output"],
    ["blank content is invalid_output", reply("  \n\t\r "), "invalid_output"],
    ["a 200 body with a leading BOM is invalid_output", { status: 200, headers: {}, body: "\ufeff" + JSON.stringify({ message: { content: "x" } }) }, "invalid_output"],
    ["non-string content is invalid_output", reply(42), "invalid_output"],
  ])("%s", async (_name, response, kind) => {
    expect(await kindOf(provider(fake([response]).transport).complete({ messages: MESSAGES }))).toBe(kind);
  });

  it.each([
    ["a network failure is unavailable", new Error("network failure"), "unavailable"],
    ["the timeout is timeout", new TransportTimeoutError(), "timeout"],
    ["a reply over the cap is invalid_output", new ReplyTooLargeError(), "invalid_output"],
  ])("%s", async (_name, error, kind) => {
    expect(await kindOf(provider(fake([error]).transport).complete({ messages: MESSAGES }))).toBe(kind);
  });

  it("a cancel is an AbortError, not a provider error, and a cancelled provider does not call again", async () => {
    const controller = new AbortController();
    const transport: SignalTransport = (_req, signal) =>
      new Promise((_resolve, reject) => signal?.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError"))));
    const call = provider(transport, controller.signal).complete({ messages: MESSAGES });
    controller.abort();
    expect(await kindOf(call)).toBe("abort");
    const f = fake([reply("x")]);
    expect(await kindOf(provider(f.transport, controller.signal).complete({ messages: MESSAGES }))).toBe("abort");
    expect(f.requests).toHaveLength(0);
  });

  it("passes the signal to the transport", async () => {
    const controller = new AbortController();
    const f = fake([reply("x")]);
    await provider(f.transport, controller.signal).complete({ messages: MESSAGES });
    expect(f.signals[0]).toBe(controller.signal);
  });
});

describe("Ollama endpoint rule (web)", () => {
  // The table both demos share (the Android twin reads the same file).
  it.each(endpointCases.cases.map((c) => [c.endpoint, c.web] as const))("%j → %s", (endpoint, want) => {
    expect(checkOllamaEndpoint(endpoint)).toBe(want);
  });

  it("accepts model names of 1 to 100 characters without control characters", () => {
    expect(validModelName("qwen3:8b")).toBe(true);
    expect(validModelName("  llama3.2:3b-instruct-q4_K_M ")).toBe(true);
    expect(validModelName("")).toBe(false);
    expect(validModelName("   ")).toBe(false);
    expect(validModelName("a".repeat(100))).toBe(true);
    expect(validModelName("a".repeat(101))).toBe(false);
    expect(validModelName("qwen\n3")).toBe(false);
    expect(validModelName("qwen\u007f3")).toBe(false);
    // Only C0 and DEL are control characters here; C1 (U+0080-U+009F) is allowed. Length is in UTF-16 code units.
    expect(validModelName("qwen\u00853")).toBe(true);
    expect(validModelName("😀".repeat(50))).toBe(true);
    expect(validModelName("😀".repeat(50) + "a")).toBe(false);
    // A no-break space is not trimmed: it is part of the name.
    expect(validModelName("\u00A0")).toBe(true);
  });

  it("trims only space, tab, LF and CR", () => {
    expect(trimSpaces(" \t\r\nx y\n")).toBe("x y");
    expect(trimSpaces("\u00A0x\uFEFF")).toBe("\u00A0x\uFEFF");
    expect(chatUrl("\thttp://localhost:11434// \n")).toBe("http://localhost:11434/api/chat");
  });
});

/** A `Response` whose body arrives as the given chunks. */
function streamed(chunks: Uint8Array[], init: ResponseInit = {}): Response {
  const stream = new ReadableStream<Uint8Array>({
    start(c) {
      for (const chunk of chunks) c.enqueue(chunk);
      c.close();
    },
  });
  return new Response(stream, init);
}

describe("ollamaFetch", () => {
  const REQ: HttpRequest = { method: "POST", url: "http://localhost:11434/api/chat", headers: { "content-type": "application/json" }, body: "{}", timeoutMs: 1000 };

  it("posts without credentials, follows no redirect and returns status and body", async () => {
    let init: RequestInit | undefined;
    const t = ollamaFetch(async (_url, i) => {
      init = i;
      return new Response('{"message":{"content":"x"}}', { status: 200 });
    });
    await expect(t(REQ)).resolves.toEqual({ status: 200, headers: {}, body: '{"message":{"content":"x"}}' });
    expect(init).toMatchObject({ method: "POST", credentials: "omit", redirect: "manual", cache: "no-store", body: "{}" });
  });

  it("reads a reply of exactly the cap and refuses one byte more, while streaming and by content-length", async () => {
    const exact = ollamaFetch(async () => streamed([new Uint8Array(MAX_BODY_BYTES - 10), new Uint8Array(10)]));
    expect((await exact(REQ)).body.length).toBe(MAX_BODY_BYTES);
    const over = ollamaFetch(async () => streamed([new Uint8Array(MAX_BODY_BYTES), new Uint8Array(1)]));
    await expect(over(REQ)).rejects.toBeInstanceOf(ReplyTooLargeError);
    const declared = ollamaFetch(async () => new Response("x", { headers: { "content-length": String(MAX_BODY_BYTES + 1) } }));
    await expect(declared(REQ)).rejects.toBeInstanceOf(ReplyTooLargeError);
  });

  it("checks the status first: a non-200 reply over the cap is returned with an empty body, not read", async () => {
    const huge = (status: number) =>
      new Response(
        new ReadableStream<Uint8Array>({
          pull(c) {
            c.enqueue(new Uint8Array(MAX_BODY_BYTES + 1));
            c.close();
          },
        }),
        { status, headers: { "content-length": String(MAX_BODY_BYTES + 1) } },
      );
    await expect(ollamaFetch(async () => huge(429))(REQ)).resolves.toEqual({ status: 429, headers: {}, body: "" });
    await expect(ollamaFetch(async () => huge(500))(REQ)).resolves.toEqual({ status: 500, headers: {}, body: "" });
    expect(await kindOf(provider(ollamaFetch(async () => huge(429))).complete({ messages: MESSAGES }))).toBe("rate_limit");
    expect(await kindOf(provider(ollamaFetch(async () => huge(500))).complete({ messages: MESSAGES }))).toBe("unavailable");
    await expect(ollamaFetch(async () => huge(200))(REQ)).rejects.toBeInstanceOf(ReplyTooLargeError);
  });

  it("times out with a TransportTimeoutError", async () => {
    const t = ollamaFetch((_url, init) => new Promise((_resolve, reject) => init?.signal?.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")))));
    await expect(t({ ...REQ, timeoutMs: 20 })).rejects.toBeInstanceOf(TransportTimeoutError);
  });

  it("turns the caller's abort into an AbortError, also before the call", async () => {
    const controller = new AbortController();
    let calls = 0;
    const t = ollamaFetch((_url, init) => {
      calls++;
      return new Promise((_resolve, reject) => init?.signal?.addEventListener("abort", () => reject(new TypeError("fetch aborted"))));
    });
    const pending = t(REQ, controller.signal);
    controller.abort();
    const e = await pending.catch((x: unknown) => x);
    expect(isAbort(e)).toBe(true);
    const again = await t(REQ, controller.signal).catch((x: unknown) => x);
    expect(isAbort(again)).toBe(true);
    expect(calls).toBe(1);
  });

  it("hides the detail of any other failure", async () => {
    const t = ollamaFetch(async () => {
      throw new TypeError("Failed to fetch http://secret.example");
    });
    const e = (await t(REQ).catch((x: unknown) => x)) as Error;
    expect(e.message).toBe("network failure");
  });
});

describe("Ollama behind the rules", () => {
  it("a real-looking reply becomes a model turn, and an unreachable server a fallback turn", async () => {
    const { spec } = SCENES.en;
    const ok = fake([reply('{"say":"Good day, traveller.","action":"none"}')]);
    const turn = await takeTurn(spec, initialState(spec), "Hello!", provider(ok.transport));
    expect(turn.source).toBe("model");
    expect(turn.say).toBe("Good day, traveller.");
    const down = fake([new Error("network failure")]);
    const failed = await takeTurn(spec, initialState(spec), "Hello!", provider(down.transport));
    expect(failed).toMatchObject({ source: "fallback", reason: "provider_error", errorKind: "unavailable", attempts: 1 });
  });

  it("a cancel propagates out of takeTurn instead of becoming a fallback", async () => {
    const { spec } = SCENES.es;
    const controller = new AbortController();
    controller.abort();
    const e = await takeTurn(spec, initialState(spec), "Hola", provider(fake([]).transport, controller.signal)).catch((x: unknown) => x);
    expect(isAbort(e)).toBe(true);
  });
});
