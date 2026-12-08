package mobi.giza.compose

import kotlin.experimental.ExperimentalNativeApi

@OptIn(ExperimentalNativeApi::class)
actual fun isDevelopmentBuild(): Boolean = kotlin.native.Platform.isDebugBinary
