package es.sebas1705.ilabs.npc

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Source-level rules of the contract logic (clarification 20) and the public surface of the main package. */
class SourceRulesTest {
    private fun upFrom(path: String): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, path)
            if (candidate.exists()) return candidate
            dir = dir.parentFile
        }
        error("$path not found above ${System.getProperty("user.dir")}")
    }

    private fun mainSources(): List<File> =
        upFrom("modules/npc/kotlin/src/commonMain").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun code(file: File): String =
        file.readLines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") || it.trimStart().startsWith("/**") }.joinToString("\n")

    @Test
    fun hasTheExpectedFiles() {
        assertTrue(mainSources().size >= 8)
    }

    @Test
    fun contractLogicAvoidsUnicodeAwareAndRegexCalls() {
        val forbidden = listOf(
            "lowercase(", "uppercase(", ".isLetter", ".isDigit", ".isWhitespace", ".isLetterOrDigit", "isBlank()", "isNotBlank",
            "Regex", "toRegex", "String.format", "ignoreCase", ".trim(", "trim()", "trimStart", "trimEnd", ".split(", ".replace(",
            "toIntOrNull", "intOrNull", "longOrNull", "toLowerCase", "toUpperCase", "codePointAt(", "Normalizer", "java.",
            // `content` of a number, boolean or null is its text: primitives are only read through checked helpers
            "jsonPrimitive", "BigDecimal", "booleanOrNull", "contentOrNull", "!!",
            // it would swallow a cancellation without a `catch (` line
            "runCatching",
        )
        val problems = mutableListOf<String>()
        for (file in mainSources()) {
            val text = code(file)
            for (token in forbidden) if (token in text) problems += "${file.name}: $token"
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun onlyNpcExceptionAndProviderAndStructuredErrorsAreCaught() {
        val allowed = mapOf(
            "Turn.kt" to setOf("StructuredException", "ProviderException"),
            "Contract.kt" to setOf("NpcException"),
        )
        val problems = mutableListOf<String>()
        for (file in mainSources()) {
            for (line in code(file).lines()) {
                val at = line.indexOf("catch (")
                if (at < 0) continue
                val type = line.substring(at + "catch (".length).substringAfter(":").substringBefore(")").trim()
                if (type !in allowed[file.name].orEmpty()) problems += "${file.name}: $line"
            }
        }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun onlyTheLibraryApiAndPinnedConstantsArePublicInTheMainPackage() {
        val publicTopLevel = Regex("^(?:data |sealed |enum )?(?:class|interface|object|fun|suspend fun|val|const val|typealias)\\s+(?:<[^>]+>\\s+)?([A-Za-z_]+)", RegexOption.MULTILINE)
        val names = mainSources().filter { it.parentFile.name != "contract" }.flatMap { f ->
            code(f).lines().filter { line -> line.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("private") && !line.startsWith("internal") && !line.startsWith(")") }
                .mapNotNull { publicTopLevel.find(it)?.groupValues?.get(1) }
        }.toSet()
        val api = setOf(
            "NpcErrorKind", "NpcException", "Condition", "Effects", "MemorySpec", "Fact", "Action", "Reaction", "Guard", "Disposition",
            "NpcSpec", "Memory", "NpcState", "TurnOptions", "TurnSource", "TurnReason", "TurnResult", "ScenarioSummary", "ScenarioResult",
            "validateSpec", "phraseMatches", "initialState", "takeTurn", "runScenario", "PROMPT_REPLY_LINE", "SAY_SCHEMA",
        )
        assertEquals(api, names)
    }
}
