package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.protocolCore.ConvergencePolicy
import com.vitorpamplona.marmot.protocolCore.ConvergenceStatus
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.TestHost
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.repository.DatabaseMarmotRepository

/**
 * An engine given a convergence clock times its passes by that clock alone: a pass opened by a
 * fork keeps collecting input until the clock, not the wall, passes its quiescence window. That
 * is what lets a test, or MDK's `advance_time`, close a pass without waiting.
 */
class ConvergenceClockJvmTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val marmotRepository = DatabaseMarmotRepository(db, scope, keyPackageClientName = TestHost.keyPackageClientName)

    @Volatile
    private var nowMs = 0L

    init {
        db.prepareMarmotEngineForIdentity(identityToken = Any()) { database ->
            MarmotEngine(database, convergenceClock = { nowMs }).also {
                // No background settle: only the test moves the pass on.
                it.convergenceSettleTickMsForTest = Long.MAX_VALUE / 4
            }
        }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { db.marmotEngine.awaitDrained() }
        scope.cancel()
        db.close()
    }

    private suspend fun join(owner: MarmotStandIn, routingId: String, joiner: MarmotStandIn) {
        val bundle = joiner.makeBundle()
        val commit = owner.commitLocally(routingId) { owner.manager.addMember(routingId, bundle.keyPackage.toTlsBytes()) }
        val (_, id) = joiner.manager.processWelcome(assertNotNull(commit.welcomeBytes), bundle)
        joiner.inbound.trackGroup(id)
    }

    private suspend fun fanOut(event: GroupEvent, vararg members: MarmotStandIn) =
        members.forEach { assertIs<GroupEventResult.CommitProcessed>(it.inbound.processGroupEvent(event)) }

    @Test
    fun aForkOpensAPassThatClosesOnlyWhenTheInjectedClockPassesItsQuietWindow() = runBlocking {
        val user = KeyPair()
        val alice = MarmotStandIn()
        val bob = MarmotStandIn()
        MarmotStandIn.seedProfile(db, user.pubKey.toHexKey(), "us")
        val routingId = alice.createGroup("forked")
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
        alice.inviteApp(db, marmotRepository, user, routingId)
        fanOut(alice.lastCommitEvent(routingId), bob)

        // Alice and Bob each add someone against the same epoch: the app opens a pass.
        val peerX = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        val peerY = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        alice.commitLocally(routingId) { alice.manager.addMember(routingId, peerX.toTlsBytes()) }
        bob.commitLocally(routingId) { bob.manager.addMember(routingId, peerY.toTlsBytes()) }
        MarmotStandIn.storeInApp(db, user, alice.lastCommitEvent(routingId))
        MarmotStandIn.storeInApp(db, user, bob.lastCommitEvent(routingId))
        assertTrue(db.marmotEngine.inbound.openConvergencePasses().containsKey(routingId))

        val quietWindow = ConvergencePolicy.V1.settlementQuiescenceMs
        assertEquals(ConvergenceStatus.SYNCING, db.marmotEngine.inbound.convergenceStatus(routingId))
        nowMs += quietWindow - 1
        assertEquals(ConvergenceStatus.SYNCING, db.marmotEngine.inbound.convergenceStatus(routingId))
        nowMs += 1
        assertEquals(ConvergenceStatus.RESOLVING, db.marmotEngine.inbound.convergenceStatus(routingId))

        // Closed by the clock, the pass settles on the next settle tick, as any other.
        assertNotNull(db.marmotEngine.resolveConvergenceNow(routingId))
        assertEquals(ConvergenceStatus.SETTLED, db.marmotEngine.inbound.convergenceStatus(routingId))
    }
}
