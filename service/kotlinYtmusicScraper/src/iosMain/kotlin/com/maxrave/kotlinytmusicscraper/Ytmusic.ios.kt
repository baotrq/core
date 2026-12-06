package com.maxrave.kotlinytmusicscraper

import platform.Foundation.NSLocale
import platform.Foundation.countryCode
import platform.Foundation.currentLocale
import platform.Foundation.languageCode

// Android returns Locale.country / Locale.language: the country is the region part (gl), the language the language part (hl).
actual fun getCountry(): String = NSLocale.currentLocale.countryCode ?: "US"

actual fun getLanguage(): String = NSLocale.currentLocale.languageCode
