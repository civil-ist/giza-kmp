package mobi.giza.compose.managers

import mobi.giza.compose.database.keyPackageSuite
import mobi.giza.compose.database.primarySuite
import mobi.giza.compose.database.primaryKeyPackage
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.nostr.KeyPackageByIdSync
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.dkg.tags.DkgKeyPackageTag

class DkgKeyPackagePinningJvmTest {

    @Test
    fun `DkgKeyPackageTag normalizes uppercase hex and rejects invalid values`() {
        val idUpper = "A1B2C3D4".repeat(8)
        val parsed = assertNotNull(DkgKeyPackageTag.parse(arrayOf(DkgKeyPackageTag.TAG_NAME, idUpper)))
        assertEquals(idUpper.lowercase(), parsed.keyPackageEventId)
        assertEquals(listOf("dkg_kp", idUpper.lowercase()), parsed.toTagArray().toList())

        assertNull(DkgKeyPackageTag.parse(arrayOf("dkg_session", idUpper)))
        assertNull(DkgKeyPackageTag.parse(arrayOf(DkgKeyPackageTag.TAG_NAME)))
        assertNull(DkgKeyPackageTag.parse(arrayOf(DkgKeyPackageTag.TAG_NAME, "short")))
        assertNull(DkgKeyPackageTag.parse(arrayOf(DkgKeyPackageTag.TAG_NAME, "g".repeat(64))))
    }

    @Test
    fun `HOST_KEY tags active KeyPackage, backfills missing DM relay broadcasts, and triggers exact-id fetch on coordinator`(): Unit = runBlocking {
        CeremonyNetwork.nip17(size = 3).use { network ->
            val coordinator = network.coordinator
            val participant = network.devices[1]

            // Sign and publish participant's active KeyPackage bundle before joining.
            val marmotRepo = DatabaseMarmotRepository(participant.db, CoroutineScope(Dispatchers.Default), keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
            marmotRepo.publishMarmotKeyPackageBundle(participant.keys)
            val unsigned = participant.db.unsignedNostrEventDao().getAllUnprocessedUnsignedNostrEvents()
                .primaryKeyPackage(participant.publicKey)
            val signedKp = NostrSignerSync(participant.keys).signNormal<KeyPackageEvent>(
                createdAt = unsigned.createdAt.epochSeconds,
                kind = unsigned.kind,
                tags = unsigned.tags,
                content = unsigned.content,
            )
            val kpEventEntity = NostrEvent(
                id = signedKp.id,
                pubKey = signedKp.pubKey,
                kind = signedKp.kind,
                tags = signedKp.tags,
                content = signedKp.content,
                sig = signedKp.sig,
                unsignedNostrEventId = unsigned.id,
                createdAt = Instant.fromEpochSeconds(signedKp.createdAt),
            )
            participant.db.nostrDao().publishNostrEvent(
                unsignedNostrEvent = unsigned,
                nostrEvent = kpEventEntity,
                relayURLs = listOf("wss://relay.eu.whitenoise.chat/"),
                activeKeyPair = participant.keys,
            )
            // Simulate deleted UnsignedNostrEvent + prior published broadcast on an old relay.
            participant.db.unsignedNostrEventDao().deleteAllForPublicKey(participant.publicKey)
            participant.db.broadcastNostrEventRequestDao().insert(
                listOf(
                    BroadcastNostrEventRequest(
                        nostrEventId = signedKp.id,
                        unsignedNostrEventId = null,
                        status = BroadcastStatus.PUBLISHED,
                        relayURL = "wss://relay.eu.whitenoise.chat/",
                    )
                )
            )

            val session = network.propose(threshold = 2)
            network.deliverUntilQuiet()

            // Participant joins -> HOST_KEY rumor includes dkg_kp, local DB stores it, and KeyPackage backfill runs.
            network.approve(participant, session.id, DkgApprovalStep.HOST_KEY)

            val hostKeyEvent = network.sent(participant, DkgRitualEvents.HOST_KEY).single()
            assertEquals(signedKp.id.lowercase(), DkgRitualEvents.parseKeyPackageEventId(hostKeyEvent.tags))

            val participantOwnRow = assertNotNull(
                participant.db.dkgSessionDao().getMessage(session.id, participant.publicKey, DkgRitualEvents.HOST_KEY, participant.publicKey)
            )
            assertEquals(signedKp.id.lowercase(), participantOwnRow.keyPackageEventId)

            val backfilledRelays = participant.db.broadcastNostrEventRequestDao()
                .getBroadcastNostrEventRequestsByNostrEventId(signedKp.id)
                .map { it.relayURL }
                .toSet()
            assertTrue(
                Relays.DefaultDMRelayList.all { it.url in backfilledRelays },
                "joining participant must backfill active KeyPackage onto DefaultDMRelayList: $backfilledRelays"
            )

            // Deliver HOST_KEY to coordinator -> coordinator stores pinned id and enqueues exact-id fetch.
            network.deliverUntilQuiet()

            val coordRow = assertNotNull(
                coordinator.db.dkgSessionDao().getMessage(session.id, coordinator.publicKey, DkgRitualEvents.HOST_KEY, participant.publicKey)
            )
            assertEquals(signedKp.id.lowercase(), coordRow.keyPackageEventId)
            assertEquals(
                mapOf(participant.publicKey.lowercase() to signedKp.id.lowercase()),
                MarmotGroupCreation.pinnedKeyPackageIdsFor(coordinator.db, session.id, coordinator.publicKey),
            )

            val coordSyncs = coordinator.db.synchronizeNostrEventRequestDao().getAll()
                .filter { it.purpose == KeyPackageByIdSync.PURPOSE }
            assertTrue(coordSyncs.isNotEmpty(), "coordinator must queue exact-id fetch when pinned KeyPackage is absent")
            assertTrue(
                coordSyncs.all {
                    it.synchronizationFilters.single().ids?.toList() == listOf(signedKp.id.lowercase()) &&
                        it.synchronizationFilters.single().authors?.toList() == listOf(participant.publicKey.lowercase())
                }
            )
        }
    }

    @Test
    fun `publishHostKey heals superseded unrotated bundle instead of pinning relay-rejected id`(): Unit = runBlocking {
        CeremonyNetwork.nip17(size = 3).use { network ->
            val participant = network.devices[1]
            val marmotRepo = DatabaseMarmotRepository(participant.db, CoroutineScope(Dispatchers.Default), keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

            marmotRepo.publishMarmotKeyPackageBundle(participant.keys)
            val olderBundle = participant.db.marmotKeyPackageBundleDao()
                .getAllMarmotKeyPackageBundles(participant.publicKey).primarySuite()
                .single()

            marmotRepo.publishMarmotKeyPackageBundle(participant.keys)
            val newerBundle = participant.db.marmotKeyPackageBundleDao()
                .getAllMarmotKeyPackageBundles(participant.publicKey).primarySuite()
                .single { it.id != olderBundle.id }

            // Simulate pre-fix state: older bundle in same dTag slot is still rotated=false, newer is consumed.
            participant.db.marmotKeyPackageBundleDao().upsert(olderBundle.copy(rotated = false, consumed = false))
            participant.db.marmotKeyPackageBundleDao().upsert(newerBundle.copy(consumed = true))

            val session = network.propose(threshold = 2)
            network.deliverUntilQuiet()

            network.approve(participant, session.id, DkgApprovalStep.HOST_KEY)

            val hostKeyEvent = network.sent(participant, DkgRitualEvents.HOST_KEY).single()
            assertNull(
                DkgRitualEvents.parseKeyPackageEventId(hostKeyEvent.tags),
                "superseded bundle must be retired before publishHostKey rather than pinned in dkg_kp",
            )
            assertEquals(
                true,
                participant.db.marmotKeyPackageBundleDao().getMarmotKeyPackageBundleById(olderBundle.id)?.rotated,
            )
        }
    }
}
