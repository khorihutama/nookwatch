package id.nookwatch.camera.ui

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import id.nookwatch.camera.core.AppLanguage
import id.nookwatch.camera.core.AppLocaleController
import id.nookwatch.camera.core.LangStore

/**
 * Android Context locale wrapper using explicit SharedPreferences storage.
 * Works with platform Activity/Service (no AndroidX AppCompat dependency) and
 * avoids recreate loops by only recreating when [select] returns true.
 */
object LocaleHelper {
    private fun store(context: Context): LangStore {
        val prefs = context.getSharedPreferences(AppLocaleController.PREFS_NAME, Context.MODE_PRIVATE)
        return object : LangStore {
            override fun readTag(): String? = prefs.getString(AppLocaleController.KEY_LANG, null)
            override fun writeTag(tag: String) {
                prefs.edit().putString(AppLocaleController.KEY_LANG, tag).apply()
            }
        }
    }

    fun current(context: Context): AppLanguage = AppLocaleController.current(store(context))

    /** Persists [language] and returns true only if the active language changed. */
    fun select(context: Context, language: AppLanguage): Boolean =
        AppLocaleController.select(store(context), language)

    /** Returns a Context whose resources resolve strictly to the saved app language (default EN). */
    fun wrap(base: Context): Context {
        val locale = current(base).toLocale()
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLocales(LocaleList(locale))
        return base.createConfigurationContext(config)
    }
}
