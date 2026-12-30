package mobi.giza.compose.diagnostics

@PublishedApi
internal actual fun beginTraceSection(label: String): Boolean = false

@PublishedApi
internal actual fun endTraceSection() = Unit
