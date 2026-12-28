package mobi.giza.compose.nostr

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.IndividualNonce
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import fr.acinq.bitcoin.crypto.frost.SecretNonce
import fr.acinq.bitcoin.crypto.frost.Session
import mobi.giza.compose.database.model.GroupSignedEvent
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.SharedKeyDerivation

/**
 * A 2-of-3 group whose quorum really signs, for a test that needs a [GroupSignedEvent]
 * that `verifies()`: the shape `FrostSigningManager.complete` files one in.
 *
 * The same harness `GroupRelayListTest` and `GroupNostrProfileTest` carry inline, here
 * for tests in other source sets.
 */
class GroupSignedEventFixture(secretHex: String = "1c0ffee0000000000000000000000000000000000000000000000000000000a1") {
    private val participants = 3
    private val threshold = 2
    private val path = SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH

    val material: KeyMaterial = Frost.trustedDealerKeygen(
        thresholdSecretKey = PrivateKey(ByteVector32(secretHex)),
        nParticipants = participants,
        threshold = threshold,
    )

    val chatRoomId: String = SharedKeyDerivation.marmotGroupId(material.thresholdPublicKey.value.toHex(), path)

    /** [template] signed by this group's quorum, filed against its room. */
    fun signed(template: EventTemplate<*>, createdAt: Long = template.createdAt): GroupSignedEvent {
        val pubKey = SharedKeyDerivation.derive(material.thresholdPublicKey.value.toHex(), path).hex
        val id = EventHasher.hashId(pubKey, createdAt, template.kind, template.tags, template.content)
        val event = Event(id, pubKey, createdAt, template.kind, template.tags, template.content, signature(id))
        return GroupSignedEvent.fromEvent(event, chatRoomId = chatRoomId, derivationPath = SharedKeyDerivation.formatPath(path))
    }

    private fun signature(eventId: String): String {
        val cache = SharedKeyDerivation.derive(material.thresholdPublicKey.value.toHex(), path).cache
        val message = ByteVector(eventId.hexToByteArray())
        val signerIds = listOf(0, 1)
        val nonces = signerIds.map { signerId ->
            SecretNonce.generate(
                sessionRandom = ByteVector32("b".repeat(63) + "${signerId + 1}"),
                secretShare = material.secretShares[signerId],
                publicShare = material.publicShares[signerId],
                tweakedThresholdPublicKey = cache.tweakedPublicKey,
                message = message,
                extraInput = null,
            )
        }
        val session = Session.create(
            aggregatedNonce = IndividualNonce.aggregate(nonces.map { it.second }).right!!,
            signerIds = signerIds.map { it.toUInt() },
            signerPublicShares = signerIds.map { material.publicShares[it] },
            nParticipants = participants,
            threshold = threshold,
            tweakCache = cache,
            message = message,
        )
        val partials = signerIds.mapIndexed { position, signerId ->
            session.sign(nonces[position].first, material.secretShares[signerId], signerId.toUInt()).right!!
        }
        return session.aggregateSigs(partials).right!!.toByteArray().toHex()
    }
}
