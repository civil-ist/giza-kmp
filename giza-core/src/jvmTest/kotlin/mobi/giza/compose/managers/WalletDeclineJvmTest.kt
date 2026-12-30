package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.extension.GizaExtensions
import mobi.giza.compose.extension.HostExtensions
import mobi.giza.compose.extension.HostKind
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.subgroup.SubgroupBirthCertificateEvent
import mobi.giza.compose.nostr.RetiredKinds
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent

/**
 * Giza declines what is a wallet's to sign, out loud (docs/giza-wallet-removal.md,
 * Phase 1).
 *
 * A Bennu member can put a wallet to a group Giza is in. Giza can no longer check one,
 * and a device that signs what it cannot check is a rubber stamp, so it declines. It
 * used to drop a proposal it refused without a word, which the group cannot tell from a
 * phone in a pocket; a decline is counted, so the members who can sign know where they
 * stand.
 *
 * Each proposal here is a real one, made on Alice's device -- which stands in for a
 * Bennu member's, since proposing checks nothing -- and handed to Bob's through the
 * inbound path, because the event ids are rebuilt there and a fabricated proposal would
 * be dropped before the check under test ran.
 */
class WalletDeclineJvmTest {
    private val participants = 3
    private val threshold = 2

    private val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(
        thresholdSecretKey = PrivateKey(
            ByteVector32("1c0ffee0000000000000000000000000000000000000000000000000000000a1")
        ),
        nParticipants = participants,
        threshold = threshold
    )

    private val thresholdPublicKey = keyMaterial.thresholdPublicKey.value.toHex()
    private val roomId = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)
    private val ceremonyId = "ceremony".padEnd(64, '0')
    private val members = listOf("a", "b", "c").map { it.repeat(64) }
    private val hostKeys = listOf("2a", "2b", "2c").map { it.padEnd(66, '0') }

    private val alice = members[0]
    private val bob = members[1]

    private lateinit var db: GizaDatabase
    private lateinit var room: LocalChatRoom

    @AfterTest
    fun closeDatabase() {
        if (::db.isInitialized) db.close()
    }

    private suspend fun openDevice(owner: HexKey) {
        if (::db.isInitialized) db.close()
        db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

        val index = members.indexOf(owner)
        val nostrEventId = "e$owner".take(64)
        db.nostrEventDao().upsert(
            NostrEvent(id = nostrEventId, pubKey = owner, kind = 0, tags = emptyArray(), content = "{}", sig = "0".repeat(128))
        )
        db.profileDao().upsert(Profile(publicKey = owner, nostrEventId = nostrEventId))

        val chatRoom = ChatRoom(
            id = roomId,
            userPublicKey = owner,
            subject = "Ekklesia",
            description = SharedKeyDerivation.describe("Admins of the group."),
            mlsGroupState = null
        )
        db.chatRoomDao().upsert(chatRoom)

        db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = roomId,
                coordinatorPublicKey = alice,
                userPublicKey = owner,
                threshold = threshold,
                participantCount = participants,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = hostKeys[index],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = thresholdPublicKey,
                secretShare = keyMaterial.secretShares[index].value.toHex(),
                publicShares = keyMaterial.publicShares.joinToString(",") { it.value.toHex() }
            )
        )
        members.forEachIndexed { i, member ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(sessionId = ceremonyId, userPublicKey = owner, participantPublicKey = member, kind = DkgRitualEvents.HOST_KEY, payload = hostKeys[i])
            )
        }

        room = LocalChatRoom(chatRoom = chatRoom)
    }

    /** What this device has queued for the group, of one kind. The room is NIP-17 here. */
    private suspend fun queued(kind: Kind) = db.giftWrapPayloadDao()
        .getByChatRoomAndKinds(roomId, listOf(kind))
        .filter { it.publicKey == room.chatRoom.userPublicKey }

    /**
     * Alice's device proposes one event of [kind]; Bob's device receives the proposal.
     * Returns the session id, with [db] and [room] left on Bob's device.
     */
    private suspend fun proposalReachesBob(kind: Kind, tags: Array<Array<String>> = arrayOf(), content: String = "{}"): String {
        openDevice(alice)
        val session = FrostSigningManager.proposeSigning(
            database = db,
            localChatRoom = room,
            userPublicKey = alice,
            kind = kind,
            tags = tags,
            content = content
        )
        val proposal = queued(FrostSigningEvents.PROPOSAL).single().content

        openDevice(bob)
        FrostSigningManager.processSigningPayload(
            database = db,
            localChatRoom = room,
            innerEvent = Event(
                id = "proposal".padEnd(64, '0'),
                pubKey = alice,
                createdAt = Clock.System.now().epochSeconds,
                kind = FrostSigningEvents.PROPOSAL,
                tags = FrostSigningEvents.assembleTags(sessionId = session.id, dkgSessionId = ceremonyId),
                content = proposal,
                sig = ""
            ),
            userPublicKey = bob
        )
        return session.id
    }

    private suspend fun assertDeclinedAsWallet(sessionId: String) {
        val session = db.frostSigningSessionDao().getSessionById(sessionId, bob)
        assertNotNull(session, "declined, not dropped: the session is filed so the decline can go out")
        assertNotNull(session.signDeclinedAt)
        assertNull(session.signApprovedAt)
        assertFalse(FrostSigningManager.isAwaitingApproval(session, db.frostSigningSessionDao().getItems(sessionId, bob)), "and nobody is asked")

        val declines = queued(FrostSigningEvents.DECLINE)
        assertEquals(1, declines.size, "the decline is published, so the group counts it")
        assertEquals(WalletRefusal.REASON, declines.single().content)
        assertEquals(emptyList(), queued(FrostSigningEvents.NONCE), "and nothing of the signature goes out")
    }

    /**
     * The process's extensions for the length of [block], as a host's GizaRuntime installs them,
     * and the ones before put back after (docs/giza-library.md, Phase 5).
     */
    private suspend fun <T> withExtensions(extensions: GizaExtensions, block: suspend () -> T): T {
        val before = HostExtensions.current
        HostExtensions.install(extensions)
        try {
            return block()
        } finally {
            HostExtensions.install(before)
        }
    }

    @Test
    fun `a retired kind a host claims is not declined, and waits like any other proposal`() = runBlocking {
        withExtensions(GizaExtensions(listOf(HostKind(30331)))) {
            val sessionId = proposalReachesBob(30331)
            val session = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, bob))
            assertNull(session.signDeclinedAt, "a host with a wallet of its own signs its wallet's kinds")
            assertEquals(emptyList(), queued(FrostSigningEvents.DECLINE))
        }
    }

    @Test
    fun `a host's check declines a kind it claims, with the host's own reason`() = runBlocking {
        val reason = "This device signs only entries its schema allows"
        withExtensions(GizaExtensions(listOf(HostKind(31888, check = { reason })))) {
            val sessionId = proposalReachesBob(31888)
            val session = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, bob))
            assertNotNull(session.signDeclinedAt)
            assertEquals(listOf(reason), queued(FrostSigningEvents.DECLINE).map { it.content })
        }
    }

    @Test
    fun `a kind nobody claims is signed as before, wallets apart`() = runBlocking {
        val sessionId = proposalReachesBob(31888)
        val session = assertNotNull(db.frostSigningSessionDao().getSessionById(sessionId, bob))
        assertNull(session.signDeclinedAt, "the library declines wallets, not kinds it does not know")
    }

    @Test
    fun `a group wallet statement is declined on arrival, out loud`() = runBlocking {
        assertDeclinedAsWallet(proposalReachesBob(30331))
    }

    @Test
    fun `a member wallet certificate is declined on arrival`() = runBlocking {
        assertDeclinedAsWallet(proposalReachesBob(30334))
    }

    @Test
    fun `a Lightning wallet authorisation is declined on arrival`() = runBlocking {
        assertDeclinedAsWallet(proposalReachesBob(30363))
    }

    @Test
    fun `a birth certificate that makes a guarded subgroup is declined`() = runBlocking {
        assertDeclinedAsWallet(
            proposalReachesBob(SubgroupBirthCertificateEvent.KIND, tags = arrayOf(arrayOf("wallet", "guarded")))
        )
    }

    @Test
    fun `a birth certificate that grants guardian keys is declined`() = runBlocking {
        assertDeclinedAsWallet(
            proposalReachesBob(SubgroupBirthCertificateEvent.KIND, tags = arrayOf(arrayOf("guardian", "02".padEnd(66, '0'), "12")))
        )
    }

    @Test
    fun `a transaction proposal is filed declined without being read`() = runBlocking {
        openDevice(bob)
        FrostSigningManager.processSigningPayload(
            database = db,
            localChatRoom = room,
            innerEvent = Event(
                id = "spend".padEnd(64, '0'),
                pubKey = alice,
                createdAt = Clock.System.now().epochSeconds,
                kind = RetiredKinds.TRANSACTION_PROPOSAL,
                tags = FrostSigningEvents.assembleTags(sessionId = "t".repeat(64), dkgSessionId = ceremonyId) +
                    arrayOf(arrayOf("chain", "mainnet"), arrayOf("account", "0")),
                content = "cHNidP8=",
                sig = ""
            ),
            userPublicKey = bob
        )

        assertEquals(FrostSigningSubject.TRANSACTION, db.frostSigningSessionDao().getSessionById("t".repeat(64), bob)?.subject)
        assertDeclinedAsWallet("t".repeat(64))
    }

    @Test
    fun `a key state carrying a guarded certificate is declined`() = runBlocking {
        val certificate = Event(
            id = "c".repeat(64),
            pubKey = "d".repeat(64),
            createdAt = 1_700_000_000,
            kind = SubgroupBirthCertificateEvent.KIND,
            tags = arrayOf(arrayOf("d", roomId), arrayOf("wallet", "guarded")),
            content = roomId,
            sig = "e".repeat(128)
        )
        assertDeclinedAsWallet(
            proposalReachesBob(GroupKeyStateEvent.KIND, tags = arrayOf(arrayOf("birth_certificate", certificate.toJson())))
        )
    }

    @Test
    fun `an ordinary event is still put to the member`() = runBlocking {
        val sessionId = proposalReachesBob(kind = 1, content = "Something for the group to say")

        val session = db.frostSigningSessionDao().getSessionById(sessionId, bob)
        assertNotNull(session)
        assertNull(session.signDeclinedAt)
        assertTrue(FrostSigningManager.isAwaitingApproval(session, db.frostSigningSessionDao().getItems(sessionId, bob)))
        assertEquals(emptyList(), queued(FrostSigningEvents.DECLINE))
    }

    @Test
    fun `approving a wallet's session declines it instead`() = runBlocking {
        openDevice(bob)
        val session = FrostSigningSession(
            id = "s".repeat(64),
            chatRoomId = roomId,
            coordinatorPublicKey = alice,
            userPublicKey = bob,
            dkgSessionId = ceremonyId,
            threshold = threshold,
            participantCount = participants,
            signerId = members.indexOf(bob),
            derivationPath = SharedKeyDerivation.formatPath(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH),
            subject = FrostSigningSubject.TRANSACTION,
        )
        db.frostSigningSessionDao().upsert(session)
        db.frostSigningSessionDao().upsertItems(
            listOf(FrostSigningItem(sessionId = session.id, userPublicKey = bob, itemIndex = 0, unsignedEventJson = "{}", eventId = "e".repeat(64), nonceRandom = "f".repeat(64)))
        )

        FrostSigningManager.approve(db, room, session.id, bob)

        assertDeclinedAsWallet(session.id)
    }
}
