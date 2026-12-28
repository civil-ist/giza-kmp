package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip51Lists.relayLists.FavoriteRelayListEvent
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.database.GENESIS_AT

@Entity(
    foreignKeys = [
        ForeignKey(
            entity = NostrEvent::class,
            parentColumns = ["id"],
            childColumns = ["nostrEventId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [
        Index("nostrEventId"),
    ],
)
data class Profile(
    @PrimaryKey
    val publicKey: String,
    val userName: String? = null, // name in the nostr event...
    val displayName: String? = null,
    val picture: String? = null,
    val banner: String? = null,
    val website: String? = null,
    val about: String? = null,
    val bot: Boolean? = null,
    val pronouns: String? = null,
    val nip05: String? = null,
    val domain: String? = null,
    val lud06: String? = null,
    val lud16: String? = null,
    val twitter: String? = null,

    override val nostrEventId: String,

    override val createdAt: Instant = Clock.System.now(),
    override val updatedAt: Instant = Clock.System.now(),
    override val savedAt: Instant = Clock.System.now(),
    override val viewedAt: Instant? = null,
    override val deletedAt: Instant? = null,
    override val broadcastedAt: Instant? = null,
): mobi.giza.compose.database.model.traits.NostrEventEntity,
    mobi.giza.compose.database.model.traits.TimestampedEntity,
    mobi.giza.compose.database.model.traits.LocalStoreEntity,
    mobi.giza.compose.database.model.traits.UserViewableEntity,
    mobi.giza.compose.database.model.traits.BroadcastableEntity,
    mobi.giza.compose.database.model.traits.SoftDeletableEntity {
    /**
     * Read off a kind 0, as against the "LOADING..." placeholder minted when a pubkey
     * is first seen (`NostrDao.indexNostrEvent`), which is stamped [GENESIS_AT] so that
     * the two can be told apart. A missing row and a placeholder row mean the same
     * thing to a reader: nobody has read a kind 0 for that pubkey.
     */
    fun isResolved(): Boolean = createdAt > GENESIS_AT

    fun humanReadableNameOrPubkey(): String {
        if (!isResolved()) return publicKey.take(8)
        return if (!displayName.isNullOrBlank()) {
            displayName
        } else if (!userName.isNullOrBlank()) {
            userName
        } else if (!nip05.isNullOrBlank()) {
            nip05
        } else if (!lud16.isNullOrBlank()) {
            lud16
        } else if (!twitter.isNullOrBlank()) {
            twitter
        } else {
            publicKey.take(8)
        }
    }

    fun staticIdentifier(): String? {
        return  if (!nip05.isNullOrBlank()) {
            nip05
        } else if (!lud16.isNullOrBlank()) {
            lud16
        } else {
            null
        }
    }

    suspend fun profilePublicRelays(
        nostrRepository: mobi.giza.compose.repository.NostrRepository
    ): List<NormalizedRelayUrl>? {
        val relays = nostrRepository.getNostrEvent(
            publicKey,
            kind = FavoriteRelayListEvent.KIND
        )?.let { relayFeedNostrEvent ->
            val relayFeedEvent = FavoriteRelayListEvent(
                id = relayFeedNostrEvent.id,
                pubKey = relayFeedNostrEvent.pubKey,
                content = relayFeedNostrEvent.content,
                tags = relayFeedNostrEvent.tags,
                sig = relayFeedNostrEvent.sig,
                createdAt = relayFeedNostrEvent.createdAt.epochSeconds
            )

            relayFeedEvent.publicRelays()
        }

        if (relays?.isNotEmpty() == true) {
            return relays
        }

        return null
    }

}
