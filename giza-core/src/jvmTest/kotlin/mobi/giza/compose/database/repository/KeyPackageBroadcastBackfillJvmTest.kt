package mobi.giza.compose.database.repository

import mobi.giza.compose.database.keyPackageSuite
import mobi.giza.compose.database.primarySuite
import mobi.giza.compose.database.primaryKeyPackage
import androidx.room3.Room
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.nostr.MarmotProfile

class KeyPackageBroadcastBackfillJvmTest {

    private val db: GizaDatabase = getRoomDatabase(
        Room.inMemoryDatabaseBuilder<GizaDatabase>()
    )
    private val scope = CoroutineScope(Dispatchers.Default)
    private val marmotRepository = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

    @AfterTest
    fun closeDb() = db.close()

    private suspend fun signQueuedKeyPackage(user: KeyPair): Pair<mobi.giza.compose.database.model.UnsignedNostrEvent, NostrEvent> {
        val userHex = user.pubKey.toHexKey()
        val unsigned = db.unsignedNostrEventDao().getAllUnprocessedUnsignedNostrEvents()
            .primaryKeyPackage(userHex)
        val signed = NostrSignerSync(user).signNormal<KeyPackageEvent>(
            createdAt = unsigned.createdAt.epochSeconds,
            kind = unsigned.kind,
            tags = unsigned.tags,
            content = unsigned.content,
        )
        val entity = NostrEvent(
            id = signed.id,
            pubKey = signed.pubKey,
            kind = signed.kind,
            tags = signed.tags,
            content = signed.content,
            sig = signed.sig,
            unsignedNostrEventId = unsigned.id,
            createdAt = Instant.fromEpochSeconds(signed.createdAt),
        )
        return unsigned to entity
    }

    @Test
    fun `active signed KeyPackage backfills missing DM relay requests idempotently and skips unsafe URLs`() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()

        marmotRepository.publishMarmotKeyPackageBundle(user)
        val (unsigned, event) = signQueuedKeyPackage(user)

        // Initial publish targeted only the stale default relay.
        db.nostrDao().publishNostrEvent(
            unsignedNostrEvent = unsigned,
            nostrEvent = event,
            relayURLs = listOf("wss://ephemeral.mantra.press/"),
            activeKeyPair = user,
        )

        val initialRequests = db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(event.id)
        assertEquals(listOf("wss://ephemeral.mantra.press/"), initialRequests.map { it.relayURL })

        // App restarts with GIZA_DM_RELAYS pointing to twentyone.ist (also verify unsafe cleartext is dropped).
        val added = marmotRepository.ensureActiveKeyPackageBroadcasts(
            publicKey = userHex,
            targetRelays = listOf("wss://relay.twentyone.ist", "ws://evil.example.com"),
        )
        assertEquals(1, added)

        val afterFirstBackfill = db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(event.id)
        assertEquals(
            setOf("wss://ephemeral.mantra.press/", "wss://relay.twentyone.ist/"),
            afterFirstBackfill.map { it.relayURL }.toSet(),
        )
        val newRequest = afterFirstBackfill.single { it.relayURL == "wss://relay.twentyone.ist/" }
        assertEquals(BroadcastStatus.PENDING, newRequest.status)

        // Trailing-slash variant and already-present relays must not enqueue duplicates.
        val repeated = marmotRepository.ensureActiveKeyPackageBroadcasts(
            publicKey = userHex,
            targetRelays = listOf("wss://ephemeral.mantra.press", "wss://relay.twentyone.ist/"),
        )
        assertEquals(0, repeated)
        assertEquals(2, db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(event.id).size)
    }

    @Test
    fun `rotated or consumed KeyPackage bundles are not backfilled`() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()

        marmotRepository.publishMarmotKeyPackageBundle(user)
        val (unsigned, event) = signQueuedKeyPackage(user)
        db.nostrDao().publishNostrEvent(
            unsignedNostrEvent = unsigned,
            nostrEvent = event,
            relayURLs = listOf("wss://ephemeral.mantra.press/"),
            activeKeyPair = user,
        )

        val bundle = db.marmotKeyPackageBundleDao().getAllMarmotKeyPackageBundles(userHex).primarySuite().single()
        marmotRepository.rotateMarmotKeyPackageBundle(bundle)

        val added = marmotRepository.ensureActiveKeyPackageBroadcasts(
            publicKey = userHex,
            targetRelays = listOf("wss://relay.twentyone.ist"),
        )
        assertEquals(0, added)
        assertEquals(
            listOf("wss://ephemeral.mantra.press/"),
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(event.id).map { it.relayURL },
        )
    }

    @Test
    fun `local KeyPackage publish without Profile does not insert onboarding placeholder while remote KeyPackage indexes cleanly`() = runBlocking {
        val localUser = KeyPair()
        val localHex = localUser.pubKey.toHexKey()

        marmotRepository.publishMarmotKeyPackageBundle(localUser)
        val (unsigned, localEvent) = signQueuedKeyPackage(localUser)

        db.nostrDao().publishNostrEvent(
            unsignedNostrEvent = unsigned,
            nostrEvent = localEvent,
            relayURLs = listOf("wss://relay.twentyone.ist/"),
            activeKeyPair = localUser,
        )

        // Must preserve null Profile so NavigationViewModel does not skip Create Profile during onboarding.
        assertNull(db.profileDao().getProfileByPublicKey(localHex))
        assertNull(db.marmotKeyPackageDao().getMarmotKeyPackageById(localEvent.id))

        // Duplicate placeholder inserts must ignore conflicts cleanly.
        val peer = KeyPair()
        val peerHex = peer.pubKey.toHexKey()
        marmotRepository.publishMarmotKeyPackageBundle(peer)
        val (_, peerSigned) = signQueuedKeyPackage(peer)
        val remotePeerEvent = peerSigned.copy(unsignedNostrEventId = null)

        db.nostrDao().storeNostrEvent(
            nostrEvent = remotePeerEvent,
            relayURL = "wss://relay.twentyone.ist/",
            synchronizationRelayURLs = listOf("wss://relay.twentyone.ist/"),
            level = 0,
            activeKeyPair = localUser,
        )

        val peerProfile = assertNotNull(db.profileDao().getProfileByPublicKey(peerHex))
        assertEquals(GENESIS_AT, peerProfile.createdAt)
        assertNotNull(db.marmotKeyPackageDao().getMarmotKeyPackageById(remotePeerEvent.id))

        // Re-inserting placeholder for the same peer is a no-op rather than throwing ConstraintException.
        db.profileDao().insertPlaceholderProfile(
            Profile(
                publicKey = peerHex,
                displayName = "LOADING...",
                createdAt = GENESIS_AT,
                nostrEventId = remotePeerEvent.id,
            )
        )
        assertEquals(MarmotProfile.CURRENT.wireName, db.marmotKeyPackageDao().getMarmotKeyPackageById(remotePeerEvent.id)?.profile)
    }

    @Test
    fun `backfill succeeds with null unsignedNostrEventId after UnsignedNostrEvent row is deleted`() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()

        marmotRepository.publishMarmotKeyPackageBundle(user)
        val (unsigned, event) = signQueuedKeyPackage(user)

        db.nostrDao().publishNostrEvent(
            unsignedNostrEvent = unsigned,
            nostrEvent = event,
            relayURLs = listOf("wss://relay.eu.whitenoise.chat/"),
            activeKeyPair = user,
        )

        // Simulate deleting UnsignedNostrEvent rows after signing, leaving stale integer ids on NostrEvent.
        db.unsignedNostrEventDao().deleteAllForPublicKey(userHex)
        db.broadcastNostrEventRequestDao().insert(
            listOf(
                mobi.giza.compose.database.model.BroadcastNostrEventRequest(
                    nostrEventId = event.id,
                    unsignedNostrEventId = null,
                    status = BroadcastStatus.PUBLISHED,
                    relayURL = "wss://relay.eu.whitenoise.chat/",
                )
            )
        )

        val added = marmotRepository.ensureActiveKeyPackageBroadcasts(
            publicKey = userHex,
            targetRelays = listOf("wss://relay.twentyone.ist/"),
        )
        assertEquals(1, added)

        val backfilled = db.broadcastNostrEventRequestDao()
            .getBroadcastNostrEventRequestsByNostrEventId(event.id)
            .single { it.relayURL == "wss://relay.twentyone.ist/" }
        assertNull(backfilled.unsignedNostrEventId)
        assertEquals(BroadcastStatus.PENDING, backfilled.status)
    }

    @Test
    fun `ensureActiveKeyPackageBroadcasts retires and skips superseded unrotated bundles`() = runBlocking {
        val user = KeyPair()
        val userHex = user.pubKey.toHexKey()

        marmotRepository.publishMarmotKeyPackageBundle(user)
        val (unsigned1, event1) = signQueuedKeyPackage(user)
        db.nostrDao().publishNostrEvent(
            unsignedNostrEvent = unsigned1,
            nostrEvent = event1,
            relayURLs = listOf("wss://ephemeral.mantra.press/"),
            activeKeyPair = user,
        )
        db.unsignedNostrEventDao().deleteAllForPublicKey(userHex)
        db.broadcastNostrEventRequestDao().insert(
            listOf(
                mobi.giza.compose.database.model.BroadcastNostrEventRequest(
                    nostrEventId = event1.id,
                    unsignedNostrEventId = null,
                    status = BroadcastStatus.PUBLISHED,
                    relayURL = "wss://ephemeral.mantra.press/",
                )
            )
        )

        marmotRepository.publishMarmotKeyPackageBundle(user)
        val (unsigned2, event2) = signQueuedKeyPackage(user)
        db.nostrDao().publishNostrEvent(
            unsignedNostrEvent = unsigned2,
            nostrEvent = event2,
            relayURLs = listOf("wss://ephemeral.mantra.press/"),
            activeKeyPair = user,
        )

        val bundle1 = assertNotNull(db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(event1.id))
        val bundle2 = assertNotNull(db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(event2.id))
        // Simulate pre-fix state where superseded bundle1 was still unrotated while bundle2 was consumed.
        db.marmotKeyPackageBundleDao().upsert(bundle1.copy(rotated = false, consumed = false))
        db.marmotKeyPackageBundleDao().upsert(bundle2.copy(consumed = true))

        val added = marmotRepository.ensureActiveKeyPackageBroadcasts(
            publicKey = userHex,
            targetRelays = listOf("wss://relay.twentyone.ist/"),
        )
        assertEquals(0, added)
        assertEquals(
            listOf("wss://ephemeral.mantra.press/"),
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(event1.id).map { it.relayURL },
        )
        assertEquals(
            true,
            db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(event1.id)?.rotated,
        )
    }
}
