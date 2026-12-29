package mobi.giza.compose.database.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSignerMessage
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.KeyShareMember
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.FrostSigningSubject
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.MarmotStandIn
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import okio.Path.Companion.toPath

class FrostSigningShareHoldersJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())

    @AfterTest
    fun closeDb() = db.close()

    @Test
    fun `observeShareHolders and signerTallies include promoted LIVE KeyShareMembers on generation 1 and exclude STALE`() = runBlocking {
        val alice = MarmotStandIn()
        val bob = MarmotStandIn()
        val carol = MarmotStandIn()
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        MarmotStandIn.seedProfile(db, bob.hex, "Bob")
        MarmotStandIn.seedProfile(db, carol.hex, "Carol")

        val roomId = alice.createGroup("governed")
        db.chatRoomDao().upsert(
            ChatRoom(
                id = roomId,
                userPublicKey = bob.hex,
                subject = "governed",
                description = null,
                mlsGroupState = null,
            )
        )

        val keyId = "k".repeat(64)
        val pk = "02" + "1".repeat(64)
        db.dkgSessionDao().upsert(
            DkgSession(
                id = keyId,
                chatRoomId = roomId,
                coordinatorPublicKey = alice.hex,
                userPublicKey = bob.hex,
                threshold = 2,
                participantCount = 2,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = "02" + "9".repeat(64),
                round1Random = "00".repeat(32),
                round2AuxRandom = "00".repeat(32),
                thresholdPublicKey = pk,
            )
        )
        // Original DKG only had Alice (not Bob or Carol).
        db.dkgSessionDao().upsert(
            DkgParticipantMessage(
                sessionId = keyId,
                userPublicKey = bob.hex,
                participantPublicKey = alice.hex,
                kind = DkgRitualEvents.HOST_KEY,
                payload = "02" + "2".repeat(64),
            )
        )

        // Generation 1: Alice (LIVE), Bob (promoted LIVE), Carol (STALE).
        db.keyShareDao().upsert(
            KeyShareGeneration(
                dkgSessionId = keyId,
                userPublicKey = bob.hex,
                generation = 1,
                secretShare = null,
                publicShares = listOf(pk, pk, pk).joinToString(","),
                state = ShareGenerationState.ACTIVE,
                activatedAt = Instant.fromEpochSeconds(10L),
            )
        )
        db.keyShareDao().upsert(
            listOf(
                KeyShareMember(keyId, bob.hex, 1, 0, alice.hex, "02" + "2".repeat(64), ShareStanding.LIVE),
                KeyShareMember(keyId, bob.hex, 1, 1, bob.hex, "02" + "3".repeat(64), ShareStanding.LIVE),
                KeyShareMember(keyId, bob.hex, 1, 2, carol.hex, "02" + "4".repeat(64), ShareStanding.STALE),
            )
        )

        // The repository reads as the active profile: this device is Bob's.
        val prefsDir = createTempDirectory("share-holders").toFile()
        val bobKey = PrivateKey(ByteVector32(checkNotNull(bob.keyPair.privKey)))
        val bobIdentity = Identity.readOnly(
            id = bobKey.publicKey().xOnly().toWalletId(),
            nostrPublicKey = bob.hex,
            userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("u.preferences_pb").path.toPath() }),
            internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath { prefsDir.resolve("i.preferences_pb").path.toPath() }),
        )
        val repo = DatabaseFrostSigningRepository(
            db,
            CoroutineScope(Dispatchers.Unconfined),
            activeIdentity = MutableStateFlow<Identity?>(bobIdentity),
        )

        // Generation 0 / null still reads DkgParticipantMessage.
        assertEquals(setOf(alice.hex), repo.observeShareHolders(keyId, null).first())
        assertEquals(setOf(alice.hex), repo.observeShareHolders(keyId, 0).first())

        // Generation 1 reads LIVE KeyShareMember rows (Alice + Bob, not STALE Carol).
        assertEquals(setOf(alice.hex, bob.hex), repo.observeShareHolders(keyId, 1).first())

        // Signer tallies for generation 1 count Alice + Bob's nonces and exclude Carol's.
        val sessionId = "s".repeat(64)
        db.frostSigningSessionDao().upsert(
            FrostSigningSession(
                id = sessionId,
                chatRoomId = roomId,
                dkgSessionId = keyId,
                coordinatorPublicKey = alice.hex,
                userPublicKey = bob.hex,
                threshold = 2,
                participantCount = 3,
                signerId = 1,
                generation = 1,
                stage = FrostSigningStage.COLLECTING_NONCES,
                subject = FrostSigningSubject.EVENTS,
            )
        )
        db.frostSigningSessionDao().upsert(
            FrostSignerMessage(sessionId, bob.hex, alice.hex, FrostSigningEvents.NONCE, "n1")
        )
        db.frostSigningSessionDao().upsert(
            FrostSignerMessage(sessionId, bob.hex, bob.hex, FrostSigningEvents.NONCE, "n2")
        )
        db.frostSigningSessionDao().upsert(
            FrostSignerMessage(sessionId, bob.hex, carol.hex, FrostSigningEvents.NONCE, "n3")
        )

        val tallies = repo.observeSignerTalliesForChatRoom(roomId).first()
        val nonceTally = tallies.single { it.sessionId == sessionId && it.kind == FrostSigningEvents.NONCE }
        assertEquals(2, nonceTally.members)
    }
}
