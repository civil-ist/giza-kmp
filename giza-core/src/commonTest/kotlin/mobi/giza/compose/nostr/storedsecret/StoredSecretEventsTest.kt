package mobi.giza.compose.nostr.storedsecret

import mobi.giza.compose.nostr.DisappearingMessages
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.ShareRefreshEvents
import mobi.giza.compose.nostr.frost.ShareRepairEvents
import mobi.giza.compose.nostr.groupdm.GroupEcdhEvents
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The wire of docs/group-stored-secrets.md (Phase 2), without a database. */
class StoredSecretEventsTest {
    private val deal = StoredSecretDeal(
        secret = "a".repeat(64),
        type = StoredSecretType.OPAQUE.wire,
        label = "Office wifi",
        thresholdPublicKey = "02" + "b".repeat(64),
        publicShares = listOf("02" + "c".repeat(64), "03" + "d".repeat(64)),
        threshold = 2,
        holders = listOf(StoredSecretDeal.Holder("e".repeat(64), "02" + "1".repeat(64)), StoredSecretDeal.Holder("f".repeat(64), "02" + "2".repeat(64))),
        dealerHostKey = "02" + "1".repeat(64),
        capsule = "02" + "9".repeat(64),
        ciphertext = "AgAAAA",
    )

    @Test
    fun `a deal round-trips, and its hash is of the exact plaintext`() {
        val plaintext = deal.encode()
        assertEquals(deal, StoredSecretDeal.decode(plaintext))
        assertEquals(StoredSecretDeal.hashOf(plaintext), StoredSecretDeal.hashOf(StoredSecretDeal.decode(plaintext)!!.encode()))
        assertEquals(StoredSecretType.OPAQUE, deal.secretType())
    }

    @Test
    fun `an nsec deal carries no capsule`() {
        val nsec = deal.copy(type = StoredSecretType.NSEC.wire, capsule = null, ciphertext = null)
        val plaintext = nsec.encode()
        assertTrue("\"r\"" !in plaintext && "ciphertext" !in plaintext)
        assertEquals(nsec, StoredSecretDeal.decode(plaintext))
    }

    @Test
    fun `an unknown version or type is not a deal`() {
        assertNull(StoredSecretDeal.decode(deal.copy(version = 2).encode()))
        assertNull(StoredSecretDeal.decode(deal.copy(type = "wallet").encode()))
        assertNull(StoredSecretDeal.decode("{}"))
    }

    @Test
    fun `a statement says only which secret and which deal`() {
        val record = StoredSecretStatement(secret = "a".repeat(64), deal = "b".repeat(64))
        assertEquals("""{"v":1,"secret":"${"a".repeat(64)}","deal":"${"b".repeat(64)}"}""", record.encode())
        assertEquals(record, StoredSecretStatement.decode(record.encode()))
        assertEquals("""{"v":1,"secret":"${"a".repeat(64)}"}""", StoredSecretStatement(secret = "a".repeat(64)).encode())
    }

    @Test
    fun `share tags are sorted and read back by host key`() {
        val tags = StoredSecretEvents.shareTags(mapOf("02" + "2".repeat(64) to "y", "02" + "1".repeat(64) to "x"))
        assertEquals(listOf("x", "y"), tags.map { it[2] })
        assertEquals(mapOf("02" + "1".repeat(64) to "x", "02" + "2".repeat(64) to "y"), StoredSecretEvents.parseShares(tags.toTypedArray()))
    }

    @Test
    fun `the kinds are their own, and the messages expire after a ceremony's floor`() {
        val others = FrostSigningEvents.ALL + ShareRefreshEvents.ALL + ShareRepairEvents.ALL + GroupEcdhEvents.ALL
        assertTrue(StoredSecretEvents.ALL.intersect(others).isEmpty())
        StoredSecretEvents.MESSAGES.forEach {
            assertEquals(DisappearingMessages.ExpiryClass.Protocol(DisappearingMessages.CEREMONY_FLOOR), DisappearingMessages.classOf(it))
        }
    }

    @Test
    fun `a secret's id depends on its room, its key and its nonce`() {
        val a = StoredSecretEvents.secretId("r".repeat(64), "02" + "b".repeat(64), ByteArray(32) { 1 })
        assertEquals(64, a.length)
        assertTrue(a != StoredSecretEvents.secretId("s".repeat(64), "02" + "b".repeat(64), ByteArray(32) { 1 }))
        assertTrue(a != StoredSecretEvents.secretId("r".repeat(64), "02" + "b".repeat(64), ByteArray(32) { 2 }))
    }
}
