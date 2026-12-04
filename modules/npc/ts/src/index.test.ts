import { describe, expect, it } from "vitest";
import * as api from "./index.js";

describe("public API", () => {
  it("exports only the documented runtime values", () => {
    expect(Object.keys(api).sort()).toEqual(
      ["NpcError", "PROMPT_REPLY_LINE", "SAY_SCHEMA", "initialState", "phraseMatches", "runFixture", "runScenario", "takeTurn", "validateSpec"].sort(),
    );
  });

  it("NpcError carries its kind", () => {
    const e = new api.NpcError("invalid_input", "x");
    expect(e.kind).toBe("invalid_input");
    expect(e.message).toBe("invalid_input: x");
    expect(e.name).toBe("NpcError");
  });

  it("pins the reply line and the schema", () => {
    expect(api.PROMPT_REPLY_LINE).toBe('Reply with one JSON object: {"say": "<your reply, at most 400 characters>", "action": "<action id or none>"}');
    expect(api.SAY_SCHEMA).toStrictEqual({ type: "object", required: ["say"], properties: { say: { type: "string", minLength: 1, maxLength: 400 } } });
  });
});
