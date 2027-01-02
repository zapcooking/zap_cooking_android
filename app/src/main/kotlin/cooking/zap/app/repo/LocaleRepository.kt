package cooking.zap.app.repo

import android.app.Application
import android.os.Build
import android.app.LocaleManager
import android.os.LocaleList
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

object LocaleRepository {
    data class Language(val code: String, val displayName: String)

    val supportedLanguages = listOf(
        Language("system", "System Default"),
        Language("en", "English"),
        Language("de", "Deutsch"),
        Language("es", "Español"),
        Language("fr", "Français"),
        Language("it", "Italiano"),
        Language("ja", "日本語"),
        Language("ko", "한국어"),
        Language("nl", "Nederlands"),
        Language("pt", "Português"),
        Language("ru", "Русский"),
        Language("zh", "中文")
    )

    fun applyLanguage(context: Context, languageCode: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val localeManager = context.getSystemService(LocaleManager::class.java)
            if (languageCode == "system") {
                localeManager.applicationLocales = LocaleList.getEmptyLocaleList()
            } else {
                val locale = Locale.forLanguageTag(languageCode)
                localeManager.applicationLocales = LocaleList(locale)
            }
        } else {
            val localeList = if (languageCode == "system") {
                LocaleListCompat.getEmptyLocaleList()
            } else {
                LocaleListCompat.forLanguageTags(languageCode)
            }
            AppCompatDelegate.setApplicationLocales(localeList)
        }
    }

    fun getLanguageDisplayName(code: String): String {
        return supportedLanguages.find { it.code == code }?.displayName ?: code
    }

    fun wrapContext(context: Context, languageCode: String): Context {
        val targetLanguage = useLocale(context, languageCode) ?: return context

        // The texts are picked by language alone: with a region and script, Android
        // wouldn't find our Chinese for someone in Taiwan.
        val locale = Locale.forLanguageTag(targetLanguage)
        // A copy: changing the context's own configuration would lose the phone's region there.
        val config = Configuration(context.resources.configuration)
        config.setLocales(LocaleList(locale))

        return context.createConfigurationContext(config)
    }

    /**
     * Sets the default for numbers and dates: the app's language with the phone's region.
     * Returns the language code, or null when the phone's language isn't one of ours.
     *
     * Android sets the default itself when the phone's settings change, so this runs then too.
     */
    fun useLocale(context: Context, languageCode: String): String? {
        val current = getSystemLocale(context)
        val language = if (languageCode == "system") {
            supportedLanguages.find { it.code == current?.language }?.code
        } else {
            languageCode
        } ?: return null
        Locale.setDefault(localeForNumbers(language, current, getPhoneLocale(context)))
        return language
    }

    /**
     * [language] with the region of [current], the locale the app runs in, when that is the same
     * language. Otherwise with the region of [phone]. The region decides how numbers are written:
     * 1.5 in Mexico is 1,5 in Spain.
     */
    internal fun localeForNumbers(language: String, current: Locale?, phone: Locale?): Locale {
        val region = current?.takeIf { it.language == language }?.country?.ifEmpty { null }
            ?: phone?.country.orEmpty()
        return Locale.Builder().setLanguage(language).setRegion(region).build()
    }

    /** The first locale in the phone's own settings, whatever language the app is set to. */
    private fun getPhoneLocale(context: Context): Locale? {
        val locales = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java)?.systemLocales
        } else {
            Resources.getSystem().configuration.locales
        }
        return locales?.takeIf { !it.isEmpty }?.get(0)
    }

    /** The locale the app runs in: the one set for this app, or else the phone's. */
    private fun getSystemLocale(context: Context): Locale? {
        val appLocale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java)
                ?.applicationLocales?.takeIf { !it.isEmpty }?.get(0)
        } else {
            AppCompatDelegate.getApplicationLocales().takeIf { !it.isEmpty }?.get(0)
        }
        return appLocale ?: context.resources.configuration.locales[0]
    }

    fun getCurrentLocale(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val localeManager = android.app.Application().getSystemService(LocaleManager::class.java)
            val locales = localeManager.applicationLocales
            return if (locales.isEmpty) "system" else locales[0]?.language ?: "system"
        } else {
            val locales = AppCompatDelegate.getApplicationLocales()
            return if (locales.isEmpty) "system" else locales[0]?.language ?: "system"
        }
    }
}
