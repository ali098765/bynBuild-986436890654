package com.uciran.ucdub

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** Shows the whole app in Arabic (right to left), whatever the phone language is. */
fun arabic(base: Context): Context {
    val config = Configuration(base.resources.configuration)
    val locale = Locale.forLanguageTag("ar")
    config.setLocale(locale)
    config.setLayoutDirection(locale)
    return base.createConfigurationContext(config)
}
