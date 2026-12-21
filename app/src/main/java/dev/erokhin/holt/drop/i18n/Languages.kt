package dev.erokhin.holt.drop.i18n

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import dev.erokhin.holt.drop.Prefs
import java.util.Locale

/**
 * The app's languages, as in Holt Web: English, Deutsch, Polski. The texts are Android resources
 * (values-de, values-pl), so whatever a language lacks comes from English. None chosen follows
 * the TV's language when there are texts for it, otherwise English.
 *
 * Activities and the service read their texts through [wrap]; choosing a language recreates the
 * screen ([dev.erokhin.holt.drop.ui.LanguageDialog]).
 */
object Languages {
    data class Language(val code: String, val name: String)

    const val ENGLISH = "en"

    /** English first, then by name: each in its own language. */
    val available = listOf(
        Language(ENGLISH, "English"),
        Language("de", "Deutsch"),
        Language("pl", "Polski"),
    )

    /** The user's pick: a code, or "" when following the TV. */
    fun chosen(context: Context): String =
        Prefs.language(context).takeIf { code -> available.any { it.code == code } } ?: ""

    fun choose(context: Context, code: String) = Prefs.setLanguage(context, code)

    /** The language on screen now. */
    fun current(context: Context): String = chosen(context).ifEmpty { systemCode() }

    /** The language following the TV gives (its name, for the choice). */
    fun systemName(): String = available.first { it.code == systemCode() }.name

    private fun systemCode(): String {
        val tv = Resources.getSystem().configuration.locales[0]
        return available.firstOrNull { it.code == tv.language }?.code ?: ENGLISH
    }

    /** [base] with the chosen language; [base] itself when following the TV. */
    fun wrap(base: Context): Context {
        val code = chosen(base)
        if (code.isEmpty()) return base
        val config = Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag(code)) }
        return base.createConfigurationContext(config)
    }
}
