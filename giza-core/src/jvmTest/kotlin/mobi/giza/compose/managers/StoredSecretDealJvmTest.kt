package mobi.giza.compose.managers

import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.types.KeyOrigin
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretType

/**
 * Phase 4 of docs/group-stored-secrets.md: dealing a secret to the group's key holders, and
 * every holder checking what it was sent.
 */
class StoredSecretDealJvmTest {
    private val network = StoredSecretNetwork(n = 3, t = 2, extraMembers = 1)

    @AfterTest
    fun close() {
        network.close()
    }

    private val nsecKey = KeyPair()
    private val nsec: String = nsecKey.privKey!!.toHex()
    private val npub: String = nsecKey.pubKey.toHexKey()

    private suspend fun dealNsec(by: StoredSecretNetwork.Device, label: String = "Treasury") =
        StoredSecretManager.deal(by.db, by.room, by.publicKey, by.privateKey, StoredSecretType.NSEC, label, nsec)

    private suspend fun shareOf(device: StoredSecretNetwork.Device, secretId: String): PrivateKey? =
        device.db.dkgSessionDao().getSessionById(secretId, device.publicKey)?.secretShare?.let { PrivateKey(ByteVector32(it)) }

    @Test
    fun `an nsec dealt to the holders is checked and kept by each, and signs as its npub`() = runBlocking<Unit> {
        val all = network.all()
        val (alice, bob, carol, dave) = all

        val dealt = dealNsec(alice)
        assertEquals(StoredSecretState.DEALING, dealt.state)
        network.pump()

        listOf(alice, bob, carol).forEach { device ->
            val secret = assertNotNull(device.secret(dealt.id), "device ${device.index} keeps the secret")
            assertEquals(StoredSecretState.AWAITING_RECORD, secret.state, "device ${device.index}: every holder acknowledged")
            assertEquals(npub, secret.npub)
            assertEquals("Treasury", secret.label)
            val key = assertNotNull(device.db.dkgSessionDao().getSessionById(dealt.id, device.publicKey))
            assertEquals(KeyOrigin.DEALT, key.origin)
            assertTrue(device.db.storedSecretDao().getHolders(dealt.id).all { it.ackedAt != null })
        }

        // A member who is not a holder sees that something was stored, and nothing of it.
        assertNull(dave.secret(dealt.id))
        assertNull(dave.db.dkgSessionDao().getSessionById(dealt.id, dave.publicKey))
        val line = dave.db.chatMessageDao().countLines(network.roomId, ChatMessage.TYPE_STORED_SECRET_DEALT, alice.publicKey, "stored a secret with the group's admins.")
        assertEquals(1, line)

        // The three shares are of the nsec: any two sign as its npub.
        val table = alice.db.dkgSessionDao().getSessionById(dealt.id, alice.publicKey)!!.publicShareList()!!
        val ids = network.idOf
        val shares = (0 until 3).map { id -> shareOf(all[ids.indexOf(id)], dealt.id)!! }
        val material = KeyMaterial(table.let { alice.db.dkgSessionDao().getSessionById(dealt.id, alice.publicKey)!!.thresholdPublicKey!! }.let {
            fr.acinq.bitcoin.PublicKey(fr.acinq.bitcoin.ByteVector(it.hexToBytes()))
        }, shares, table, 2)
        assertTrue(material.isValid())
        assertEquals(npub, material.thresholdPublicKey.xOnly().value.toHex())
        assertTrue(signs(material, listOf(0u, 2u)))

        // And the deal is not BIP 445's bare one: storing the same nsec elsewhere gives other shares.
        val bare = Frost.trustedDealerKeygen(PrivateKey(ByteVector32(nsecKey.privKey!!.toHex())), 3, 2)
        (0 until 3).forEach { assertNotEquals(bare.secretShares[it], shares[it], "share $it is blinded") }
    }

    @Test
    fun `another secret is sealed, and every holder keeps the same capsule`() = runBlocking<Unit> {
        val all = network.all()
        val dealt = StoredSecretManager.deal(all[1].db, all[1].room, all[1].publicKey, all[1].privateKey, StoredSecretType.OPAQUE, "Office wifi", "correct horse battery staple")
        network.pump()
        val rows = all.take(3).map { assertNotNull(it.secret(dealt.id)) }
        rows.forEach {
            assertEquals(StoredSecretState.AWAITING_RECORD, it.state)
            assertEquals(StoredSecretType.OPAQUE, it.type)
            assertNull(it.npub)
        }
        assertEquals(1, rows.map { it.capsule to it.ciphertext }.toSet().size)
        assertTrue(rows.none { "correct horse" in (it.ciphertext ?: "") })
    }

    @Test
    fun `a share that does not match is declined out loud, and nobody keeps anything`() = runBlocking<Unit> {
        val all = network.all()
        val (alice, bob, carol) = all
        val dealt = dealNsec(alice)
        // Carol's share is swapped for Bob's on the way: it opens, and it is not hers.
        network.pump(tamper = { event, to ->
            if (event.kind != StoredSecretEvents.DEAL || to !== carol) event
            else {
                val shares = StoredSecretEvents.parseShares(event.tags)
                val carolHost = network.hostKeys[carol.index]
                val bobHost = network.hostKeys[bob.index]
                // Re-seal Bob's share to Carol with the dealer's host key, as a dishonest dealer would.
                val hostSecret = ChillDkgRitualManager.deriveHostSecretKey(alice.privateKey)
                val bobsPlain = com.vitorpamplona.quartz.nip44Encryption.Nip44.decrypt(
                    shares.getValue(bobHost), ChillDkgRitualManager.deriveHostSecretKey(bob.privateKey).value.toByteArray(), network.hostKeys[alice.index].hexToBytes().copyOfRange(1, 33)
                )
                val forged = com.vitorpamplona.quartz.nip44Encryption.Nip44.encrypt(bobsPlain, hostSecret.value.toByteArray(), carolHost.hexToBytes().copyOfRange(1, 33)).encodePayload()
                event.copy(tags = event.tags.map { if (it.size >= 3 && it[0] == StoredSecretEvents.SHARE_TAG && it[1] == carolHost) arrayOf(it[0], it[1], forged) else it }.toTypedArray())
            }
        })

        listOf(alice, bob, carol).forEach { device ->
            val secret = assertNotNull(device.secret(dealt.id), "device ${device.index}")
            assertEquals(StoredSecretState.FAILED, secret.state, "device ${device.index}")
            assertEquals("The share sent to this device didn't match", secret.failureReason)
            assertNull(device.db.dkgSessionDao().getSessionById(dealt.id, device.publicKey)?.secretShare, "device ${device.index} wiped its share")
        }
    }

    @Test
    fun `the dealer refuses what cannot be stored`() = runBlocking<Unit> {
        val alice = network.all().first()
        val own = alice.privateKey.toHex()
        assertFailsWith<StoredSecretManager.DealRefused> {
            StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.NSEC, "Me", own)
        }
        assertFailsWith<StoredSecretManager.DealRefused> {
            StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.NSEC, "Junk", "nsec1notakey")
        }
        assertFailsWith<StoredSecretManager.DealRefused> {
            StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.OPAQUE, " ", "x")
        }
        assertFailsWith<StoredSecretManager.DealRefused> {
            StoredSecretManager.deal(alice.db, alice.room, alice.publicKey, alice.privateKey, StoredSecretType.OPAQUE, "Big", "x".repeat(8 * 1024 + 1))
        }
        dealNsec(alice)
        assertFailsWith<StoredSecretManager.DealRefused> { dealNsec(alice, "Again") }
    }

    @Test
    fun `a member who holds no share of the group's key cannot store a secret`() = runBlocking<Unit> {
        val dave = network.all().last()
        assertFailsWith<IllegalStateException> { dealNsec(dave) }
    }

    private fun String.hexToBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun signs(km: KeyMaterial, signers: List<UInt>): Boolean {
        val msg = ByteVector32(Crypto.sha256("stored".encodeToByteArray()))
        val cache = km.tweakCache()
        val nonces = signers.map { id ->
            Frost.generateNonce(ByteVector32(Crypto.sha256("n$id".encodeToByteArray())), km.secretShares[id.toInt()], km.publicShares[id.toInt()], cache.tweakedPublicKey, msg, null)
        }
        val publicNonces = nonces.map { it.second }
        val partials = signers.mapIndexed { i, id -> Frost.sign(km.secretShares[id.toInt()], nonces[i].first, id, msg, signers, km, publicNonces).right!! }
        val sig = Frost.aggregatePartialSignatures(partials, msg, signers, km, publicNonces).right ?: return false
        return Crypto.verifySignatureSchnorr(msg, sig, km.thresholdPublicKey.xOnly())
    }
}
