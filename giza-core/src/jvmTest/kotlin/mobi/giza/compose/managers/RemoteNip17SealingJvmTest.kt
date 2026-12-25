package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

    @Test
    fun `re-calling sealGiftWrapPayload on an already-sealed payload performs zero signer calls and inserts no duplicate wraps`() = runBlocking {
        val userHex = user.pubKey.toHexKey()
        val aliceHex = alice.pubKey.toHexKey()
        val bobHex = bob.pubKey.toHexKey()
        MarmotStandIn.seedProfile(db, userHex)
        MarmotStandIn.seedProfile(db, aliceHex)
        MarmotStandIn.seedProfile(db, bobHex)
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(userHex, listOf(aliceHex, bobHex)))
        val payload = GiftWrapPayload(
            id = "b".repeat(64),
            publicKey = userHex,
            kind = 14,
            tags = emptyArray(),
            content = "seal once",
            chatRoomId = room.chatRoom.id,
            createdAt = Clock.System.now(),
        )
        db.giftWrapPayloadDao().upsert(payload)
        val signer = RemoteSigner(NostrSignerInternal(user))

        repository.sealGiftWrapPayload(payload, signer)
        assertNotNull(db.giftWrapPayloadDao().getById(payload.id)?.giftWrapSealId)
        assertEquals(3, signer.encryptions)
        assertEquals(3, db.giftWrapMessageDao().getAllGiftWrapMessages().size)
        assertEquals(3, db.giftWrapSealDao().getAllGiftWrapSeals().size)

        // Second call with the stale pre-seal snapshot (`giftWrapSealId == null`) must be a no-op.
        repository.sealGiftWrapPayload(payload, signer)
        assertEquals(3, signer.encryptions, "must not call remote signer for an already-sealed payload")
        assertEquals(3, db.giftWrapMessageDao().getAllGiftWrapMessages().size)
        assertEquals(3, db.giftWrapSealDao().getAllGiftWrapSeals().size)
    }

    @Test
    fun `multi-recipient sealing runs recipients concurrently up to bound`() = runBlocking {
        val carol = KeyPair()
        val userHex = user.pubKey.toHexKey()
        val aliceHex = alice.pubKey.toHexKey()
        val bobHex = bob.pubKey.toHexKey()
        val carolHex = carol.pubKey.toHexKey()
        MarmotStandIn.seedProfile(db, userHex)
        MarmotStandIn.seedProfile(db, aliceHex)
        MarmotStandIn.seedProfile(db, bobHex)
        MarmotStandIn.seedProfile(db, carolHex)
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(userHex, listOf(aliceHex, bobHex, carolHex)))
        val payload = GiftWrapPayload(
            id = "c".repeat(64),
            publicKey = userHex,
            kind = 14,
            tags = emptyArray(),
            content = "parallel seal",
            chatRoomId = room.chatRoom.id,
            createdAt = Clock.System.now(),
        )
        db.giftWrapPayloadDao().upsert(payload)

        val delegate = NostrSignerInternal(user)
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val concurrentSigner = object : NostrSigner(delegate.pubKey) {
            override fun isWriteable(): Boolean = true
            override suspend fun <T : Event> sign(createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String): T =
                delegate.sign(createdAt, kind, tags, content)
            override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip04Encrypt(plaintext, toPublicKey)
            override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip04Decrypt(ciphertext, fromPublicKey)
            override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String {
                val now = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { prev -> maxOf(prev, now) }
                try {
                    delay(50)
                    return delegate.nip44Encrypt(plaintext, toPublicKey)
                } finally {
                    inFlight.decrementAndGet()
                }
            }
            override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip44Decrypt(ciphertext, fromPublicKey)
            override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent = delegate.decryptZapEvent(event)
            override suspend fun deriveKey(nonce: HexKey): HexKey = delegate.deriveKey(nonce)
            override suspend fun signPsbt(psbtHex: String): String = delegate.signPsbt(psbtHex)
            override fun hasForegroundSupport(): Boolean = true
        }

        assertTrue(repository.sealGiftWrapPayload(payload, concurrentSigner))

        assertTrue(maxInFlight.get() in 2..3, "expected bounded parallel sealing (2..3), observed ${maxInFlight.get()}")
        assertEquals(4, db.giftWrapMessageDao().getAllGiftWrapMessages().size)
        assertEquals(
            setOf(userHex, aliceHex, bobHex, carolHex),
            db.giftWrapMessageDao().getAllGiftWrapMessages().map { it.receiverPublicKey }.toSet(),
        )
    }

    @Test
    fun `welcome payload without matching key package returns false so caller treats it as deferred`() = runBlocking {
        val userHex = user.pubKey.toHexKey()
        val aliceHex = alice.pubKey.toHexKey()
        MarmotStandIn.seedProfile(db, userHex)
        MarmotStandIn.seedProfile(db, aliceHex)
        val room = assertNotNull(db.nostrNip17Dao().createNip17ChatRoom(userHex, listOf(aliceHex)))
        val payload = GiftWrapPayload(
            id = "d".repeat(64),
            publicKey = userHex,
            kind = WelcomeEvent.KIND,
            tags = arrayOf(arrayOf("e", "f".repeat(64))),
            content = "encrypted-welcome",
            chatRoomId = room.chatRoom.id,
            createdAt = Clock.System.now(),
        )
        db.giftWrapPayloadDao().upsert(payload)
        val signer = RemoteSigner(NostrSignerInternal(user))

        val outcome = repository.sealGiftWrapPayload(payload, signer)

        assertFalse(outcome, "deferred Welcome without KeyPackage must return false")
        assertEquals(0, signer.encryptions)
        assertNull(db.giftWrapPayloadDao().getById(payload.id)?.giftWrapSealId)
        assertEquals(emptyList(), db.giftWrapMessageDao().getAllGiftWrapMessages())
    }
}
