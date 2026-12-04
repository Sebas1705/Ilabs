package es.sebas1705.ilabs.npc

/** The kinds of [NpcException], with their contract wire names. */
enum class NpcErrorKind(val wire: String) {
    INVALID_SPEC("invalid_spec"),
    INVALID_INPUT("invalid_input"),
}

/** Every contract error of this module. The message is `<kind>: <detail>`; only the prefix is pinned. */
class NpcException(val kind: NpcErrorKind, detail: String) : Exception("${kind.wire}: $detail")

internal fun invalidSpec(detail: String): Nothing = throw NpcException(NpcErrorKind.INVALID_SPEC, detail)

internal fun invalidInput(detail: String): Nothing = throw NpcException(NpcErrorKind.INVALID_INPUT, detail)
