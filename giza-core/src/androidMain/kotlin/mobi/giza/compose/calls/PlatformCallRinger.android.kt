package mobi.giza.compose.calls

import mobi.giza.android.calls.AndroidCallRinger
import mobi.giza.compose.PlatformContext

actual fun platformCallRinger(context: PlatformContext): CallRinger = AndroidCallRinger(context)
