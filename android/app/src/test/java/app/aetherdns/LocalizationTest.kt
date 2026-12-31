package app.aetherdns

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalizationTest {
    private fun resources(localeDir: String): Map<String, String> {
        val dir = File("src/main/res/$localeDir")
        assertTrue(dir.isDirectory, "missing $localeDir")
        val strings = File(dir, "strings.xml")
        assertTrue(strings.isFile, "missing $dir/strings.xml")
        val pattern = Regex("""<string name="([^"]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        return pattern.findAll(strings.readText(Charsets.UTF_8))
            .associate { match -> match.groupValues[1] to match.groupValues[2] }
    }

    private fun placeholders(value: String): List<String> =
        Regex("""%(\d+)\$[sd]""").findAll(value).map { it.value }.sorted().toList()

    @Test
    fun englishAndPersianStringsHaveExactKeyAndPlaceholderParity() {
        val en = resources("values")
        val fa = resources("values-fa")
        assertTrue(en.isNotEmpty())
        assertEquals(en.keys.sorted(), fa.keys.sorted())
        en.forEach { (key, english) ->
            val persian = fa.getValue(key)
            assertTrue(persian.isNotBlank(), "empty Persian string $key")
            assertEquals(placeholders(english), placeholders(persian), "placeholder mismatch $key")
        }
    }

    @Test
    fun onlyEnglishAndPersianLocalesExist() {
        val resDir = File("src/main/res")
        val localeDirs = resDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("values-") }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
        assertEquals(listOf("values-fa"), localeDirs)
        val russianDir = File(resDir, "values-ru")
        assertTrue(!russianDir.exists())
    }
}
