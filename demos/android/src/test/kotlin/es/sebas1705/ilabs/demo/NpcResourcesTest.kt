package es.sebas1705.ilabs.demo

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** The Android resource compiler lets a locale miss a key or change a placeholder, so check the NPC strings here. */
class NpcResourcesTest {
    private fun strings(dir: String): Map<String, String> {
        val file = File("src/main/res/$dir/strings.xml")
        assertTrue("missing ${file.absolutePath}", file.exists())
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .filter { it.getAttribute("name").let { n -> n.startsWith("npc_") || n.startsWith("home_npc_") } }
            .associate { it.getAttribute("name") to it.textContent }
    }

    private val placeholder = Regex("""%(\d+)\$[a-z]""")

    @Test
    fun bothLocalesDefineTheSameNpcStringsWithTheSamePlaceholdersAndNoneIsBlank() {
        val en = strings("values")
        val es = strings("values-es")
        assertTrue("expected the NPC strings, got ${en.size}", en.size > 90)
        assertEquals(en.keys, es.keys)
        for ((key, text) in en) {
            assertTrue("$key is empty in en", text.isNotBlank())
            assertTrue("$key is empty in es", es.getValue(key).isNotBlank())
            val a = placeholder.findAll(text).map { it.value }.sorted().toList()
            val b = placeholder.findAll(es.getValue(key)).map { it.value }.sorted().toList()
            assertEquals(key, a, b)
        }
    }

    @Test
    fun theSceneLanguageOfEachLocaleIsTheSceneFileItLoads() {
        assertEquals(NpcLang.EN, NpcLang.of(strings("values").getValue("npc_scene_lang")))
        assertEquals(NpcLang.ES, NpcLang.of(strings("values-es").getValue("npc_scene_lang")))
    }
}
