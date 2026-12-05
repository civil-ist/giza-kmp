package mobi.giza.compose.extensions

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.utils.Log as QuartzLog
import com.vitorpamplona.quartz.utils.LogLevel
import com.vitorpamplona.quartz.utils.LogSink

/**
 * Parses a Nostr event JSON string without calling Quartz's [Event.fromJsonOrNull], which logs
 * the complete raw JSON payload to `com.vitorpamplona.quartz.utils.Log.w` on parse failure.
 *
 * Use this whenever parsing decrypted Marmot/MLS, NIP-17, or NIP-4E inner payloads so malformed
 * plaintext never leaks into Quartz logs.
 */
internal fun parseEventQuietlyOrNull(json: String): Event? = try {
    Event.fromJson(json)
} catch (_: Exception) {
    null
}

/**
 * Wraps Quartz's global [com.vitorpamplona.quartz.utils.Log.sink] so upstream library code
 * (such as `marmot`'s `MarmotInboundProcessor` calling `Event.fromJsonOrNull` on decrypted inner
 * payloads) cannot leak raw JSON plaintexts through `Event` parse warnings.
 */
internal object QuartzLogRedaction {
    private const val EVENT_PARSE_PREFIX = "Unable to parse event JSON:"

    private class RedactingSink(private val delegate: LogSink) : LogSink {
        override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
            val safeMessage = redact(tag, message)
            val safeThrowable = if (safeMessage !== message) null else throwable
            delegate.log(level, tag, safeMessage, safeThrowable)
        }
    }

    internal fun redact(tag: String, message: String): String {
        if (tag == "Event" && message.startsWith(EVENT_PARSE_PREFIX)) {
            return "$EVENT_PARSE_PREFIX <redacted>"
        }
        return message
    }

    fun install() {
        val current = QuartzLog.sink
        if (current is RedactingSink) return
        QuartzLog.sink = RedactingSink(current)
    }
}
