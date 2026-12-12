package id.nookwatch.camera.core

import java.util.Locale

/** Supported app UI languages. English is always the default on first launch. */
enum class AppLanguage(val tag: String) {
    EN("en"),
    ID("id");

    fun toLocale(): Locale = when (this) {
        EN -> Locale.ENGLISH
        ID -> Locale.forLanguageTag("id")
    }

    companion object {
        val DEFAULT: AppLanguage = EN

        fun fromTag(raw: String?): AppLanguage = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "id", "in", "id-id", "in-id" -> ID
            else -> DEFAULT
        }
    }
}

/** Minimal key-value storage abstraction for JVM-testable locale persistence. */
interface LangStore {
    fun readTag(): String?
    fun writeTag(tag: String)
}

/**
 * Explicit app locale policy:
 * - Always defaults to English ([AppLanguage.EN]) when no preference has been saved,
 *   even when the Android device system locale is Indonesian.
 * - [select] persists the new choice and returns true only when the active language
 *   actually changed, preventing unnecessary activity recreation loops.
 */
object AppLocaleController {
    const val PREFS_NAME = "nookwatch.prefs.v1"
    const val KEY_LANG = "app_lang"

    fun current(store: LangStore): AppLanguage = AppLanguage.fromTag(store.readTag())

    fun select(store: LangStore, next: AppLanguage): Boolean {
        val storedRaw = store.readTag()
        val prev = AppLanguage.fromTag(storedRaw)
        if (prev == next && storedRaw == next.tag) return false
        store.writeTag(next.tag)
        return prev != next
    }
}
