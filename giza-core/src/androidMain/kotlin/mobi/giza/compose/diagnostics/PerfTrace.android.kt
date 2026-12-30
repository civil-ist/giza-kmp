package mobi.giza.compose.diagnostics

import android.os.Trace

@PublishedApi
internal actual fun beginTraceSection(label: String): Boolean {
    // A section name is cut off at 127 characters by the platform.
    Trace.beginSection("giza:$label".take(127))
    return true
}

@PublishedApi
internal actual fun endTraceSection() = Trace.endSection()
