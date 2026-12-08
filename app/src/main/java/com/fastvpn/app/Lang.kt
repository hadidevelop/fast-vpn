package com.fastvpn.app

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

// The app's language, chosen in the settings, over the phone's.
object Lang {
    fun wrap(base: Context): Context {
        AppSettings.init(base)
        val tag = when (AppSettings.value.language) {
            Language.FA -> "fa"
            Language.EN -> "en"
            Language.SYSTEM -> return base
        }
        val locale = Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }
}
