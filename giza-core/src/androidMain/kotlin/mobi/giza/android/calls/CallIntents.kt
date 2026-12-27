package mobi.giza.android.calls

import android.content.Intent
import android.net.Uri
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Makes a call's Answer, Decline and Hang up intents that call's own. docs/p2p-voice-calls.md, D5.
 *
 * Android matches a PendingIntent by its action, data, type, component and categories -- not its
 * extras -- and FLAG_UPDATE_CURRENT rewrites the extras of the one that matches. With the call id
 * only in an extra, a notification still showing for one call would come to carry the next call's
 * id. With the id as the intent's data, every call's actions are different PendingIntents, and an
 * action reads the id back from the data alone.
 */
internal object CallIntents {
    private const val SCHEME = "giza-call"

    /** The data for [callId]'s actions. The peer picks the id, so it is encoded. */
    fun dataFor(callId: String): String = "$SCHEME:" + URLEncoder.encode(callId, Charsets.UTF_8.name())

    /** The call id in [data], or null for anything not made by [dataFor]. */
    fun callIdOf(data: String?): String? {
        val encoded = data?.removePrefix("$SCHEME:")?.takeIf { it != data } ?: return null
        return runCatching { URLDecoder.decode(encoded, Charsets.UTF_8.name()) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun bind(intent: Intent, callId: String): Intent = intent.setData(Uri.parse(dataFor(callId)))

    fun callIdOf(intent: Intent): String? = callIdOf(intent.dataString)
}
