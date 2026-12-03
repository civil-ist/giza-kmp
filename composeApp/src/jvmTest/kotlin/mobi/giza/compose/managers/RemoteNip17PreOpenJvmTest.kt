package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip01Core.signers.SignerExceptions
import com.vitorpamplona.quartz.nip17Dm.messages.ChatMessageEvent
import com.vitorpamplona.quartz.nip57Zaps.PrivateZapEvent
import com.vitorpamplona.quartz.nip57Zaps.ZapRequestEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.nostr.MarmotDirectMessage

/** Retry and de-duplication of personal NIP-17 pre-opening before Room is entered. */
class RemoteNip17PreOpenJvmTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()
    private lateinit var db: GizaDatabase

    @AfterTest
    fun close() {
        if (::db.isInitialized) db.close()
    }

    private class RemoteSigner(private val delegate: NostrSignerInternal) : NostrSigner(delegate.pubKey) {
        var failNext = false
        var decryptions = 0

        override fun isWriteable(): Boolean = true
        override suspend fun <T : Event> sign(createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String): T =
            delegate.sign(createdAt, kind, tags, content)
        override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip04Encrypt(plaintext, toPublicKey)
        override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip04Decrypt(ciphertext, fromPublicKey)
        override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip44Encrypt(plaintext, toPublicKey)
        override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String {
            decryptions++
            delay(25)
            if (failNext) {
                failNext = false
                throw SignerExceptions.TimedOutException("Amber is offline")
            }
            return delegate.nip44Decrypt(ciphertext, fromPublicKey)
        }
        override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent = delegate.decryptZapEvent(event)
        override suspend fun deriveKey(nonce: HexKey): HexKey = delegate.deriveKey(nonce)
        override suspend fun signPsbt(psbtHex: String): String = delegate.signPsbt(psbtHex)
        override fun hasForegroundSupport(): Boolean = true
    }

    private fun prefs(name: String) = PreferenceDataStoreFactory.createWithPath {
        temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
    }

    private fun repository(signer: NostrSigner): DatabaseNostrRepository {
        db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val config = RemoteSignerConfig(
            userPublicKey = userHex,
            remoteSignerPublicKey = userHex,
            relays = listOf("wss://relay.example"),
            clientPrivateKey = PrivateKey(user.privKey!!),
            hostKeySeed = ByteArray(32) { 4 },
        )
        val identity = Identity.remoteSigner(
            id = PrivateKey(user.privKey!!).publicKey().xOnly().toWalletId(),
            config = config,
            signer = signer,
            userPrefs = UserPrefs(prefs("user")),
            internalPrefs = InternalPrefs(prefs("internal")),
        )
        return DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default), MutableStateFlow(identity))
    }

    private fun incomingWrap(): NostrEvent {
        val sender = NostrSignerSync(KeyPair())
        val wrap = MarmotDirectMessage.wrap(
            signer = sender,
            recipientPublicKey = userHex,
            kind = ChatMessageEvent.KIND,
            createdAt = TimeUtils.now(),
            tags = emptyArray(),
            content = "retry me once",
        )
        return NostrEvent.fromEvent(wrap)!!
    }

    @Test
    fun `redelivery retries an unsealed wrap after a remote timeout`() = runBlocking {
        val signer = RemoteSigner(NostrSignerInternal(user)).apply { failNext = true }
        val repository = repository(signer)
        val event = incomingWrap()
        val publicUser = KeyPair(pubKey = user.pubKey)

        repository.saveNostrEvent(event, "wss://relay.example", listOf("wss://relay.example"), 0, publicUser)
        assertEquals(0, db.giftWrapSealDao().countForMessage(event.id))

        repository.saveNostrEvent(event, "wss://relay.example", listOf("wss://relay.example"), 0, publicUser)

        assertEquals(1, db.giftWrapSealDao().countForMessage(event.id))
        assertEquals(3, signer.decryptions, "one failed attempt, then the two successful decryptions")
    }

    @Test
    fun `concurrent live and backfill copies pre-open only once`() = runBlocking {
        val signer = RemoteSigner(NostrSignerInternal(user))
        val repository = repository(signer)
        val event = incomingWrap()
        val publicUser = KeyPair(pubKey = user.pubKey)

        listOf(
            async(Dispatchers.Default) { repository.saveNostrEvent(event, "wss://relay.example", listOf("wss://relay.example"), 0, publicUser) },
            async(Dispatchers.Default) { repository.saveNostrEvent(event, "wss://relay.example", listOf("wss://relay.example"), 0, publicUser) },
        ).awaitAll()

        assertEquals(1, db.giftWrapSealDao().countForMessage(event.id))
        assertEquals(2, signer.decryptions)
        assertTrue(db.chatMessageDao().getUnresolvedDirectMessages(ChatMessage.UNRESOLVED_MARMOT_TYPES).isEmpty())
    }
}
