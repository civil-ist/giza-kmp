package mobi.giza.compose

import mobi.giza.android.BuildConfig

actual fun isDevelopmentBuild(): Boolean = BuildConfig.DEBUG
