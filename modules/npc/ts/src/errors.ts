export type NpcErrorKind = "invalid_spec" | "invalid_input";

/** Every contract error of this module. The message is `<kind>: <detail>`; only the prefix is pinned. */
export class NpcError extends Error {
  readonly kind: NpcErrorKind;

  constructor(kind: NpcErrorKind, detail: string) {
    super(`${kind}: ${detail}`);
    this.name = "NpcError";
    this.kind = kind;
  }
}
