package mobi.giza.compose.database.model

import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Ignore
import androidx.room3.Index
import androidx.room3.PrimaryKey
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip59Giftwrap.seals.SealEvent
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * A gift wrap that was already unsealed and decrypted outside a Room `@Transaction`
 * (e.g., via a NIP-46 remote signer so SQLite write locks are never held across network waits).
 */
data class PreOpenedGiftWrap(
    val giftWrapMessageId: HexKey,
    val seal: GiftWrapSeal,
    val payload: GiftWrapPayload,
)

@Entity(
    foreignKeys = [
        ForeignKey(
            entity = NostrEvent::class,
            parentColumns = ["id"],
            childColumns = ["nostrEventId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("giftWrapPayloadId"), Index("expiresAt")],
)
data class GiftWrapMessage(
    @PrimaryKey
    val id: HexKey,

    /**
     * Random PublicKey (should it be derived from randomPrivateKey?)
     */
    val publicKey: String,

    val kind: Kind = 1059,

    /**
     * Receiver Public Key Derived from tags
     *
     * [
     *     ["p", receiverPublicKey, "<relay-url>"] // receiver
     *   ]
     *
     */
    val receiverPublicKey: String,

    val receiverRelayHit: String?,

    /**
     *
     * encrypt(GiftWrapSeal, randomPrivateKey, receiverPublicKey)
     */
    val content: String,
    /**
     * Signed using the randomPrivateKey used to encrypt the GiftWrapSeal
     */
    val signature: String,

    /**
     * What gets broadcasts?
     */
    override val nostrEventId: String,

    /**
     * randomTimeUpTo2DaysInThePast
     */
    override val createdAt: Instant = Clock.System.now(),
    override val updatedAt: Instant = createdAt,
    override val savedAt: Instant = Clock.System.now(),
    override val viewedAt: Instant? = null,
    override val deletedAt: Instant? = null, // Who this message should be seen by (used to derive conversationId)

    /**
     * The payload this wrap carried, when this device knows it: every wrap it sealed, and every
     * wrap it opened. Not a foreign key, on purpose -- the cascade already runs the other way,
     * wrap to seal to payload -- but it is how the sweeper finds all of a payload's wraps, the
     * sender's one-per-recipient copies included, and deletes them with it rather than before it.
     * docs/disappearing-messages.md, Phase 4.
     */
    val giftWrapPayloadId: HexKey? = null,

    /**
     * When this device drops the wrap: its payload's expiry when that is known, else the wrap's
     * own NIP-40 `expiration` -- a wrap addressed to somebody else is kept, unopened, and goes
     * when the relay would have dropped it. Null for never. docs/disappearing-messages.md, D6.
     */
    val expiresAt: Instant? = null,
): mobi.giza.compose.database.model.traits.NostrEventEntity,
    mobi.giza.compose.database.model.traits.TimestampedEntity,
    mobi.giza.compose.database.model.traits.LocalStoreEntity,
    mobi.giza.compose.database.model.traits.UserViewableEntity,
    mobi.giza.compose.database.model.traits.SoftDeletableEntity {

    @Ignore
    private val logger = Logger.withTag("GiftWrapMessage")

    /**
     * Whether this gift wrap is addressed to [keyPair], i.e. whether we hold the
     * private key that can unwrap it.
     *
     * NIP-59 encrypts the wrap to its recipient using an ephemeral key that
     * [GiftWrapEvent.create] throws away, so a wrap addressed to anyone else can
     * never be decrypted by us, not even one we sent ourselves.
     */
    fun isAddressedTo(
        keyPair: KeyPair
    ): Boolean = receiverPublicKey.equals(keyPair.pubKey.toHexKey(), ignoreCase = true)

    suspend fun decryptGiftWrapSeal(
        keyPair: KeyPair
    ): GiftWrapSeal? {
        val priv = keyPair.privKey ?: return null
        return decryptGiftWrapSeal(NostrSignerInternal(keyPair = KeyPair(privKey = priv)))
    }

    /** Suspending [NostrSigner] variant supporting both local keys and NIP-46 remote signers. */
    suspend fun decryptGiftWrapSeal(
        signer: NostrSigner
    ): GiftWrapSeal? {
        if (kind == GiftWrapEvent.KIND) {
            val giftWrapEvent = GiftWrapEvent(
                id = id,
                pubKey = publicKey,
                tags = arrayOf(
                    PTag(
                        pubKey = receiverPublicKey,
                        relayHint = receiverRelayHit?.let { NormalizedRelayUrl(it) }
                    ).toTagArray()
                ),
                createdAt = createdAt.epochSeconds,
                content = content,
                sig = signature
            )
            logger.d("giftWrapEvent: id=${giftWrapEvent.id.take(8)}… kind=${giftWrapEvent.kind}")

            giftWrapEvent.recipientPubKey()?.let { recipientPublicKey ->
                logger.d("Recipient PublicKey: $recipientPublicKey")

                if (!recipientPublicKey.equals(signer.pubKey, ignoreCase = true)) {
                    logger.d("GiftWrap $id is addressed to $recipientPublicKey, not to us")
                } else {
                    giftWrapEvent.unwrapOrNull(
                        signer
                    )?.let { giftWrapSeal ->

                        logger.d("giftWrapSeal: id=${giftWrapSeal.id.take(8)}… kind=${giftWrapSeal.kind}")
                        // The wrap's signature is a throwaway key's, so it vouches for nothing
                        // inside. The seal's id is the key its message is filed under: unchecked,
                        // a correspondent could claim an earlier message's id and rewrite it in
                        // place (GiftWrapForgeryTest). DeviceGroupDelivery checks the same before
                        // caching a seal for the remote-signer path.
                        if (giftWrapSeal.kind != SealEvent.KIND || !giftWrapSeal.verify()) {
                            logger.w("GiftWrap $id carries a seal that is not a signed kind:${SealEvent.KIND}; not opened")
                            return null
                        }
                        return GiftWrapSeal(
                            id = giftWrapSeal.id,
                            publicKey = giftWrapSeal.pubKey,
                            content = giftWrapSeal.content,
                            tags = giftWrapSeal.tags,
                            createdAt = Instant.fromEpochSeconds(giftWrapSeal.createdAt),
                            signature = giftWrapSeal.sig,
                            giftWrapMessageId = id,
                        )
                    }
                }
            }
        }

        return null
    }
}