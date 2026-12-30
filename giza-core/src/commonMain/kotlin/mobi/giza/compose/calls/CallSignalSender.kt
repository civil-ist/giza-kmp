package mobi.giza.compose.calls

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nipACWebRtcCalls.tags.CallType
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.nostr.call.CallSignal
import mobi.giza.compose.nostr.call.CallSignalWraps
import mobi.giza.compose.nostr.media.MembershipFence
import mobi.giza.compose.nostr.media.WrapPublisher

/** One NIP-AC event for [CallManager] to send. docs/p2p-voice-calls.md, D1. */
data class OutgoingCallSignal(
    val type: CallSignal.Type,
    val callId: String,
    /** The keys the event's `p` tags name. */
    val recipients: Set<HexKey>,
    /** Who gets a wrap of it: the recipients, and for an answer or a reject, the sender too. */
    val wrapTo: Set<HexKey>,
    val content: String,
    val callType: CallType? = null,
    /** The room hint a group call's events carry (docs/p2p-group-calls.md, G4). */
    val roomHint: String? = null,
    /**
     * A group call's room: each wrap to one of its members goes out only while they are one
     * ([MembershipFence], G5). Null for a one-to-one call.
     */
    val roomId: String? = null,
)

/** Sends call signalling. True when every wrap reached at least one relay of its recipient. */
fun interface CallSignalSender {
    suspend fun send(signal: OutgoingCallSignal): Boolean
}

/**
 * [CallSignalSender] over Nostr: NIP-AC's "sign once, wrap per recipient", each wrap published to
 * its recipient's DM relays, the ones every NIP-17 wrap to them goes to ([WrapPublisher]). There
 * is no stored fallback, unlike a file's signals: NIP-AC readers listen for kind 21059 only, and
 * a call wrap that sat on a relay would be stale before anyone read it.
 */
class NostrCallSignalSender(
    private val signer: NostrSigner,
    private val publisher: WrapPublisher,
    private val now: () -> Long,
    private val fence: MembershipFence = MembershipFence.shared,
) : CallSignalSender {
    private val logger = Logger.withTag("NostrCallSignalSender")

    override suspend fun send(signal: OutgoingCallSignal): Boolean {
        val at = now()
        val event = CallSignalWraps.sign(
            signer = signer,
            type = signal.type,
            recipients = signal.recipients,
            callId = signal.callId,
            content = signal.content,
            createdAt = at,
            callType = signal.callType,
            roomHint = signal.roomHint,
        )
        var all = true
        for (recipient in signal.wrapTo) {
            val ok = try {
                val wrap = CallSignalWraps.wrap(event, recipient, at)
                val room = signal.roomId
                if (room == null || recipient.equals(signer.pubKey, ignoreCase = true)) {
                    publisher.publish(wrap, recipient)
                } else {
                    // Someone removed from the room gets nothing more, network addresses least of all.
                    fence.admit(room, recipient) { publisher.publish(wrap, recipient) } ?: false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.w(throwable = e) { "${signal.type}/${signal.callId.take(8)} to=${recipient.take(8)} failed" }
                false
            }
            if (!ok) all = false
        }
        return all
    }
}
