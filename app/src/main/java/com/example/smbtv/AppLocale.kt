package com.example.smbtv

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** App-wide UI language, stored apart from the general settings so every activity can read it early. */
object AppLocale {
    const val ENGLISH = "en"
    const val CHINESE = "zh-CN"

    private const val PREFS = "smb_tv"
    private const val KEY_LANGUAGE = "language"

    fun current(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LANGUAGE, ENGLISH) ?: ENGLISH

    fun save(context: Context, tag: String) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LANGUAGE, tag).apply()

    /** Wraps [context] so its resources resolve strings in the saved language. */
    fun wrap(context: Context): Context {
        val locale = Locale.forLanguageTag(current(context))
        Locale.setDefault(locale)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        return context.createConfigurationContext(config)
    }
}
