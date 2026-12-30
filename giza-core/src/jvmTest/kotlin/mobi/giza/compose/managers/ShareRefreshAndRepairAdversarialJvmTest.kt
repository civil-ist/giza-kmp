package mobi.giza.compose.managers

import androidx.room3.Room
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.crypto.frost.Frost
import fr.acinq.bitcoin.crypto.frost.KeyMaterial
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.database.model.types.ShareRefreshApprovalStep
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareRefreshStage
import mobi.giza.compose.database.model.types.ShareRepairStage
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.frost.PromotionEvents
import mobi.giza.compose.nostr.frost.ShareRefreshEvents
import mobi.giza.compose.nostr.frost.ShareRepairEvents

class ShareRefreshAndRepairAdversarialJvmTest {
    private val devices = mutableListOf<Device>()
    private val ceremonyId = "ceremony".padEnd(64, '0')
    private val ferried = (ShareRefreshEvents.ALL + ShareRepairEvents.ALL + FrostSigningEvents.ALL).toList()
    private val signingHeldOpen: (MarmotInnerEvent) -> Boolean = {
        it.kind in FrostSigningEvents.ALL && !FrostSigningEvents.isProposal(it.kind)
    }

    @BeforeTest
    fun resetOverrides() {
        RoomAdmins.override = null
        ShareRepairManager.beforeEnrollmentEffectForTest = null
    }

    @AfterTest
    fun closeDatabases() {
        devices.forEach { it.db.close() }
        RoomAdmins.override = null
        ShareRepairManager.beforeEnrollmentEffectForTest = null
    }

    private inner class Group(n: Int, val t: Int) {
        val keyPairs: List<KeyPair> = List(n) { KeyPair() }
        val members: List<HexKey> = keyPairs.map { it.pubKey.toHexKey() }
        val hostKeys: List<HexKey> = keyPairs.map {
            ChillDkgRitualManager.deriveHostPublicKey(it.privKey!!).value.toHex()
        }
        val idOf: List<Int> = hostKeys.map { hostKeys.sorted().indexOf(it) }
        val keyMaterial: KeyMaterial = Frost.trustedDealerKeygen(
            PrivateKey(ByteVector32("7e57ab1e".padEnd(64, '1'))),
            n,
            t,
        )
        val thresholdPublicKey: HexKey = keyMaterial.thresholdPublicKey.value.toHex()
        val roomId: HexKey = SharedKeyDerivation.marmotGroupId(thresholdPublicKey)
    }

    private inner class Device(
        val group: Group,
        val index: Int,
        val db: GizaDatabase,
        val room: LocalChatRoom,
        val keyPair: KeyPair = group.keyPairs[index],
    ) {
        val publicKey: HexKey = keyPair.pubKey.toHexKey()
        val privateKey: ByteArray = keyPair.privKey!!
        val received = mutableSetOf<String>()

        suspend fun key(): DkgSession = db.dkgSessionDao().getSessionById(ceremonyId, publicKey)!!
        suspend fun refresh(id: String) = db.shareRefreshDao().getSessionById(id, publicKey)
        suspend fun active() = ShareGenerations.active(db, key())
    }

    private suspend fun device(group: Group, index: Int): Device {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        group.members.forEach { member ->
            val nostrEventId = "e$member".take(64)
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = nostrEventId,
                    pubKey = member,
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128),
                ),
            )
            db.profileDao().upsert(Profile(publicKey = member, nostrEventId = nostrEventId))
        }
        val publicKey = group.members[index]
        val chatRoom = ChatRoom(
            id = group.roomId,
            userPublicKey = publicKey,
            subject = "Ekklesia",
            description = SharedKeyDerivation.describe("Admins."),
            mlsGroupState = "00",
        )
        db.chatRoomDao().upsert(chatRoom)
        val id = group.idOf[index]
        db.dkgSessionDao().upsert(
            DkgSession(
                id = ceremonyId,
                chatRoomId = group.roomId,
                coordinatorPublicKey = group.members.first(),
                userPublicKey = publicKey,
                threshold = group.t,
                participantCount = group.members.size,
                stage = DkgRitualStage.COMPLETE,
                hostPublicKey = group.hostKeys[index],
                round1Random = "1".repeat(64),
                round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = group.thresholdPublicKey,
                secretShare = group.keyMaterial.secretShares[id].value.toHex(),
                publicShares = group.keyMaterial.publicShares.joinToString(",") { it.value.toHex() },
            ),
        )
        group.members.forEachIndexed { i, member ->
            db.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = ceremonyId,
                    userPublicKey = publicKey,
                    participantPublicKey = member,
                    kind = DkgRitualEvents.HOST_KEY,
                    payload = group.hostKeys[i],
                ),
            )
        }
        return Device(group, index, db, LocalChatRoom(chatRoom = chatRoom)).also { devices += it }
    }

    private suspend fun devicesFor(group: Group): List<Device> = group.members.indices.map { device(group, it) }

    private suspend fun outbox(device: Device): List<MarmotInnerEvent> =
        device.db.marmotInnerEventDao()
            .getByChatRoomAndKinds(chatRoomId = device.group.roomId, kinds = ferried)
            .filter { it.publicKey == device.publicKey }
            .sortedWith(compareBy({ it.createdAt }, { it.kind }, { it.id }))

    private fun MarmotInnerEvent.toEvent() = Event(
        id = id,
        pubKey = publicKey,
        createdAt = createdAt.epochSeconds,
        kind = kind,
        tags = tags,
        content = content,
        sig = "",
    )

    private suspend fun deliver(queued: MarmotInnerEvent, to: Device) {
        if (!to.received.add(queued.id)) return
        to.db.marmotInnerEventDao().upsert(queued.copy(chatRoomId = to.group.roomId))
        val event = queued.toEvent()
        when {
            ShareRefreshEvents.isShareRefreshKind(event.kind) ->
                ShareRefreshManager.processRefreshPayload(to.db, to.room, event, to.publicKey, to.privateKey)
            ShareRepairEvents.isShareRepairKind(event.kind) ->
                ShareRepairManager.processRepairPayload(to.db, to.room, event, to.publicKey, to.privateKey)
            else -> FrostSigningManager.processSigningPayload(to.db, to.room, event, to.publicKey)
        }
    }

    private suspend fun pump(
        between: List<Device>,
        hold: (MarmotInnerEvent) -> Boolean = { false },
        tamper: (MarmotInnerEvent) -> MarmotInnerEvent = { it },
    ) {
        var moved = true
        while (moved) {
            moved = false
            for (from in between) for (to in between) {
                if (from === to) continue
                outbox(from).forEach { queued ->
                    if (queued.id in to.received || hold(queued)) return@forEach
                    moved = true
                    deliver(tamper(queued), to)
                }
            }
        }
    }

    private suspend fun propose(
        by: Device,
        withheld: Map<Int, ShareStanding> = emptyMap(),
    ) = ShareRefreshManager.proposeRefresh(by.db, by.room, by.publicKey, by.privateKey, by.key(), withheld)

    private suspend fun approveRefreshes(
        between: List<Device>,
        refreshId: String,
        hold: (MarmotInnerEvent) -> Boolean = { false },
    ) {
        var asked = true
        while (asked) {
            asked = false
            for (device in between) {
                val session = device.refresh(refreshId) ?: continue
                if (ShareRefreshManager.pendingApproval(device.db, session) != null) {
                    ShareRefreshManager.approve(device.db, device.room, refreshId, device.publicKey, device.privateKey)
                    asked = true
                }
            }
            pump(between, hold = hold)
        }
    }

    private suspend fun approveRepairs(
        between: List<Device>,
        hold: (MarmotInnerEvent) -> Boolean = { false },
    ) {
        var asked = true
        while (asked) {
            asked = false
            for (device in between) {
                device.db.shareRepairDao().getSessionsForKey(ceremonyId, device.publicKey)
                    .filter { ShareRepairManager.isAwaitingApproval(device.db, it) }
                    .forEach {
                        ShareRepairManager.approve(device.db, device.room, it.id, device.publicKey, device.privateKey)
                        asked = true
                    }
            }
            pump(between, hold = hold)
        }
    }

    private suspend fun approveSigning(
        between: List<Device>,
        hold: (MarmotInnerEvent) -> Boolean = { false },
    ) {
        var asked = true
        while (asked) {
            asked = false
            for (device in between) {
                device.db.frostSigningSessionDao().getSessionsForChatRoom(device.group.roomId, device.publicKey)
                    .filter {
                        it.signApprovedAt == null && it.signDeclinedAt == null &&
                            it.stage != FrostSigningStage.COMPLETE && it.stage != FrostSigningStage.FAILED
                    }
                    .forEach {
                        FrostSigningManager.approve(device.db, device.room, it.id, device.publicKey)
                        asked = true
                    }
            }
            pump(between, hold = hold)
        }
    }

    private suspend fun rotatedWithout(withheldIndex: Int? = null): Pair<Group, List<Device>> {
        val group = Group(3, 2)
        val all = devicesFor(group)
        val index = withheldIndex ?: group.idOf.indexOf(group.members.lastIndex)
        val refresh = propose(
            all.first { it.index != index },
            mapOf(group.idOf[index] to ShareStanding.STALE),
        )
        pump(all)
        approveRefreshes(all, refresh.id)
        approveSigning(all)
        return group to all
    }

    private suspend fun stranger(group: Group, keyPair: KeyPair): Device {
        val db = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
        val publicKey = keyPair.pubKey.toHexKey()
        (group.members + publicKey).forEach { member ->
            val nostrEventId = "e$member".take(64)
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = nostrEventId,
                    pubKey = member,
                    kind = 0,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "0".repeat(128),
                ),
            )
            db.profileDao().upsert(Profile(publicKey = member, nostrEventId = nostrEventId))
        }
        val chatRoom = ChatRoom(
            id = group.roomId,
            userPublicKey = publicKey,
            subject = "Ekklesia",
            description = SharedKeyDerivation.describe("Admins."),
            mlsGroupState = "00",
        )
        db.chatRoomDao().upsert(chatRoom)
        return Device(group, -1, db, LocalChatRoom(chatRoom = chatRoom), keyPair).also { devices += it }
    }

    private suspend fun bindNextId(all: List<Device>, member: HexKey, host: HexKey) {
        val alice = all[0]
        val table = alice.active().publicShares!!
        val binding = GroupKeyStateEvent.MemberBinding(table.size, member, host)
        val template = GroupKeyStateManager.generationTemplate(
            alice.db,
            alice.room,
            alice.key(),
            refreshId = null,
            newBinding = binding,
            publicShares = PromotionManager.extended(table, alice.key().threshold),
        )
        FrostSigningManager.proposeSigning(
            alice.db,
            alice.room,
            alice.publicKey,
            template.kind,
            template.tags,
            template.content,
            alice.key(),
            template.createdAt,
        )
        pump(all)
        approveSigning(all)
        pump(all)
    }

    private suspend fun handoverFrom(from: Device, to: HexKey): MarmotInnerEvent = MarmotInnerEvent(
        id = "f".repeat(64),
        publicKey = from.publicKey,
        kind = PromotionEvents.HANDOVER,
        tags = PromotionEvents.handoverTags(from.group.roomId, to),
        content = assertNotNull(PromotionManager.handoverContent(from.db, from.group.roomId, from.publicKey)),
        chatRoomId = from.group.roomId,
    )

    private suspend fun enrollNextId(): Triple<Group, List<Device>, Device> {
        val group = Group(3, 2)
        val all = devicesFor(group)
        val refresh = propose(all[0])
        pump(all)
        approveRefreshes(all, refresh.id)
        approveSigning(all)
        val keyPair = KeyPair()
        val joining = stranger(group, keyPair)
        val host = ChillDkgRitualManager.deriveHostPublicKey(keyPair.privKey!!).value.toHex()
        bindNextId(all, joining.publicKey, host)
        RoomAdmins.override = { RoomAdmins(group.members.toSet() + joining.publicKey, true) }
        PromotionManager.takeHandover(
            joining.db,
            joining.room,
            joining.publicKey,
            joining.privateKey,
            handoverFrom(all[0], joining.publicKey),
        )
        pump(all + joining)
        return Triple(group, all, joining)
    }

    private fun admins(group: Group, vararg removed: HexKey, governed: Boolean = true) {
        RoomAdmins.override = { RoomAdmins(group.members.toSet() - removed.toSet(), governed) }
    }

    private suspend fun statementOpened(by: Device, admins: Set<HexKey>) = FrostSigningManager.proposeSigning(
        by.db,
        by.room,
        by.publicKey,
        kind = GovernanceStatementEvent.KIND,
        tags = GovernanceStatementEvent.assembleTags(
            by.group.roomId,
            epoch = 1,
            change = GovernanceChange(admins = admins),
            proposer = by.publicKey,
        ),
        content = "{}",
    )

    private suspend fun wire(device: Device): List<String> = outbox(device).map { "${it.id}:${it.kind}:${it.content}" }

    @Test
    fun `a stale refresh proposal replayed after activation fails without moving the generation`() = runBlocking<Unit> {
        val (group, all) = rotatedWithout(2)
        val target = all[1]
        val staleId = "a1".repeat(32)
        val recipients = target.active().signerIds.values.sorted()
        val withheld = mapOf(group.idOf[2] to ShareStanding.STALE)
        val stale = MarmotInnerEvent(
            id = "a2".repeat(32),
            publicKey = all[0].publicKey,
            kind = ShareRefreshEvents.PROPOSAL,
            createdAt = Instant.fromEpochSeconds(1_800_000_000),
            tags = ShareRefreshEvents.assembleTags(staleId, ceremonyId, 0, recipients, withheld),
            content = "",
            chatRoomId = group.roomId,
        )

        deliver(stale, target)
        ShareRefreshManager.processRefreshPayload(target.db, target.room, stale.toEvent(), target.publicKey, target.privateKey)

        val refused = assertNotNull(target.refresh(staleId))
        assertEquals(ShareRefreshStage.FAILED, refused.stage)
        assertTrue(refused.failureReason!!.contains("refreshes generation 0"), refused.failureReason)
        assertEquals(1, target.active().generation)
        assertEquals(listOf(1), target.db.keyShareDao().getGenerations(ceremonyId, target.publicKey).map { it.generation })
        assertTrue(outbox(target).none {
            ShareRefreshEvents.parseSessionId(it.tags) == staleId && it.kind == ShareRefreshEvents.ROUND_1
        })
        assertEquals(1, outbox(target).count {
            ShareRefreshEvents.parseSessionId(it.tags) == staleId && it.kind == ShareRefreshEvents.FAILURE
        })
    }

    @Test
    fun `a stale signing proposal replayed after activation is declined once`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val all = devicesFor(group)
        val alice = all[0]
        val bob = all[1]
        val old = FrostSigningManager.proposeSigning(
            alice.db,
            alice.room,
            alice.publicKey,
            kind = 1,
            tags = arrayOf(),
            content = "generation zero",
        )
        val oldProposal = outbox(alice).single {
            it.kind == FrostSigningEvents.PROPOSAL && FrostSigningEvents.parseSessionId(it.tags) == old.id
        }
        val holdOld = { event: MarmotInnerEvent -> FrostSigningEvents.parseSessionId(event.tags) == old.id }
        val refresh = propose(alice)
        pump(all, hold = holdOld)
        approveRefreshes(all, refresh.id, hold = holdOld)

        assertEquals(FrostSigningStage.FAILED, alice.db.frostSigningSessionDao().getSessionById(old.id, alice.publicKey)?.stage)
        deliver(oldProposal, bob)
        val declined = assertNotNull(bob.db.frostSigningSessionDao().getSessionById(old.id, bob.publicKey))
        assertEquals(0, declined.generation)
        assertNotNull(declined.signDeclinedAt)
        assertEquals(FrostSigningManager.GENERATION_REFUSAL, outbox(bob).single {
            it.kind == FrostSigningEvents.DECLINE && FrostSigningEvents.parseSessionId(it.tags) == old.id
        }.content)
        assertNull(bob.db.frostSigningSessionDao().getItems(old.id, bob.publicKey).single().signature)

        FrostSigningManager.processSigningPayload(bob.db, bob.room, oldProposal.toEvent(), bob.publicKey)
        assertEquals(1, outbox(bob).count {
            it.kind == FrostSigningEvents.DECLINE && FrostSigningEvents.parseSessionId(it.tags) == old.id
        })
    }

    @Test
    fun `a demoted admin is excluded and its injected refresh messages are ignored`() = runBlocking<Unit> {
        val group = Group(4, 2)
        val all = devicesFor(group)
        val alice = all[0]
        val bob = all[1]
        val dave = all[3]
        admins(group, dave.publicKey)
        val first = ShareRefreshManager.proposeWithout(
            alice.db,
            alice.room,
            alice.publicKey,
            alice.privateKey,
            dave.publicKey,
        )
        pump(all)

        all.forEach { device ->
            val active = device.active()
            assertEquals(1, active.generation)
            assertEquals(ShareStanding.RETIRED, active.roster.single { it.participantId == group.idOf[3] }.standing)
            assertNull(active.signerIds[dave.publicKey])
        }
        assertNull(dave.active().secretShare)
        val retiredGeneration = assertNotNull(ShareGenerations.at(dave.db, dave.key(), 0))
        assertNull(retiredGeneration.secretShare)
        assertTrue(!ShareGenerations.canSign(dave.db, dave.key()))
        assertNull(FrostSigningManager.completedKey(dave.db, group.roomId, dave.publicKey))
        assertFailsWith<IllegalStateException> { propose(dave) }

        RoomAdmins.override = null
        val second = propose(alice)
        pump(all)
        assertEquals(ShareRefreshApprovalStep.DEAL, ShareRefreshManager.pendingApproval(bob.db, bob.refresh(second.id)!!))
        listOf(ShareRefreshEvents.ROUND_1, ShareRefreshEvents.ROUND_2, ShareRefreshEvents.FAILURE).forEachIndexed { index, kind ->
            deliver(
                MarmotInnerEvent(
                    id = "b$index".padEnd(64, '0'),
                    publicKey = dave.publicKey,
                    kind = kind,
                    createdAt = Instant.fromEpochSeconds(1_800_000_100L + index),
                    tags = ShareRefreshEvents.assembleTags(second.id),
                    content = if (kind == ShareRefreshEvents.FAILURE) "retired member abort" else "00",
                    chatRoomId = group.roomId,
                ),
                bob,
            )
        }

        assertEquals(ShareRefreshStage.COLLECTING_ROUND_1, bob.refresh(second.id)?.stage)
        assertNull(bob.db.shareRefreshDao().getMessage(second.id, bob.publicKey, ShareRefreshEvents.ROUND_1, dave.publicKey))
        assertNull(bob.db.shareRefreshDao().getMessage(second.id, bob.publicKey, ShareRefreshEvents.ROUND_2, dave.publicKey))
        assertEquals(1, bob.active().generation)
    }

    @Test
    fun `retiring an admin without a signed change is never taken part in unasked`() = runBlocking<Unit> {
        val group = Group(4, 2)
        val all = devicesFor(group)
        val alice = all[0]
        val bob = all[1]
        val dave = all[3]
        admins(group)
        ShareRefreshManager.proposeWithout(alice.db, alice.room, alice.publicKey, alice.privateKey, dave.publicKey)
        pump(all)

        val session = assertNotNull(bob.refresh(bob.db.shareRefreshDao().getSessionsForKey(ceremonyId, bob.publicKey).single().id))
        assertEquals(ShareRefreshApprovalStep.DEAL, ShareRefreshManager.pendingApproval(bob.db, session))
        assertTrue(outbox(bob).isEmpty())
        assertEquals(1, ShareRefreshManager.resumeRunning(bob.db, bob.publicKey, bob.privateKey))
        assertEquals(ShareRefreshApprovalStep.DEAL, ShareRefreshManager.pendingApproval(bob.db, bob.refresh(session.id)!!))
        assertTrue(outbox(bob).isEmpty())
        assertEquals(0, bob.active().generation)
        assertNull(bob.db.keyShareDao().getGeneration(ceremonyId, bob.publicKey, 1))
    }

    @Test
    fun `rotation holds block overlapping admin changes and a second refresh`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val all = devicesFor(group)
        val alice = all[0]
        val bob = all[1]
        val statement = statementOpened(alice, setOf(alice.publicKey, bob.publicKey))
        val holdStatement = { event: MarmotInnerEvent ->
            FrostSigningEvents.parseSessionId(event.tags) == statement.id
        }
        assertEquals(RotationHold.AdminChangeInFlight(statement.id), ShareRefreshManager.rotationHold(alice.db, alice.room, alice.key()))
        assertFailsWith<IllegalStateException> { propose(alice) }
        assertNull(AdminGovernance.adminChangeHold(alice.db, alice.room, alice.publicKey))
        alice.db.frostSigningSessionDao().upsert(
            alice.db.frostSigningSessionDao().getSessionById(statement.id, alice.publicKey)!!.copy(stage = FrostSigningStage.FAILED),
        )

        val first = propose(alice)
        pump(all, hold = holdStatement)
        assertEquals(RotationHold.Running(first.id), AdminGovernance.adminChangeHold(bob.db, bob.room, bob.publicKey))
        assertNotNull(bob.refresh(first.id))
        assertEquals(first.id, propose(bob).id)
        assertEquals(1, bob.db.shareRefreshDao().getSessionsForKey(ceremonyId, bob.publicKey).size)
        approveRefreshes(all, first.id, hold = { holdStatement(it) || signingHeldOpen(it) })

        val awaiting = ShareRefreshManager.rotationHold(bob.db, bob.room, bob.key())
        assertTrue(awaiting is RotationHold.AwaitingKeyState && awaiting.generation == 1, awaiting.toString())
        assertFailsWith<IllegalStateException> { propose(bob) }
        approveSigning(all, hold = holdStatement)
        assertNull(ShareRefreshManager.rotationHold(bob.db, bob.room, bob.key()))
        assertNotEquals(first.id, propose(bob).id)
    }

    @Test
    fun `an enrollment hold clears through clean repair and replay sends nothing twice`() = runBlocking<Unit> {
        val (group, all) = rotatedWithout(2)
        val alice = all[0]
        val carol = all[2]
        val carolId = group.idOf[2]
        val state = assertNotNull(GroupKeyStateManager.keyStateFor(alice.db, group.roomId))
        val binding = GroupKeyStateEvent.MemberBinding(carolId, carol.publicKey, group.hostKeys[2])
        alice.db.groupKeyStateDao().upsert(state.copy(memberBindings = binding.encode()))
        assertEquals(RotationHold.Enrolling(carol.publicKey), ShareRefreshManager.rotationHold(alice.db, alice.room, alice.key()))
        assertFailsWith<IllegalStateException> { propose(alice) }

        ShareRepairManager.requestRepair(carol.db, carol.room, carol.publicKey, carol.privateKey, carol.key())
        pump(all)
        approveRepairs(all, hold = { it.kind == ShareRepairEvents.DONE })
        val beforeReplay = all.map { wire(it) }
        all.forEach { ShareRepairManager.replayPending(it.db, it.publicKey, it.privateKey) }
        assertEquals(beforeReplay, all.map { wire(it) })
        pump(all)

        val repaired = assertNotNull(carol.active().secretShare)
        assertEquals(carol.active().publicShares!![carolId], repaired.publicKey())
        assertNotEquals(group.keyMaterial.secretShares[carolId], repaired)
        all.forEach { device ->
            assertEquals(ShareStanding.LIVE, device.active().roster.single { it.participantId == carolId }.standing)
        }
        assertNull(ShareRefreshManager.rotationHold(alice.db, alice.room, alice.key()))

        val signing = FrostSigningManager.proposeSigning(
            alice.db,
            alice.room,
            alice.publicKey,
            kind = 1,
            tags = arrayOf(),
            content = "repaired member signs",
        )
        pump(all)
        FrostSigningManager.approve(carol.db, carol.room, signing.id, carol.publicKey)
        pump(all)
        val completed = alice.db.frostSigningSessionDao().getSessionById(signing.id, alice.publicKey)
        assertEquals(FrostSigningStage.COMPLETE, completed?.stage)
        assertTrue(completed!!.signerIdList()!!.contains(carolId))
    }

    @Test
    fun `malformed and corrupted zero-sum dealings never activate a generation`() = runBlocking<Unit> {
        val corruptions = listOf<(String) -> String>(
            { "not hex" },
            { payload -> payload.dropLast(2) + if (payload.endsWith("00")) "01" else "00" },
        )
        corruptions.forEach { corrupt ->
            val group = Group(3, 2)
            val all = devicesFor(group)
            val refresh = propose(all[0])
            pump(all)
            all.forEach { ShareRefreshManager.approve(it.db, it.room, refresh.id, it.publicKey, it.privateKey) }
            // Tamper a single dealer's ROUND_1: corrupting two dealers' last ciphertext byte with
            // 00<->01 cancels out in coordinator_step1's scalar sum with probability 2/65536.
            pump(all, tamper = {
                if (it.kind == ShareRefreshEvents.ROUND_1 && it.publicKey == all[1].publicKey) {
                    it.copy(content = corrupt(it.content))
                } else {
                    it
                }
            })

            all.forEach { device ->
                assertEquals(ShareRefreshStage.FAILED, device.refresh(refresh.id)?.stage, "device ${device.index}")
                assertEquals(0, device.active().generation, "device ${device.index}")
                val pending = device.db.keyShareDao().getGeneration(ceremonyId, device.publicKey, 1)
                assertTrue(pending == null || pending.state == ShareGenerationState.PENDING, "device ${device.index}")
            }
        }
    }

    @Test
    fun `a dealing filed under the wrong participant index cannot be certified`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val all = devicesFor(group)
        val alice = all[0]
        val bob = all[1]
        val carol = all[2]
        val refresh = propose(alice)
        pump(all)
        all.forEach { ShareRefreshManager.approve(it.db, it.room, refresh.id, it.publicKey, it.privateKey) }
        pump(all, hold = { it.kind == ShareRefreshEvents.ROUND_1 && it.publicKey == carol.publicKey })
        assertNull(alice.refresh(refresh.id)?.coordinatorRound1)

        val bobsDealing = outbox(bob).single { it.kind == ShareRefreshEvents.ROUND_1 }
        deliver(
            bobsDealing.copy(
                id = "c1".repeat(32),
                publicKey = carol.publicKey,
            ),
            alice,
        )
        pump(all)

        all.forEach { device ->
            assertEquals(ShareRefreshStage.FAILED, device.refresh(refresh.id)?.stage, "device ${device.index}")
            assertEquals(0, device.active().generation, "device ${device.index}")
            val pending = device.db.keyShareDao().getGeneration(ceremonyId, device.publicKey, 1)
            assertTrue(pending == null || pending.state == ShareGenerationState.PENDING, "device ${device.index}")
        }
    }

    @Test
    fun `a refresh with fewer than threshold recipients present stalls without partial output`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val all = devicesFor(group)
        val coordinator = all[0]
        val refresh = propose(coordinator)
        pump(all)
        val before = all.map { wire(it) }

        repeat(2) { all.forEach { ShareRefreshManager.resumeRunning(it.db, it.publicKey, it.privateKey) } }

        assertEquals(before, all.map { wire(it) })
        all.forEach { device ->
            assertEquals(ShareRefreshStage.COLLECTING_ROUND_1, device.refresh(refresh.id)?.stage)
            assertNull(device.refresh(refresh.id)?.coordinatorRound1)
            assertEquals(0, device.active().generation)
            assertNull(device.db.keyShareDao().getGeneration(ceremonyId, device.publicKey, 1))
        }
        assertEquals(1, outbox(coordinator).count { it.kind == ShareRefreshEvents.ROUND_1 })
        assertTrue(all.drop(1).all { outbox(it).isEmpty() })
        assertTrue(outbox(coordinator).none { it.kind == ShareRefreshEvents.ROUND_2 || it.kind == ShareRefreshEvents.CERTIFICATE })
    }

    @Test
    fun `restart follow-through is idempotent at dealing sum and pending-share stages`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val all = devicesFor(group)
        val refresh = propose(all[0])
        pump(all)
        val awaitingApproval = all.map { wire(it) }
        all.forEach { ShareRefreshManager.resumeRunning(it.db, it.publicKey, it.privateKey) }
        assertEquals(awaitingApproval, all.map { wire(it) })

        all.forEach { ShareRefreshManager.approve(it.db, it.room, refresh.id, it.publicKey, it.privateKey) }
        pump(all, hold = { it.kind == ShareRefreshEvents.COORDINATOR_ROUND_1 })
        val beforeSumReplay = all.map { wire(it) }
        repeat(2) { all.forEach { ShareRefreshManager.resumeRunning(it.db, it.publicKey, it.privateKey) } }
        assertEquals(beforeSumReplay, all.map { wire(it) })

        pump(all, hold = { it.kind == ShareRefreshEvents.ROUND_2 })
        val pendingShares = all.map { device ->
            assertNotNull(device.db.keyShareDao().getGeneration(ceremonyId, device.publicKey, 1)?.secretShare, "device ${device.index}")
        }
        val beforePendingReplay = all.map { wire(it) }
        repeat(2) { all.forEach { ShareRefreshManager.resumeRunning(it.db, it.publicKey, it.privateKey) } }
        assertEquals(beforePendingReplay, all.map { wire(it) })
        assertEquals(pendingShares, all.map { it.db.keyShareDao().getGeneration(ceremonyId, it.publicKey, 1)?.secretShare })

        pump(all)
        all.forEach { device ->
            assertEquals(ShareRefreshStage.COMPLETE, device.refresh(refresh.id)?.stage, "device ${device.index}")
            assertEquals(1, device.active().generation, "device ${device.index}")
            assertEquals(listOf(1), device.db.keyShareDao().getGenerations(ceremonyId, device.publicKey).map { it.generation })
            assertEquals(refresh.id, device.db.shareRefreshDao().getConfirmation(ceremonyId, device.publicKey, 0)?.refreshSessionId)
            assertEquals(1, outbox(device).count { it.kind == ShareRefreshEvents.ROUND_1 })
            assertEquals(1, outbox(device).count { it.kind == ShareRefreshEvents.ROUND_2 })
        }
    }

    @Test
    fun `a repair request naming another room's key is refused`() = runBlocking<Unit> {
        val (group, all) = rotatedWithout(2)
        val alice = all[0]
        val carol = all[2]
        val repair = ShareRepairManager.requestRepair(
            carol.db,
            carol.room,
            carol.publicKey,
            carol.privateKey,
            carol.key(),
        )
        val request = outbox(carol).single { it.kind == ShareRepairEvents.REQUEST }
        val wrongChatRoom = ChatRoom(
            id = "f".repeat(64),
            userPublicKey = alice.publicKey,
            subject = "wrong room",
            description = null,
            mlsGroupState = "00",
        )
        alice.db.chatRoomDao().upsert(wrongChatRoom)

        ShareRepairManager.processRepairPayload(
            alice.db,
            LocalChatRoom(chatRoom = wrongChatRoom),
            request.toEvent(),
            alice.publicKey,
            alice.privateKey,
        )

        assertNull(alice.db.shareRepairDao().getSessionById(repair.id, alice.publicKey))
        assertEquals(group.roomId, repair.chatRoomId)
    }

    @Test
    fun `a genuinely new id is enrolled without helper approval`() = runBlocking<Unit> {
        val (group, originals, joining) = enrollNextId()
        val newId = group.members.size
        val share = assertNotNull(joining.active().secretShare)

        assertEquals(joining.active().publicShares!![newId], share.publicKey())
        (originals + joining).forEach { device ->
            assertEquals(
                ShareStanding.LIVE,
                device.active().roster.single { it.participantId == newId }.standing,
                "device ${device.index}",
            )
        }
        originals.forEach { device ->
            val session = assertNotNull(
                device.db.shareRepairDao().getSessionsForKey(ceremonyId, device.publicKey).singleOrNull { it.targetId == newId },
            )
            assertEquals(newId, session.nParticipants)
            assertNull(session.helpApprovedAt)
            assertTrue(!session.approvalRequested)
        }
    }

    @Test
    fun `a previously enrolled id carried stale into a later refresh cannot reuse enrollment approval`() = runBlocking<Unit> {
        val (group, originals, joining) = enrollNextId()
        val everyone = originals + joining
        val newId = group.members.size
        val refresh = propose(originals[0], mapOf(newId to ShareStanding.STALE))
        pump(everyone)
        approveRefreshes(everyone, refresh.id)
        approveSigning(everyone)
        assertEquals(2, joining.active().generation)
        assertEquals(
            ShareStanding.STALE,
            joining.active().roster.single { it.participantId == newId }.standing,
        )

        val forged = ShareRepairManager.requestRepair(
            joining.db,
            joining.room,
            joining.publicKey,
            joining.privateKey,
            joining.key(),
            targetId = newId,
            nParticipants = newId,
        )
        val request = outbox(joining).single {
            it.kind == ShareRepairEvents.REQUEST && ShareRepairEvents.parseSessionId(it.tags) == forged.id
        }
        assertEquals(newId.toString(), ShareRepairEvents.value(request.tags, ShareRepairEvents.N_TAG))
        val helper = originals.first { group.idOf[it.index] in forged.helperIdList() }
        val previous = assertNotNull(ShareGenerations.at(helper.db, helper.key(), 1))
        assertTrue(previous.roster.any { it.participantId == newId })
        val before = wire(helper)

        ShareRepairManager.processRepairPayload(
            helper.db,
            helper.room,
            request.toEvent(),
            helper.publicKey,
            helper.privateKey,
        )

        assertNull(helper.db.shareRepairDao().getSessionById(forged.id, helper.publicKey))
        assertEquals(before, wire(helper))
    }

    @Test
    fun `repair replay through an unrelated room changes nothing for any repair kind`() = runBlocking<Unit> {
        val (group, all) = rotatedWithout(2)
        val target = all[2]
        val repair = ShareRepairManager.requestRepair(
            target.db,
            target.room,
            target.publicKey,
            target.privateKey,
            target.key(),
        )
        pump(all)
        approveRepairs(all, hold = { it.kind == ShareRepairEvents.DONE })
        val known = all.flatMap { outbox(it) }.filter {
            ShareRepairEvents.parseSessionId(it.tags) == repair.id && it.kind in ShareRepairEvents.ALL
        }
        assertEquals(ShareRepairEvents.ALL, known.map { it.kind }.toSet())
        val share = known.single { it.kind == ShareRepairEvents.SHARE }
        val helper = all.first { it.publicKey == ShareRepairEvents.value(share.tags, ShareRepairEvents.TO_TAG) }
        assertEquals(
            ShareRepairStage.COLLECTING,
            helper.db.shareRepairDao().getSessionById(repair.id, helper.publicKey)?.stage,
        )
        val wrongChatRoom = ChatRoom(
            id = "f".repeat(64),
            userPublicKey = helper.publicKey,
            subject = "wrong room",
            description = null,
            mlsGroupState = "00",
        )
        helper.db.chatRoomDao().upsert(wrongChatRoom)
        val wrongRoom = LocalChatRoom(chatRoom = wrongChatRoom)
        val beforeSession = helper.db.shareRepairDao().getSessionById(repair.id, helper.publicKey)
        val beforeMessages = ShareRepairEvents.ALL.flatMap { kind ->
            helper.db.shareRepairDao().getMessagesByKind(repair.id, helper.publicKey, kind)
        }.sortedWith(compareBy({ it.senderPublicKey }, { it.kind }, { it.recipientPublicKey }))
        val beforeRoster = helper.active().roster
        val beforePublicShares = helper.active().publicShares
        val beforeTranscript = helper.db.marmotInnerEventDao().getByKinds(ShareRepairEvents.ALL.toList())
            .filter { ShareRepairEvents.parseSessionId(it.tags) == repair.id }
            .sortedWith(compareBy({ it.id }, { it.kind }))
            .map { "${it.id}:${it.kind}:${it.content}:${it.tags.contentDeepToString()}" }
        val beforeChat = listOf(group.roomId, wrongChatRoom.id).map { roomId ->
            helper.db.chatMessageDao().getChatMessagesByChatRoomId(roomId).map { it.chatMessage }
        }

        listOf(
            ShareRepairEvents.REQUEST,
            ShareRepairEvents.SHARE,
            ShareRepairEvents.SIGMA,
            ShareRepairEvents.DONE,
        ).forEach { kind ->
            known.filter { it.kind == kind }.forEach { replay ->
                ShareRepairManager.processRepairPayload(
                    helper.db,
                    wrongRoom,
                    replay.toEvent(),
                    helper.publicKey,
                    helper.privateKey,
                )
            }
        }

        assertEquals(beforeSession, helper.db.shareRepairDao().getSessionById(repair.id, helper.publicKey))
        val afterMessages = ShareRepairEvents.ALL.flatMap { kind ->
            helper.db.shareRepairDao().getMessagesByKind(repair.id, helper.publicKey, kind)
        }.sortedWith(compareBy({ it.senderPublicKey }, { it.kind }, { it.recipientPublicKey }))
        assertEquals(beforeMessages, afterMessages)
        assertEquals(beforeRoster, helper.active().roster)
        assertEquals(beforePublicShares, helper.active().publicShares)
        val afterTranscript = helper.db.marmotInnerEventDao().getByKinds(ShareRepairEvents.ALL.toList())
            .filter { ShareRepairEvents.parseSessionId(it.tags) == repair.id }
            .sortedWith(compareBy({ it.id }, { it.kind }))
            .map { "${it.id}:${it.kind}:${it.content}:${it.tags.contentDeepToString()}" }
        assertEquals(beforeTranscript, afterTranscript)
        val afterChat = listOf(group.roomId, wrongChatRoom.id).map { roomId ->
            helper.db.chatMessageDao().getChatMessagesByChatRoomId(roomId).map { it.chatMessage }
        }
        assertEquals(beforeChat, afterChat)
    }

    @Test
    fun `an existing last id cannot masquerade as enrollment to bypass helper approval`() = runBlocking<Unit> {
        val (group, all) = rotatedWithout()
        admins(group)
        val targetId = group.members.lastIndex
        val target = all.first { group.idOf[it.index] == targetId }
        val helper = all.first { it.index != target.index }
        val repair = ShareRepairManager.requestRepair(
            target.db,
            target.room,
            target.publicKey,
            target.privateKey,
            target.key(),
            nParticipants = targetId,
        )
        val request = outbox(target).single { it.kind == ShareRepairEvents.REQUEST }

        ShareRepairManager.processRepairPayload(
            helper.db,
            helper.room,
            request.toEvent(),
            helper.publicKey,
            helper.privateKey,
        )

        assertNull(helper.db.shareRepairDao().getSessionById(repair.id, helper.publicKey))
        assertTrue(outbox(helper).none { ShareRepairEvents.parseSessionId(it.tags) == repair.id })
    }

    @Test
    fun `two sequential promotions in one generation enroll without another refresh`() = runBlocking<Unit> {
        val (group, originals, firstJoined) = enrollNextId()
        val afterFirst = originals + firstJoined
        val secondKeyPair = KeyPair()
        val secondJoined = stranger(group, secondKeyPair)
        val secondHost = ChillDkgRitualManager.deriveHostPublicKey(secondKeyPair.privKey!!).value.toHex()
        val secondId = group.members.size + 1

        bindNextId(afterFirst, secondJoined.publicKey, secondHost)
        RoomAdmins.override = { RoomAdmins(group.members.toSet() + firstJoined.publicKey + secondJoined.publicKey, true) }
        PromotionManager.takeHandover(
            secondJoined.db,
            secondJoined.room,
            secondJoined.publicKey,
            secondJoined.privateKey,
            handoverFrom(originals[0], secondJoined.publicKey),
        )
        pump(afterFirst + secondJoined)

        assertEquals(1, secondJoined.active().generation)
        val secondShare = assertNotNull(secondJoined.active().secretShare)
        assertEquals(secondJoined.active().publicShares!![secondId], secondShare.publicKey())
        (afterFirst + secondJoined).forEach { device ->
            assertEquals(
                ShareStanding.LIVE,
                device.active().roster.single { it.participantId == secondId }.standing,
                "device ${device.index}",
            )
        }
        originals.forEach { device ->
            val session = assertNotNull(
                device.db.shareRepairDao().getSessionsForKey(ceremonyId, device.publicKey).singleOrNull { it.targetId == secondId },
            )
            assertEquals(secondId, session.nParticipants)
            assertNull(session.helpApprovedAt)
            assertTrue(!session.approvalRequested)
        }
    }

    @Test
    fun `replayPending ignores a colliding repair request filed in an unrelated room`() = runBlocking<Unit> {
        val (group, all) = rotatedWithout(2)
        val target = all[2]
        val repair = ShareRepairManager.requestRepair(
            target.db,
            target.room,
            target.publicKey,
            target.privateKey,
            target.key(),
        )
        pump(all)

        val helper = all[0]
        val helperSessionBefore = assertNotNull(helper.db.shareRepairDao().getSessionById(repair.id, helper.publicKey))
        assertEquals(ShareRepairStage.COLLECTING, helperSessionBefore.stage)
        val request = outbox(target).single { it.kind == ShareRepairEvents.REQUEST }

        val wrongChatRoom = ChatRoom(
            id = "f".repeat(64),
            userPublicKey = helper.publicKey,
            subject = "wrong room",
            description = null,
            mlsGroupState = "00",
        )
        helper.db.chatRoomDao().upsert(wrongChatRoom)
        helper.db.marmotInnerEventDao().upsert(
            request.copy(
                id = "e1".repeat(32),
                chatRoomId = wrongChatRoom.id,
            ),
        )

        ShareRepairManager.replayPending(helper.db, helper.publicKey, helper.privateKey)

        assertTrue(
            helper.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(wrongChatRoom.id, ShareRepairEvents.ALL.toList())
                .none { it.publicKey == helper.publicKey },
        )
        assertEquals(helperSessionBefore, helper.db.shareRepairDao().getSessionById(repair.id, helper.publicKey))

        approveRepairs(all)
        all.forEach { device ->
            assertEquals(ShareRepairStage.COMPLETE, device.db.shareRepairDao().getSessionById(repair.id, device.publicKey)?.stage)
        }
        assertNotNull(target.active().secretShare)
    }

    @Test
    fun `repairs and replayPending succeed when ceremony ran in a separate room from the derived group`() = runBlocking<Unit> {
        val (group, all) = rotatedWithout(2)
        val ceremonyRoomId = "c0".repeat(32)
        all.forEach { device ->
            device.db.chatRoomDao().upsert(
                ChatRoom(
                    id = ceremonyRoomId,
                    userPublicKey = device.publicKey,
                    subject = "ceremony room",
                    description = null,
                    mlsGroupState = null,
                ),
            )
            device.db.dkgSessionDao().upsert(device.key().copy(chatRoomId = ceremonyRoomId))
        }

        val target = all[2]
        val repair = ShareRepairManager.requestRepair(
            target.db,
            target.room,
            target.publicKey,
            target.privateKey,
            target.key(),
        )
        pump(all)
        all.forEach { device ->
            assertEquals(
                ShareRepairStage.COLLECTING,
                device.db.shareRepairDao().getSessionById(repair.id, device.publicKey)?.stage,
                "device ${device.index}",
            )
        }

        val helper = all[0]
        val ceremonyRoom = LocalChatRoom(chatRoom = assertNotNull(helper.db.chatRoomDao().findChatRoomById(ceremonyRoomId)).chatRoom)
        val request = outbox(target).single { it.kind == ShareRepairEvents.REQUEST }
        val wrongReplay = request.copy(id = "d1".repeat(32), chatRoomId = ceremonyRoomId)
        helper.db.marmotInnerEventDao().upsert(wrongReplay)
        ShareRepairManager.processRepairPayload(helper.db, ceremonyRoom, wrongReplay.toEvent(), helper.publicKey, helper.privateKey)
        ShareRepairManager.replayPending(helper.db, helper.publicKey, helper.privateKey)
        assertTrue(
            helper.db.marmotInnerEventDao()
                .getByChatRoomAndKinds(ceremonyRoomId, ShareRepairEvents.ALL.toList())
                .none { it.publicKey == helper.publicKey },
        )

        approveRepairs(all)
        all.forEach { device ->
            assertEquals(ShareRepairStage.COMPLETE, device.db.shareRepairDao().getSessionById(repair.id, device.publicKey)?.stage)
        }
        assertNotNull(target.active().secretShare)
    }

    @Test
    fun `enrollment refuses helpers and share storage if target is demoted after handover`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val originals = devicesFor(group)
        val refresh = propose(originals[0])
        pump(originals)
        approveRefreshes(originals, refresh.id)
        approveSigning(originals)
        val keyPair = KeyPair()
        val joining = stranger(group, keyPair)
        val host = ChillDkgRitualManager.deriveHostPublicKey(keyPair.privKey!!).value.toHex()
        bindNextId(originals, joining.publicKey, host)
        val newId = group.members.size

        // Target takes the handover and emits REQUEST while still an admin, then is demoted before helpers see REQUEST.
        RoomAdmins.override = { RoomAdmins(group.members.toSet() + joining.publicKey, true) }
        PromotionManager.takeHandover(
            joining.db,
            joining.room,
            joining.publicKey,
            joining.privateKey,
            handoverFrom(originals[0], joining.publicKey),
        )
        assertEquals(1, outbox(joining).count { it.kind == ShareRepairEvents.REQUEST })

        RoomAdmins.override = { RoomAdmins(group.members.toSet(), true) }
        pump(originals + joining)

        originals.forEach { device ->
            assertTrue(device.db.shareRepairDao().getSessionsForKey(ceremonyId, device.publicKey).none { it.targetId == newId })
            assertTrue(outbox(device).none { it.kind in setOf(ShareRepairEvents.SHARE, ShareRepairEvents.SIGMA) })
        }
        assertNull(joining.active().secretShare)
        assertEquals(ShareStanding.STALE, joining.active().roster.single { it.participantId == newId }.standing)
    }

    @Test
    fun `enrollment helper refuses SIGMA release if target is demoted mid-protocol`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val originals = devicesFor(group)
        val refresh = propose(originals[0])
        pump(originals)
        approveRefreshes(originals, refresh.id)
        approveSigning(originals)
        val keyPair = KeyPair()
        val joining = stranger(group, keyPair)
        val host = ChillDkgRitualManager.deriveHostPublicKey(keyPair.privKey!!).value.toHex()
        bindNextId(originals, joining.publicKey, host)
        val newId = group.members.size

        RoomAdmins.override = { RoomAdmins(group.members.toSet() + joining.publicKey, true) }
        PromotionManager.takeHandover(
            joining.db,
            joining.room,
            joining.publicKey,
            joining.privateKey,
            handoverFrom(originals[0], joining.publicKey),
        )
        // Helpers accept REQUEST (and helper 0 emits SHARE), but hold SHARE & SIGMA before helper 1 receives SHARE.
        pump(originals + joining, hold = { it.kind == ShareRepairEvents.SHARE || it.kind == ShareRepairEvents.SIGMA })
        val repairSession = assertNotNull(joining.db.shareRepairDao().getSessionsForKey(ceremonyId, joining.publicKey).singleOrNull { it.targetId == newId })
        val helper1 = originals.first { group.idOf[it.index] == 1 }
        assertEquals(ShareRepairStage.COLLECTING, helper1.db.shareRepairDao().getSessionById(repairSession.id, helper1.publicKey)?.stage)
        assertTrue(outbox(helper1).none { it.kind == ShareRepairEvents.SIGMA })

        // Demote target before helper 1 receives SHARE and computes SIGMA.
        RoomAdmins.override = { RoomAdmins(group.members.toSet(), true) }
        pump(originals)

        assertEquals(ShareRepairStage.FAILED, helper1.db.shareRepairDao().getSessionById(repairSession.id, helper1.publicKey)?.stage)
        assertTrue(outbox(helper1).none { it.kind == ShareRepairEvents.SIGMA })
        assertTrue(outbox(joining).none { it.kind == ShareRepairEvents.DONE })
        assertNull(joining.active().secretShare)
        assertEquals(ShareStanding.STALE, joining.active().roster.single { it.participantId == newId }.standing)
    }

    @Test
    fun `enrollment target refuses to store reconstructed share if demoted before receiving SIGMA`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val originals = devicesFor(group)
        val refresh = propose(originals[0])
        pump(originals)
        approveRefreshes(originals, refresh.id)
        approveSigning(originals)
        val keyPair = KeyPair()
        val joining = stranger(group, keyPair)
        val host = ChillDkgRitualManager.deriveHostPublicKey(keyPair.privKey!!).value.toHex()
        bindNextId(originals, joining.publicKey, host)
        val newId = group.members.size

        RoomAdmins.override = { RoomAdmins(group.members.toSet() + joining.publicKey, true) }
        PromotionManager.takeHandover(
            joining.db,
            joining.room,
            joining.publicKey,
            joining.privateKey,
            handoverFrom(originals[0], joining.publicKey),
        )
        // Helpers finish computing SIGMA while target is still an admin, but hold SIGMA delivery to target.
        pump(originals + joining, hold = { it.kind == ShareRepairEvents.SIGMA })
        val repairSession = assertNotNull(joining.db.shareRepairDao().getSessionsForKey(ceremonyId, joining.publicKey).singleOrNull { it.targetId == newId })
        assertEquals(2, originals.sumOf { outbox(it).count { msg -> msg.kind == ShareRepairEvents.SIGMA } })

        // Demote target before SIGMAs reach the target device.
        RoomAdmins.override = { RoomAdmins(group.members.toSet(), true) }
        pump(originals + joining)

        assertEquals(ShareRepairStage.FAILED, joining.db.shareRepairDao().getSessionById(repairSession.id, joining.publicKey)?.stage)
        assertNull(joining.active().secretShare)
        assertTrue(outbox(joining).none { it.kind == ShareRepairEvents.DONE })
        originals.forEach { device ->
            assertEquals(ShareStanding.STALE, device.active().roster.single { it.participantId == newId }.standing)
        }
        assertEquals(ShareStanding.STALE, joining.active().roster.single { it.participantId == newId }.standing)
    }

    @Test
    fun `enrollment helper refuses durable SHARE and SIGMA if target is demoted after initial admin check`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val originals = devicesFor(group)
        val refresh = propose(originals[0])
        pump(originals)
        approveRefreshes(originals, refresh.id)
        approveSigning(originals)
        val keyPair = KeyPair()
        val joining = stranger(group, keyPair)
        val host = ChillDkgRitualManager.deriveHostPublicKey(keyPair.privKey!!).value.toHex()
        bindNextId(originals, joining.publicKey, host)
        val newId = group.members.size

        RoomAdmins.override = { RoomAdmins(group.members.toSet() + joining.publicKey, true) }
        PromotionManager.takeHandover(
            joining.db,
            joining.room,
            joining.publicKey,
            joining.privateKey,
            handoverFrom(originals[0], joining.publicKey),
        )
        val repairSession = assertNotNull(joining.db.shareRepairDao().getSessionsForKey(ceremonyId, joining.publicKey).singleOrNull { it.targetId == newId })
        val request = outbox(joining).single { it.kind == ShareRepairEvents.REQUEST }
        val helper0 = originals.first { group.idOf[it.index] == 0 }

        var hookFired = 0
        ShareRepairManager.beforeEnrollmentEffectForTest = { sessionId, kind ->
            if (sessionId == repairSession.id && kind == ShareRepairEvents.SHARE) {
                hookFired += 1
                // Simulate demotion landing after advance()'s initial check and secret computation, right before publishing SHARE.
                RoomAdmins.override = { RoomAdmins(group.members.toSet(), true) }
            }
        }
        deliver(request, helper0)

        assertEquals(1, hookFired)
        assertEquals(ShareRepairStage.FAILED, helper0.db.shareRepairDao().getSessionById(repairSession.id, helper0.publicKey)?.stage)
        assertTrue(outbox(helper0).none { it.kind in setOf(ShareRepairEvents.SHARE, ShareRepairEvents.SIGMA) })
        assertNull(joining.active().secretShare)
    }

    @Test
    fun `enrollment target refuses storeShare if demoted after reconstruction and before durable commit`() = runBlocking<Unit> {
        val group = Group(3, 2)
        val originals = devicesFor(group)
        val refresh = propose(originals[0])
        pump(originals)
        approveRefreshes(originals, refresh.id)
        approveSigning(originals)
        val keyPair = KeyPair()
        val joining = stranger(group, keyPair)
        val host = ChillDkgRitualManager.deriveHostPublicKey(keyPair.privKey!!).value.toHex()
        bindNextId(originals, joining.publicKey, host)
        val newId = group.members.size

        RoomAdmins.override = { RoomAdmins(group.members.toSet() + joining.publicKey, true) }
        PromotionManager.takeHandover(
            joining.db,
            joining.room,
            joining.publicKey,
            joining.privateKey,
            handoverFrom(originals[0], joining.publicKey),
        )
        pump(originals + joining, hold = { it.kind == ShareRepairEvents.SIGMA })
        val repairSession = assertNotNull(joining.db.shareRepairDao().getSessionsForKey(ceremonyId, joining.publicKey).singleOrNull { it.targetId == newId })
        assertEquals(2, originals.sumOf { outbox(it).count { msg -> msg.kind == ShareRepairEvents.SIGMA } })

        var hookFired = 0
        ShareRepairManager.beforeEnrollmentEffectForTest = { sessionId, kind ->
            if (sessionId == repairSession.id && kind == ShareRepairEvents.DONE) {
                hookFired += 1
                // Simulate demotion landing after SIGMA verification & share reconstruction, right before storeShare/DONE.
                RoomAdmins.override = { RoomAdmins(group.members.toSet(), true) }
            }
        }
        pump(originals + joining)

        assertEquals(1, hookFired)
        assertEquals(ShareRepairStage.FAILED, joining.db.shareRepairDao().getSessionById(repairSession.id, joining.publicKey)?.stage)
        assertNull(joining.active().secretShare)
        assertTrue(outbox(joining).none { it.kind == ShareRepairEvents.DONE })
        assertEquals(ShareStanding.STALE, joining.active().roster.single { it.participantId == newId }.standing)
    }

    @Test
    fun `replayPending enrollment effect serializes on stateTransitionLock against concurrent demotion`() = runBlocking<Unit> {
        withTimeout(10_000) {
            val group = Group(3, 2)
            val originals = devicesFor(group)
            val refresh = propose(originals[0])
            pump(originals)
            approveRefreshes(originals, refresh.id)
            approveSigning(originals)
            val keyPair = KeyPair()
            val joining = stranger(group, keyPair)
            val host = ChillDkgRitualManager.deriveHostPublicKey(keyPair.privKey!!).value.toHex()
            bindNextId(originals, joining.publicKey, host)
            val newId = group.members.size

            RoomAdmins.override = { RoomAdmins(group.members.toSet() + joining.publicKey, true) }
            PromotionManager.takeHandover(
                joining.db,
                joining.room,
                joining.publicKey,
                joining.privateKey,
                handoverFrom(originals[0], joining.publicKey),
            )
            // Helpers accept REQUEST and helper 0 emits SHARE while helper 1 has not received SHARE yet.
            pump(originals + joining, hold = { it.kind == ShareRepairEvents.SHARE || it.kind == ShareRepairEvents.SIGMA })
            val repairSession = assertNotNull(joining.db.shareRepairDao().getSessionsForKey(ceremonyId, joining.publicKey).singleOrNull { it.targetId == newId })
            val helper0 = originals.first { group.idOf[it.index] == 0 }
            val helper1 = originals.first { group.idOf[it.index] == 1 }
            val request = outbox(joining).single { it.kind == ShareRepairEvents.REQUEST }
            val shareFrom0 = outbox(helper0).single { it.kind == ShareRepairEvents.SHARE }
            helper1.db.marmotInnerEventDao().upsert(request.copy(chatRoomId = helper1.group.roomId))
            helper1.db.marmotInnerEventDao().upsert(shareFrom0.copy(chatRoomId = helper1.group.roomId))

            val reachedEffect = CompletableDeferred<Unit>()
            val lockAcquired = CompletableDeferred<Unit>()
            ShareRepairManager.beforeEnrollmentEffectForTest = { sessionId, kind ->
                if (sessionId == repairSession.id && kind == ShareRepairEvents.SIGMA) {
                    reachedEffect.complete(Unit)
                    lockAcquired.await()
                }
            }

            val replayer = launch {
                ShareRepairManager.replayPending(helper1.db, helper1.publicKey, helper1.privateKey)
            }
            reachedEffect.await()

            helper1.db.marmotEngine.withStateTransition {
                lockAcquired.complete(Unit)
                delay(50)
                // replayPending must still be blocked waiting to acquire withStateTransition before publishing SIGMA.
                assertTrue(replayer.isActive)
                assertTrue(outbox(helper1).none { it.kind == ShareRepairEvents.SIGMA })
                RoomAdmins.override = { RoomAdmins(group.members.toSet(), true) }
            }
            replayer.join()

            assertEquals(ShareRepairStage.FAILED, helper1.db.shareRepairDao().getSessionById(repairSession.id, helper1.publicKey)?.stage)
            assertTrue(outbox(helper1).none { it.kind == ShareRepairEvents.SIGMA })
        }
    }
}
