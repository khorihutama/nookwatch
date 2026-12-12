package id.nookwatch.camera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class AppLocaleAndStringsTest {

    private class MemoryLangStore(private var value: String? = null) : LangStore {
        var writes = 0
        override fun readTag(): String? = value
        override fun writeTag(tag: String) {
            writes++
            value = tag
        }
    }

    @Test
    fun defaultsToEnglishEvenWhenSystemLocaleIsIndonesian() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("id-ID"))
            val store = MemoryLangStore()
            assertEquals(AppLanguage.EN, AppLocaleController.current(store))
            assertEquals("en", AppLocaleController.current(store).toLocale().language)

            Locale.setDefault(Locale.Builder().setLanguage("in").setRegion("ID").build())
            assertEquals(AppLanguage.EN, AppLocaleController.current(store))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun switchesBetweenEnglishAndIndonesianWithPersistenceAndNoRecreateLoop() {
        val store = MemoryLangStore()
        // Already default EN: selecting EN records tag once but returns false (no recreate).
        assertFalse(AppLocaleController.select(store, AppLanguage.EN))
        assertEquals("en", store.readTag())
        assertEquals(1, store.writes)

        // Re-selecting EN is a complete no-op.
        assertFalse(AppLocaleController.select(store, AppLanguage.EN))
        assertEquals(1, store.writes)

        // Switching EN -> ID returns true and persists "id".
        assertTrue(AppLocaleController.select(store, AppLanguage.ID))
        assertEquals(AppLanguage.ID, AppLocaleController.current(store))
        assertEquals("id", store.readTag())
        assertEquals("id", AppLanguage.ID.toLocale().language)

        // Re-selecting ID returns false (no recreate loop).
        assertFalse(AppLocaleController.select(store, AppLanguage.ID))

        // Switching ID -> EN returns true and persists "en".
        assertTrue(AppLocaleController.select(store, AppLanguage.EN))
        assertEquals(AppLanguage.EN, AppLocaleController.current(store))
        assertEquals("en", store.readTag())
    }

    @Test
    fun normalisesLegacyAndInvalidTagsSafely() {
        assertEquals(AppLanguage.EN, AppLanguage.fromTag(null))
        assertEquals(AppLanguage.EN, AppLanguage.fromTag(""))
        assertEquals(AppLanguage.EN, AppLanguage.fromTag("en"))
        assertEquals(AppLanguage.EN, AppLanguage.fromTag("fr"))
        assertEquals(AppLanguage.ID, AppLanguage.fromTag("id"))
        assertEquals(AppLanguage.ID, AppLanguage.fromTag("in"))
        assertEquals(AppLanguage.ID, AppLanguage.fromTag("id-ID"))
        assertEquals(AppLanguage.ID, AppLanguage.fromTag("IN-ID"))
    }

    @Test
    fun englishAndIndonesianStringResourcesHaveFullParityAndNoMojibake() {
        val enFile = locateResFile("src/main/res/values/strings.xml")
        val idFile = locateResFile("src/main/res/values-in/strings.xml")

        val en = parseStrings(enFile)
        val id = parseStrings(idFile)

        assertTrue("Expected >150 string entries", en.size > 150)
        assertEquals("Missing/extra keys between values/strings.xml and values-in/strings.xml", en.keys, id.keys)

        val fmtPattern = Regex("%\\d+\\$[sd]")
        val mojibakePattern = Regex("\u00e2\u20ac|\u00c3")

        for (key in en.keys) {
            val enVal = en.getValue(key)
            val idVal = id.getValue(key)
            assertTrue("Empty EN value for $key", enVal.isNotBlank())
            assertTrue("Empty ID value for $key", idVal.isNotBlank())
            assertFalse("Mojibake in EN $key: $enVal", mojibakePattern.containsMatchIn(enVal))
            assertFalse("Mojibake in ID $key: $idVal", mojibakePattern.containsMatchIn(idVal))
            assertFalse("Em dash in EN $key: $enVal", enVal.contains('—'))
            assertFalse("Em dash in ID $key: $idVal", idVal.contains('—'))

            val enSpecs = fmtPattern.findAll(enVal).map { it.value }.sorted().toList()
            val idSpecs = fmtPattern.findAll(idVal).map { it.value }.sorted().toList()
            assertEquals("Format specifier mismatch for $key", enSpecs, idSpecs)
        }

        // Spot-check English defaults vs Indonesian translations.
        assertEquals("Nookwatch Camera", en["app_name"])
        assertEquals("Nookwatch Kamera", id["app_name"])
        assertEquals("Show pairing QR", en["show_pairing"])
        assertEquals("Tampilkan QR pairing", id["show_pairing"])
        assertEquals("Revoke all sessions", en["revoke_all"])
        assertEquals("Cabut semua sesi", id["revoke_all"])
        assertEquals("Switch to front camera", en["switch_to_front_camera"])
        assertEquals("Ganti ke kamera depan", id["switch_to_front_camera"])
        assertEquals("Back camera", en["fact_lens_back"])
        assertEquals("Kamera belakang", id["fact_lens_back"])
    }

    private fun locateResFile(rel: String): File {
        val direct = File(rel)
        if (direct.exists()) return direct
        val fromRoot = File("app/$rel")
        if (fromRoot.exists()) return fromRoot
        error("Could not locate $rel from ${File(".").absolutePath}")
    }

    private fun parseStrings(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i)
            val name = el.attributes.getNamedItem("name").nodeValue
            map[name] = el.textContent
        }
        return map
    }
}
