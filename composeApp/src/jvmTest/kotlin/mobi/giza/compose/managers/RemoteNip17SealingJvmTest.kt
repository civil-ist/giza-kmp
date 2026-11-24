package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.repository.DatabaseChatRepository

/** Multi-recipient crash and retry behavior of asynchronous NIP-17 sealing. */
class RemoteNip17SealingJvmTest {
    private val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val repository = DatabaseChatRepository(db, CoroutineScope(Dispatchers.Unconfined))
    private val user = KeyPair()
    private val alice = KeyPair()
    private val bob = KeyPair()

    @AfterTest
    fun closeDb() = db.close()

    private class RemoteSigner(private val delegate: NostrSignerInternal) : NostrSigner(delegate.pubKey) {
        var encryptions = 0
        var failAt: Int? = null

        override fun isWriteable(): Boolean = true
        override suspend fun <T : Event> sign(createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String): T =
            delegate.sign(createdAt, kind, tags, content)
        override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip04Encrypt(plaintext, toPublicKey)
        override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip04Decrypt(ciphertext, fromPublicKey)
        override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String {
            encryptions++
            if (encryptions == failAt) throw SignerExceptions.TimedOutException("Amber is offline")
            return delegate.nip44Encrypt(plaintext, toPublicKey)
        }
        override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip44Decrypt(ciphertext, fromPublicKey)
        override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent = delegate.decryptZapEvent(event)
        override suspend fun deriveKey(nonce: HexKey): HexKey = delegate.deriveKey(nonce)
        override suspend fun signPsbt(psbtHex: String): String = delegate.signPsbt(psbtHex)
        override fun hasForegroundSupport(): Boolean = true
    }

    @Test
    fun `failure after one recipient persists no prefix and retry seals everyone`() = runBlocking {
        val userHex = user.pubKey.toHexKey()
        val aliceHex = alice.pubKey.toHexKey()
        val bobHex = bob.pubKey.toHexKey()
        MarmotStandIn.seedProfile(db, userHex)
        MarmotStandIn.seedProfile(db, aliceHex)
        MarmotStandIn.seedProfile(db, bobHex)
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(userHex, listOf(aliceHex, bobHex)))
        val payload = GiftWrapPayload(
            id = "a".repeat(64),
            publicKey = userHex,
            kind = 14,
            tags = emptyArray(),
            content = "everybody gets this",
            chatRoomId = room.chatRoom.id,
            createdAt = Clock.System.now(),
        )
        db.giftWrapPayloadDao().upsert(payload)
        val signer = RemoteSigner(NostrSignerInternal(user)).apply { failAt = 2 }

        assertFailsWith<SignerExceptions.TimedOutException> {
            repository.sealGiftWrapPayload(payload, signer)
        }

        assertNull(db.giftWrapPayloadDao().getById(payload.id)?.giftWrapSealId)
        assertEquals(emptyList(), db.giftWrapMessageDao().getAllGiftWrapMessages())
        assertEquals(emptyList(), db.giftWrapSealDao().getAllGiftWrapSeals())

        signer.failAt = null
        repository.sealGiftWrapPayload(payload, signer)

        assertNotNull(db.giftWrapPayloadDao().getById(payload.id)?.giftWrapSealId)
        assertEquals(3, db.giftWrapMessageDao().getAllGiftWrapMessages().size)
        assertEquals(setOf(userHex, aliceHex, bobHex), db.giftWrapMessageDao().getAllGiftWrapMessages().map { it.receiverPublicKey }.toSet())
    }
}
