package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.protocolCore.ConvergenceStatus
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.repository.DatabaseMarmotRepository

/**
 * A fork whose two halves arrive either side of a restart (docs/marmot-convergence-window.md).
 *
 * `ConvergenceForkJvmTest` proves two observers settle on the same branch when both commits
 * reach one process. On a phone the process is killed whenever Android likes, so the common case
 * is the other one: the device applies the first commit, is killed, and the competitor arrives in
 * the next process. marmot-kmp can still settle that only if the room's convergence window -- the
 * parent both commits were authored against -- was saved. Before `MarmotConvergenceWindow` it was
 * not, the competitor read as an echo, and the device stayed on its own branch for good: every
 * message from the group undecryptable, every message it sent unreadable to the group.
 */
class ConvergenceAcrossRestartJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val scope = CoroutineScope(Dispatchers.Default)
    private val marmotRepository = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)

    @AfterTest
    fun closeDb() = db.close()

    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()

    private fun MlsGroup.contextBytes() = saveState().groupContext.toTlsBytes()

    private suspend fun join(owner: MarmotStandIn, routingId: String, joiner: MarmotStandIn) {
        val bundle = joiner.makeBundle()
        val commit = owner.commitLocally(routingId) { owner.manager.addMember(routingId, bundle.keyPackage.toTlsBytes()) }
        val (_, id) = joiner.manager.processWelcome(assertNotNull(commit.welcomeBytes), bundle)
        joiner.inbound.trackGroup(id)
    }

    private suspend fun fanOut(event: GroupEvent, vararg members: MarmotStandIn) =
        members.forEach { assertIs<GroupEventResult.CommitProcessed>(it.inbound.processGroupEvent(event)) }

    /** What a relaunch does to the engine: the old one is retired, and the next use builds one from disk. */
    private suspend fun restartEngine() {
        val before = db.marmotEngine
        db.prepareMarmotEngineForIdentity(identityToken = Any())
        db.drainRetiredEngines()
        val after = db.marmotEngine
        assertTrue(before !== after, "the engine was not rebuilt")
        after.ensureRestored()
    }

    /**
     * Alice's group with Bob as a second admin, Dana and the app as plain members, every one of
     * them at the same epoch. Then Alice and Bob each add a different member against that epoch.
     */
    private suspend fun forkedGroup(): Fork {
        val alice = MarmotStandIn()
        val bob = MarmotStandIn()
        val dana = MarmotStandIn()
        MarmotStandIn.seedProfile(db, userHex, "us")
        val routingId = alice.createGroup("forked across a restart")
        join(alice, routingId, bob)
        alice.commitLocally(routingId) {
            val staged = alice.manager.stageAppDataUpdate(
                routingId, AdminPolicyV1.COMPONENT_ID,
                AdminPolicyV1.of(listOf(alice.keyPair.pubKey, bob.keyPair.pubKey)).encode(),
            )
            alice.manager.installState(routingId, staged.pendingState)
            staged.result
        }
        fanOut(alice.lastCommitEvent(routingId), bob)
        join(alice, routingId, dana)
        fanOut(alice.lastCommitEvent(routingId), bob)
        alice.inviteApp(db, marmotRepository, user, routingId)
        fanOut(alice.lastCommitEvent(routingId), bob, dana)
        val baseEpoch = alice.manager.getGroup(routingId)!!.epoch
        assertEquals(baseEpoch, db.marmotEngine.groupFor(routingId)!!.epoch)

        val peerX = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        val peerY = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        alice.commitLocally(routingId) { alice.manager.addMember(routingId, peerX.toTlsBytes()) }
        bob.commitLocally(routingId) { bob.manager.addMember(routingId, peerY.toTlsBytes()) }
        return Fork(routingId, baseEpoch, dana, alice.lastCommitEvent(routingId), bob.lastCommitEvent(routingId))
    }

    private class Fork(
        val routingId: String,
        val baseEpoch: Long,
        val dana: MarmotStandIn,
        val alicesCommit: GroupEvent,
        val bobsCommit: GroupEvent,
    )

    @Test
    fun `a fork whose second half arrives after a restart still settles with the group`() = runBlocking {
        val fork = forkedGroup()
        val routingId = fork.routingId
        val roomId = db.marmotRoutingDao().chatRoomIdFor(routingId)

        // The app takes Alice's commit as a linear one and moves to her branch. Dana sees Bob's
        // first, and Alice's as the fork.
        MarmotStandIn.storeInApp(db, user, fork.alicesCommit)
        assertEquals(fork.baseEpoch + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertNotNull(db.marmotConvergenceWindowDao().forChatRoomId(roomId), "the window was not saved")
        assertIs<GroupEventResult.CommitProcessed>(fork.dana.inbound.processGroupEvent(fork.bobsCommit))
        assertIs<GroupEventResult.CommitPending>(fork.dana.inbound.processGroupEvent(fork.alicesCommit))
            .also { assertTrue(it.forkDetected) }
        assertNotNull(fork.dana.inbound.resolveConvergence(routingId))

        // Android kills the process. Bob's commit arrives in the next one.
        restartEngine()
        MarmotStandIn.storeInApp(db, user, fork.bobsCommit)

        // The restored window still holds the parent Bob's commit was authored against, so it is
        // seen for the fork it is rather than as an echo of something already applied.
        assertTrue(
            db.marmotEngine.inbound.openConvergencePasses().containsKey(routingId),
            "the competitor was read as an echo: the window did not survive the restart",
        )
        db.marmotEngine.awaitSettled(routingId)

        val ours = db.marmotEngine.groupManager.getGroup(routingId)!!
        val danas = fork.dana.manager.getGroup(routingId)!!
        assertEquals(ConvergenceStatus.SETTLED, db.marmotEngine.inbound.convergenceStatus(routingId))
        assertEquals(danas.epoch, ours.epoch)
        assertEquals(danas.currentMemberIdentities(), ours.currentMemberIdentities())
        assertContentEquals(danas.contextBytes(), ours.contextBytes(), "the app and Dana settled on different branches")
        assertContentEquals(ours.contextBytes(), db.chatRoomDao().findChatRoomById(routingId)!!.chatRoom.toMlsGroup()!!.contextBytes())

        // What settling is for: what the app sends now, Dana reads.
        val hello = MarmotAppEvent.build(pubKey = userHex, kind = 9, content = "back in step", createdAt = 1_700_000_000L).encodeToPayload()
        val sent = db.marmotEngine.outbound.buildGroupEventFromBytes(routingId, hello).signedEvent
        val read = assertIs<GroupEventResult.ApplicationMessage>(fork.dana.inbound.processGroupEvent(sent))
        assertTrue("back in step" in read.innerEventJson)
    }

    @Test
    fun `the window goes with the room's state`() = runBlocking {
        val fork = forkedGroup()
        val routingId = fork.routingId
        val roomId = db.marmotRoutingDao().chatRoomIdFor(routingId)
        MarmotStandIn.storeInApp(db, user, fork.alicesCommit)
        assertNotNull(db.marmotConvergenceWindowDao().forChatRoomId(roomId))

        RoomMlsGroupStateStore(db).delete(routingId)

        assertNull(db.marmotConvergenceWindowDao().forChatRoomId(roomId), "the window outlived the state it extends")
    }
}
