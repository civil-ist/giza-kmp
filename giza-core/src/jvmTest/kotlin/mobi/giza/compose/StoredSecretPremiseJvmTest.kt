package mobi.giza.compose

import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.dkg.chill.ChillDKG
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.FrostRefresh
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import mobi.giza.compose.cryptography.threshold.Dleq
import mobi.giza.compose.cryptography.threshold.EcdhPartial
import mobi.giza.compose.cryptography.threshold.NpubTweak
import mobi.giza.compose.cryptography.threshold.ThresholdEcdh
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.SharedKeyDerivation
import mobi.giza.compose.nostr.RetiredKinds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Phase 0 of docs/group-stored-secrets.md: the facts the plan rests on, checked against the
 * real libraries before anything is built over them.
 *
 * Like `ThresholdEcdhPremiseJvmTest`, this file may hold a dealt secret whole: every key in it
 * is a throwaway, and holding it is the only way to show the threshold side lands on it.
 */
class StoredSecretPremiseJvmTest {
    private fun nsec(seed: Int): PrivateKey =
        PrivateKey(Crypto.sha256("stored-secret-premise/$seed".encodeToByteArray()))

    private fun rand(tag: String): ByteVector32 = ByteVector32(Crypto.sha256(tag.encodeToByteArray()))

    private fun subsets(ids: List<Int>, t: Int): List<List<Int>> =
        if (t == 0) listOf(emptyList()) else if (ids.size < t) emptyList()
        else subsets(ids.drop(1), t - 1).map { listOf(ids.first()) + it } + subsets(ids.drop(1), t)

    private fun signs(km: KeyMaterial, signers: List<UInt>, seed: String): ByteArray? {
        val msg = rand("msg/$seed")
        val cache = km.tweakCache()
        val nonces = signers.map { id ->
            Frost.generateNonce(rand("nonce/$seed/$id"), km.secretShares[id.toInt()], km.publicShares[id.toInt()], cache.tweakedPublicKey, msg, null)
        }
        val publicNonces = nonces.map { it.second }
        val partials = signers.mapIndexed { i, id ->
            Frost.sign(km.secretShares[id.toInt()], nonces[i].first, id, msg, signers, km, publicNonces).right ?: return null
        }
        val sig = Frost.aggregatePartialSignatures(partials, msg, signers, km, publicNonces).right ?: return null
        return sig.toByteArray().takeIf { Crypto.verifySignatureSchnorr(msg, sig, cache.tweakedPublicKey) }
    }

    @Test
    fun `check 1 - BIP 445's dealer is deterministic, so one nsec dealt twice is one polynomial`() {
        val d = nsec(1)
        val a = Frost.trustedDealerKeygen(d, 5, 3)
        val b = Frost.trustedDealerKeygen(d, 5, 3)
        assertEquals(a.secretShares, b.secretShares, "the same secret, n and t give the same shares")

        // Two groups of five each holding the nsec: ids 0 and 1 of one, and 4 of the other,
        // are three different points on the one polynomial, and sign as the nsec.
        val crossGroup = KeyMaterial(a.thresholdPublicKey, listOf(a.secretShares[0], a.secretShares[1], a.secretShares[2], a.secretShares[3], b.secretShares[4]), a.publicShares, 3)
        assertTrue(signs(crossGroup, listOf(0u, 1u, 4u), "cross") != null, "shares from two groups combine")

        // A different n does change the polynomial's evaluation table but not its coefficients:
        // shares at the same id agree, which is the same leak across groups of other sizes.
        val c = Frost.trustedDealerKeygen(d, 7, 3)
        assertEquals(a.secretShares.take(5), c.secretShares.take(5))
    }

    @Test
    fun `check 2 - a dealt nsec signs as its npub with the empty path, in both parities`() {
        val parities = mutableSetOf<Boolean>()
        (1..40).forEach { seed ->
            val d = nsec(seed)
            val npub = d.publicKey().xOnly()
            val km = Frost.trustedDealerKeygen(d, 3, 2)
            parities += km.thresholdPublicKey.isEven()

            assertEquals(d.publicKey(), km.thresholdPublicKey, "seed $seed: X is the nsec's own point, parity kept")
            val author = SharedKeyDerivation.derive(km.thresholdPublicKey.value.toByteArray().toHex(), emptyList())
            assertEquals(npub, author.publicKey, "seed $seed: the empty path is the npub")

            val sig = signs(km, listOf(0u, 2u), "parity/$seed")
            assertTrue(sig != null, "seed $seed")
            val msg = rand("msg/parity/$seed")
            assertTrue(Crypto.verifySignatureSchnorr(msg, fr.acinq.bitcoin.ByteVector64(sig), npub), "seed $seed verifies under the npub")
        }
        assertEquals(setOf(true, false), parities, "the seeds met both parities")
    }

    @Test
    fun `check 4 - a dealt key refreshes, and old and new shares do not mix`() {
        val d = nsec(4)
        val km = Frost.trustedDealerKeygen(d, 4, 3)
        val hostSecrets = List(4) { PrivateKey(rand("host/$it")) }
        val hosts = hostSecrets.map { ChillDKG.hostPublicKey(it) }
        val ids = (0u until 4u).toList()

        val params = FrostRefresh.params(km.thresholdPublicKey, hosts, km.publicShares, 3, 0u, ids, rand("refresh")).right!!
        val round1 = ids.associateWith { FrostRefresh.participantStep1(hostSecrets[it.toInt()], params, it, rand("r1/$it")).right!! }
        val coordinated = FrostRefresh.coordinatorStep1(round1, params)
        assertTrue(coordinated.fault.isOk)
        val round2 = ids.associateWith {
            FrostRefresh.participantStep2(hostSecrets[it.toInt()], km.secretShares[it.toInt()], params, it, coordinated.message!!, rand("r2/$it"))
        }
        val table = round2.values.first().newPublicShares!!
        val fresh = KeyMaterial(km.thresholdPublicKey, ids.map { round2.getValue(it).newSecretShare!! }, table, 3)
        assertTrue(fresh.isValid())
        assertTrue(signs(fresh, listOf(0u, 1u, 3u), "fresh") != null, "generation 1 signs as the nsec")

        ids.forEach { assertNotEquals(km.secretShares[it.toInt()], fresh.secretShares[it.toInt()]) }
        val mixed = KeyMaterial(km.thresholdPublicKey, listOf(km.secretShares[0], fresh.secretShares[1], fresh.secretShares[2], fresh.secretShares[3]), table, 3)
        // The library refuses outright: a share that does not match its public entry is a caller's error.
        assertTrue(runCatching { signs(mixed, listOf(0u, 1u, 2u), "mixed") }.getOrNull() == null, "a generation-0 share does not sign with generation 1")
    }

    @Test
    fun `check 5 - a dealt key opens a capsule through proved partials, every subset alike`() {
        val k = PrivateKey(rand("capsule/k"))
        val km = Frost.trustedDealerKeygen(k, 5, 3)
        val bigK = km.thresholdPublicKey
        val r = PrivateKey(rand("capsule/r"))
        val bigR = r.publicKey()
        val expected = bigK * r // Z = r·K = k·R

        val untweaked = NpubTweak.of(bigK, emptyList())
        assertFalse(untweaked.negate)

        subsets((0 until 5).toList(), 3).forEach { ids ->
            val partials = ids.associateWith { id ->
                val dI = EcdhPartial.compute(km.secretShares[id], bigR)
                val ctx = Dleq.context("secret", 0, id)
                val proof = Dleq.prove(km.secretShares[id], km.publicShares[id], bigR, dI, ctx, rand("aux/$id").toByteArray())
                assertTrue(Dleq.verify(km.publicShares[id], bigR, dI, ctx, proof))
                dI
            }
            val z = ThresholdEcdh.combine(partials, untweaked, bigR)
            // Only the x-coordinate is used, and the sign of Z never matters for it.
            assertEquals(expected.value.toByteArray().copyOfRange(1, 33).toHex(), z.value.toByteArray().copyOfRange(1, 33).toHex(), "subset $ids")
        }

        // A forged partial fails its proof against the holder's public share.
        val forged = EcdhPartial.compute(PrivateKey(rand("forger")), bigR)
        val ctx = Dleq.context("secret", 0, 1)
        val proof = Dleq.prove(km.secretShares[1], km.publicShares[1], bigR, EcdhPartial.compute(km.secretShares[1], bigR), ctx, rand("aux").toByteArray())
        assertFalse(Dleq.verify(km.publicShares[1], bigR, forged, ctx, proof))

        // And the conversation key opens what was sealed under r·K.
        val nip44 = Nip44v2()
        val key = ThresholdEcdh.conversationKey(expected)
        val sealed = nip44.encrypt("the office wifi password", key).encodePayload()
        val reopened = ThresholdEcdh.conversationKey(ThresholdEcdh.combine(
            listOf(0, 2, 4).associateWith { EcdhPartial.compute(km.secretShares[it], bigR) }, untweaked, bigR,
        ))
        assertEquals("the office wifi password", nip44.decrypt(sealed, reopened))
    }

    @Test
    fun `check 6 - kinds 30420 to 30428 are free here`() {
        val retired = RetiredKinds.WALLET + RetiredKinds.GROUP_LIGHTNING
        (30420..30428).forEach { assertFalse(it in retired, "kind $it is retired") }
    }

    @Test
    fun `check 7 - a deal for 20 holders with an 8 KiB secret fits a relay's event`() {
        val nip44 = Nip44v2()
        val key = ByteArray(32) { 3 }
        val ciphertext = nip44.encrypt("x".repeat(8 * 1024), key).encodePayload()
        val shares = List(20) { "02" + "a".repeat(64) }.joinToString(",")
        val body = """{"v":1,"type":"opaque","label":"${"l".repeat(80)}","x":"02${"b".repeat(64)}","shares":"$shares","n":20,"t":11,"r":"02${"c".repeat(64)}","ciphertext":"$ciphertext"}"""
        val content = nip44.encrypt(body, key).encodePayload()
        val slot = nip44.encrypt("f".repeat(64), key).encodePayload()
        val shareSeal = nip44.encrypt("e".repeat(64) + ":" + "9".repeat(64), key).encodePayload()
        val tags = List(20) { """["slot","02${"d".repeat(64)}","$slot"]""" } + List(20) { """["share","02${"d".repeat(64)}","$shareSeal"]""" }
        val rumor = """{"kind":30420,"content":"$content","tags":[${tags.joinToString(",")}],"pubkey":"${"b".repeat(64)}","created_at":1700000000,"id":"${"c".repeat(64)}"}"""
        // The rumor rides inside an MLS application message, base64 in a kind 445's content:
        // a third more, plus framing.
        val onTheWire = rumor.length * 4 / 3 + 1024
        println("deal rumor: ${rumor.length} bytes, as a 445 about $onTheWire")
        assertTrue(onTheWire < 65_536, "fits a relay's 64 KB event")
    }
}
