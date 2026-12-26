package mobi.giza.compose.nostr.media

import com.vitorpamplona.marmot.appComponents.EncryptedMediaV2
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * A Marmot message whose files were encrypted under an epoch the group has since left.
 * docs/p2p-media-webtorrent.md, Phase 5's race, fixed at the source.
 *
 * Encrypted-media-v2 keys a file from the epoch of the message that carries it, so a message can
 * go out only in the epoch its files were encrypted under. `MarmotOutboundDao` asks the library
 * to encrypt the message in that epoch and no other, under the lock commits are applied under,
 * and when the group has moved it does not send: it says so here, and [MediaRuntime] encrypts the
 * files again under the new epoch and queues the message again in place of this one.
 */
object AttachmentEpochs {
    private val moved = MutableSharedFlow<HexKey>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Inner event ids whose files need encrypting again. Said on every attempt, so nothing is lost to a restart. */
    val epochMoved: SharedFlow<HexKey> get() = moved

    fun report(innerEventId: HexKey) {
        moved.tryEmit(innerEventId)
    }

    /** Whether [tags] carry an encrypted-media-v2 reference, which keys a file from the message's epoch. */
    fun carriesEncryptedMedia(tags: Array<Array<String>>): Boolean =
        tags.any { it.isNotEmpty() && it[0] == "imeta" && EncryptedMediaV2.parseImetaTagOrNull(it) != null }
}

/** The group moved past the epoch a message's files were encrypted under; they are being encrypted again. */
class AttachmentEpochMovedException(val innerEventId: HexKey, expected: Long, current: Long) :
    IllegalStateException("Message ${innerEventId.take(8)}… carries files encrypted under epoch $expected, and the group is at $current; encrypting them again")

/** A queued message that was replaced by one with its files encrypted again, and is not sent. */
class AttachmentMessageReplacedException(val innerEventId: HexKey) :
    IllegalStateException("Message ${innerEventId.take(8)}… was replaced by one with its files encrypted again")
