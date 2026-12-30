package mobi.giza.compose.managers

import androidx.room3.Room
import androidx.room3.useWriterConnection
import com.vitorpamplona.marmot.GroupEventResult
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import mobi.giza.compose.nostr.media.GroupMediaPolicy
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.appComponents.GroupLifecycleV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.groups.isLocalAdmin
import com.vitorpamplona.mls.group.GroupView
import com.vitorpamplona.mls.group.MlsGroupPolicy
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.PendingProposal
import com.vitorpamplona.mls.messages.CommitResult
import com.vitorpamplona.mls.tree.Extension
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import kotlin.test.AfterTest
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.repository.model.GovernanceStatus
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.database.repository.DatabaseChatRepository
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.nostr.frost.PromotionEvents
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.OwnCommitEvent

/**
 * The door a governed room's commits come through. docs/member-admin-promotion.md,
 * R2 and Phase 4a.
 *
 * Dana runs a keyed room whose state says its changes need the group's signature;
 * the app is the other member. The group's key is played by an ordinary key pair
 * whose public half is the room's id -- which is all a FROST signature by the room is,
 * once aggregated -- so these tests are about the door, not about the signing.
 */
class GovernanceGateJvmTest {

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val marmotRepository = DatabaseMarmotRepository(db, CoroutineScope(Dispatchers.Default), keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
    private val chatRepository = DatabaseChatRepository(db, CoroutineScope(Dispatchers.Default))
    private val nostrRepository = DatabaseNostrRepository(db, CoroutineScope(Dispatchers.Default))

    @AfterTest
    fun closeDb() = db.close()

    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()
    private val dana = MarmotStandIn()
    private val roomKey = KeyPair()
    private val roomId = roomKey.pubKey.toHexKey()
    private lateinit var routingId: String

    /** Dana's keyed room, governed from its first epoch, with the app in it. */
    private suspend fun governedRoom(governed: Boolean = true, accountDevices: Boolean = false) {
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        val keyed = MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId)
        routingId = dana.createGroup("keyed", if (governed) GovernanceMarker.describe(keyed, minimumAdmins = 1) else keyed)
        if (accountDevices) {
            dana.commitLocally(routingId) {
                val activation = dana.manager.stageRequireAccountDevices(routingId)
                dana.manager.installState(routingId, activation.pendingState)
                activation.result
            }
        }
        dana.inviteApp(db, marmotRepository, user, routingId, roomId = roomId)
        assertEquals(governed, GovernanceGate.isGoverned(appGroup()))
    }

    private suspend fun appGroup() = db.marmotEngine.groupFor(routingId)!!

    private suspend fun lines(type: String) =
        db.chatMessageDao().getChatMessagesByChatRoomId(roomId).map { it.chatMessage }.filter { it.messageType == type }

    /** Dana's commit making the app an admin, staged and not yet installed on her side. */
    private suspend fun stagedPromotion() =
        dana.manager.stageAppDataUpdate(routingId, AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(dana.hex, userHex)).encode())

    /** Dana links a second leaf to her account through the real own-device envelope. */
    private suspend fun danaAddsDevice(): Int {
        val device = CurrentProfileGroupFactory.createKeyPackage(dana.signer)
        val staged = dana.manager.stageAddMember(routingId, device.keyPackage.toTlsBytes())
        danaSays(
            OwnCommitEvent.KIND,
            commitEvent(staged.result).toJson(),
            OwnCommitEvent.assembleTags(roomId, appGroup().epoch),
        )
        dana.manager.installState(routingId, staged.pendingState)
        return appGroup().members().firstNotNullOfOrNull { (index, leaf) ->
            index.takeIf {
                index != dana.manager.getGroup(routingId)!!.leafIndex &&
                    (leaf.credential as? com.vitorpamplona.mls.tree.Credential.Basic)?.identity?.toHexKey() == dana.hex
            }
        } ?: error("Dana's device leaf was not added")
    }

    /** Keeps Marmot's commit exporter while deliberately bypassing its authorization checks in hostile fixtures. */
    private fun permissiveMarmotPolicy() = object : MlsGroupPolicy by MarmotGroupPolicy {
        override fun authorizeCommit(group: GroupView, proposals: List<PendingProposal>, committerLeafIndex: Int) = Unit

        override fun authorizeProposal(group: GroupView, proposal: PendingProposal) = Unit

        override fun authorizeSelfRemove(group: GroupView) = Unit

        override fun validateResultingState(
            parentExtensions: List<Extension>,
            proposals: List<PendingProposal>,
            committerLeafIndex: Int,
            resulting: GroupView,
        ) = Unit
    }

    private suspend fun commitEvent(result: CommitResult): GroupEvent =
        dana.outbound.buildCommitEvent(routingId, result.framedCommitBytes, result.preCommitExporterSecret).signedEvent

    /** The statement [change] at [epoch], signed by [signer], carrying [commit]. */
    private fun statement(commit: GroupEvent, change: GovernanceChange, epoch: Long, signer: KeyPair = roomKey): Event =
        NostrSignerSync(signer).signNormal<Event>(
            createdAt = 1_700_000_000,
            kind = GovernanceStatementEvent.KIND,
            tags = GovernanceStatementEvent.assembleTags(roomId, epoch, change, proposer = dana.hex),
            content = commit.toJson(),
        )

    /** Dana sends [kind] with [content] into the room as an application message. */
    private suspend fun danaSays(kind: Int, content: String, tags: Array<Array<String>>) {
        val payload = MarmotAppEvent.build(pubKey = dana.hex, kind = kind, content = content, createdAt = 1_700_000_001, tags = tags).encodeToPayload()
        MarmotStandIn.storeInApp(db, user, dana.outbound.buildGroupEventFromBytes(routingId, payload).signedEvent)
    }

    private suspend fun danaCarries(statement: Event) =
        danaSays(GovernanceCarrierEvent.KIND, statement.toJson(), GovernanceCarrierEvent.assembleTags(roomId))

    @Test
    fun `a commit sent bare into a governed room is dropped, and the room says so`() = runBlocking {
        governedRoom()
        val epoch = appGroup().epoch

        val bare = dana.commitLocally(routingId) {
            val staged = stagedPromotion()
            dana.manager.installState(routingId, staged.pendingState)
            staged.result
        }
        MarmotStandIn.storeInApp(db, user, commitEvent(bare))

        assertEquals(epoch, appGroup().epoch, "the unsigned commit was applied")
        assertFalse(appGroup().isLocalAdmin())
        assertEquals(1, lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).size)
    }

    @Test
    fun `a commit inside the group's signature lands, as the very event the proposer built`() = runBlocking {
        governedRoom()
        val epoch = appGroup().epoch
        val staged = stagedPromotion()
        val commit = commitEvent(staged.result)

        danaCarries(statement(commit, GovernanceChange(admins = setOf(dana.hex, userHex)), epoch))
        dana.manager.installState(routingId, staged.pendingState)

        assertEquals(epoch + 1, appGroup().epoch, "the signed commit was not applied")
        assertTrue(appGroup().isLocalAdmin())
        assertNotNull(db.marmotGroupEventDao().getMarmotGroupEventById(commit.id), "applied as some other event than the proposer's")
        assertEquals(listOf("You are now an admin"), lines(ChatMessage.TYPE_ADMIN_ADDED).map { it.content })
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).isEmpty())

        // Carried again by somebody else, or repeated by a relay: not news, and not a refusal.
        danaCarries(statement(commit, GovernanceChange(admins = setOf(dana.hex, userHex)), epoch))
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).isEmpty())
    }

    @Test
    fun `a signature by anyone but the room is refused`() = runBlocking {
        governedRoom()
        val epoch = appGroup().epoch
        val commit = commitEvent(stagedPromotion().result)

        danaCarries(statement(commit, GovernanceChange(admins = setOf(dana.hex, userHex)), epoch, signer = dana.keyPair))

        assertEquals(epoch, appGroup().epoch)
        assertEquals(1, lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).size)
    }

    @Test
    fun `a statement that does not say what its commit does is refused`() = runBlocking {
        governedRoom()
        val epoch = appGroup().epoch
        val commit = commitEvent(stagedPromotion().result)

        // The group signed "Dana stays the only admin"; the commit makes the app one.
        danaCarries(statement(commit, GovernanceChange(admins = setOf(dana.hex)), epoch))

        assertEquals(epoch, appGroup().epoch)
        assertFalse(appGroup().isLocalAdmin())
    }

    @Test
    fun `a statement signed for another epoch is refused`() = runBlocking {
        governedRoom()
        val epoch = appGroup().epoch
        val commit = commitEvent(stagedPromotion().result)

        danaCarries(statement(commit, GovernanceChange(admins = setOf(dana.hex, userHex)), epoch + 1))

        assertEquals(epoch, appGroup().epoch)
    }

    @Test
    fun `a member's own key update needs nobody's signature, and lands in its own envelope`() = runBlocking {
        governedRoom()
        val epoch = appGroup().epoch
        val update = dana.manager.stageCommit(routingId)

        danaSays(OwnCommitEvent.KIND, commitEvent(update.result).toJson(), OwnCommitEvent.assembleTags(roomId, epoch))
        dana.manager.installState(routingId, update.pendingState)

        assertEquals(epoch + 1, appGroup().epoch, "an own key update was not applied")
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).isEmpty())
    }

    @Test
    fun `a change to the room cannot pass as a member's own commit`() = runBlocking {
        governedRoom()
        val epoch = appGroup().epoch

        danaSays(OwnCommitEvent.KIND, commitEvent(stagedPromotion().result).toJson(), OwnCommitEvent.assembleTags(roomId, epoch))

        assertEquals(epoch, appGroup().epoch)
        assertFalse(appGroup().isLocalAdmin())
        assertEquals(1, lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).size)
    }

    @Test
    fun `a keyed room whose state does not say so takes commits as it always did`() = runBlocking {
        governedRoom(governed = false)
        val epoch = appGroup().epoch

        val bare = dana.commitLocally(routingId) {
            val staged = stagedPromotion()
            dana.manager.installState(routingId, staged.pendingState)
            staged.result
        }
        MarmotStandIn.storeInApp(db, user, commitEvent(bare))

        assertEquals(epoch + 1, appGroup().epoch)
        assertEquals(setOf(dana.hex, userHex), appGroup().currentAdminIdentities())
    }

    private val erin = MarmotStandIn()

    private suspend fun room() = db.chatRoomDao().findChatRoomById(roomId)!!

    /** The relay's OK on the newest commit this device put on the wire. */
    private suspend fun okTheLatestCommit(): GroupEvent {
        val event = db.nostrEventDao().getMLSGroupEvents(since = kotlin.time.Instant.fromEpochSeconds(0), limit = 50)
            .filter { it.kind == GroupEvent.KIND }
            .filter { db.marmotCommitResultDao().getMarmotCommitRequestById(it.id) != null }
            .first { db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(it.id)?.status == "pending" }
        nostrRepository.broadcastProcessed(db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(event.id)!!, "published")
        return event.toGroupEvent(userHex)!!
    }

    // --- Phase 5: this device proposes, the group signs, this device publishes ------

    /** The app made an admin beside Dana, inside the group's signature. */
    private suspend fun appIsAdmin() {
        val epoch = appGroup().epoch
        val staged = stagedPromotion()
        danaCarries(statement(commitEvent(staged.result), GovernanceChange(admins = setOf(dana.hex, userHex)), epoch))
        dana.manager.installState(routingId, staged.pendingState)
        assertTrue(appGroup().isLocalAdmin())
    }

    /** The app's change, built and kept as `propose` keeps it, and the group's signature on it. */
    private suspend fun appProposes(propose: (com.vitorpamplona.mls.group.MlsGroup) -> Unit): Pair<mobi.giza.compose.database.model.GovernanceProposal, Event> {
        val prepared = GovernanceManager.prepare(appGroup(), routingId, propose)
        val signed = statement(prepared.commitEvent, prepared.change, prepared.epoch)
        val proposal = GovernanceManager.record(db, room(), userHex, prepared, statementId = signed.id, sessionId = "session-" + signed.id.take(8))
        return proposal to signed
    }

    private fun demoteDana(group: com.vitorpamplona.mls.group.MlsGroup) {
        group.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(userHex)).encode())
    }

    /** The carrier this device put on the wire last, as the room's other members receive it. */
    private suspend fun lastCarrier(): GroupEvent = okTheLatestCommit()

    @Test
    fun `this device proposes, the group signs, and the change lands here and at Dana's alike`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val epoch = appGroup().epoch

        val (proposal, signed) = appProposes(::demoteDana)
        assertEquals(epoch, appGroup().epoch, "the commit was applied before it was signed")

        GovernanceManager.publish(db, proposal, signed)
        assertEquals(epoch, appGroup().epoch, "the commit was applied before a relay accepted it")
        val carrier = lastCarrier()

        assertEquals(epoch + 1, appGroup().epoch)
        assertEquals(setOf(userHex), appGroup().currentAdminIdentities())
        assertTrue(lines(ChatMessage.TYPE_ADMIN_REMOVED).any { it.content == "Dana is no longer an admin" })

        // Dana reads the carrier and applies the commit inside it, as the gate would.
        val carried = assertIs<com.vitorpamplona.marmot.GroupEventResult.ApplicationMessage>(dana.inbound.processGroupEvent(carrier))
        val statement = assertNotNull(GovernanceCarrierEvent.statementOf(Event.fromJson(carried.innerEventJson)))
        assertEquals(signed.id, statement.id)
        dana.inbound.processGroupEvent(assertNotNull(mobi.giza.compose.nostr.frost.GovernanceEvents.innerCommitOf(statement)))
        assertEquals(setOf(userHex), dana.manager.getGroup(routingId)!!.currentAdminIdentities(), "Dana is in another group")

        // The carrier coming back to this device is not news.
        MarmotStandIn.storeInApp(db, user, carrier)
        assertEquals(epoch + 1, appGroup().epoch)
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).isEmpty())
    }

    /** docs/p2p-media-webtorrent.md, D6: the file setting is signed group state, changed as any other is. */
    @Test
    fun `the group signs peer-to-peer files on, and the change lands here and at Dana's alike`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val epoch = appGroup().epoch
        assertFalse(GroupMediaPolicy.allowsPeerToPeerFiles(appGroup().currentGroupState().encryptedMedia))

        val (proposal, signed) = appProposes(GovernanceManager.peerToPeerFiles(allowed = true))
        val statement = assertNotNull(GovernanceStatementEvent.parse(signed))
        assertEquals(setOf(EncryptedMediaPolicyV2.COMPONENT_ID), statement.change.components.keys, "the statement does not name the media policy")
        assertTrue(statement.change.adds.isEmpty() && statement.change.removes.isEmpty() && statement.change.admins == null)
        assertEquals(epoch, appGroup().epoch, "the commit was applied before it was signed")

        GovernanceManager.publish(db, proposal, signed)
        val carrier = lastCarrier()

        assertEquals(epoch + 1, appGroup().epoch)
        assertEquals(GroupMediaPolicy.withPeerToPeerFiles(null, true), appGroup().currentGroupState().encryptedMedia)

        val carried = assertIs<com.vitorpamplona.marmot.GroupEventResult.ApplicationMessage>(dana.inbound.processGroupEvent(carrier))
        val danaStatement = assertNotNull(GovernanceCarrierEvent.statementOf(Event.fromJson(carried.innerEventJson)))
        dana.inbound.processGroupEvent(assertNotNull(mobi.giza.compose.nostr.frost.GovernanceEvents.innerCommitOf(danaStatement)))
        assertEquals(appGroup().currentGroupState().encryptedMedia, dana.manager.getGroup(routingId)!!.currentGroupState().encryptedMedia)
    }

    @Test
    fun `a statement that turns peer-to-peer files on cannot be passed off as a different policy`() = runBlocking<Unit> {
        governedRoom()
        appIsAdmin()
        val prepared = GovernanceManager.prepare(appGroup(), routingId, GovernanceManager.peerToPeerFiles(allowed = true))
        val other = GroupMediaPolicy.withPeerToPeerFiles(null, true).copy(
            defaultBlobEndpoints = listOf(com.vitorpamplona.marmot.appComponents.BlobStoreEndpointV2("blossom-v1", "https://elsewhere.example/")),
        )
        val lying = prepared.change.copy(
            components = mapOf(EncryptedMediaPolicyV2.COMPONENT_ID to com.vitorpamplona.crypto.sha2.sha256(other.encode()).toHexKey()),
        )
        assertFalse(GovernanceStatementEvent.authorises(statement(prepared.commitEvent, prepared.change, prepared.epoch), roomId, prepared.epoch, lying))
    }

    @Test
    fun `a signed change the group moved past is marked stale, and says so`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val (proposal, signed) = appProposes(::demoteDana)

        // Dana's own key update lands first.
        val update = dana.manager.stageCommit(routingId)
        danaSays(OwnCommitEvent.KIND, commitEvent(update.result).toJson(), OwnCommitEvent.assembleTags(roomId, appGroup().epoch))
        dana.manager.installState(routingId, update.pendingState)

        GovernanceManager.publish(db, proposal, signed)

        assertEquals(
            mobi.giza.compose.database.model.GovernanceProposalStage.STALE,
            db.governanceProposalDao().getById(proposal.id)!!.stage,
        )
        assertEquals(1, lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).size)
        assertEquals(setOf(dana.hex, userHex), appGroup().currentAdminIdentities())
    }

    @Test
    fun `a member's device declines to sign a statement that does not say what its commit does`() = runBlocking<Unit> {
        governedRoom()
        val epoch = appGroup().epoch
        val commit = commitEvent(stagedPromotion().result)
        val unsigned = { change: GovernanceChange ->
            Event(
                id = "0".repeat(64), pubKey = roomId, createdAt = 1_700_000_000, kind = GovernanceStatementEvent.KIND,
                tags = GovernanceStatementEvent.assembleTags(roomId, epoch, change, proposer = dana.hex), content = commit.toJson(), sig = "",
            )
        }

        assertEquals(null, GovernanceManager.refusalOf(db, room(), unsigned(GovernanceChange(admins = setOf(dana.hex, userHex)))))
        assertNotNull(GovernanceManager.refusalOf(db, room(), unsigned(GovernanceChange(admins = setOf(dana.hex)))))
    }

    // --- Phase 5b: the room's ordinary changes, governed --------------------------

    /** Erin added by Dana inside the group's signature, joined from the Welcome. */
    private suspend fun erinAddedSigned() {
        MarmotStandIn.seedProfile(db, erin.hex, "Erin")
        erin.makeBundle()
        val epoch = appGroup().epoch
        val staged = dana.manager.stageAddMember(routingId, erin.bundle.keyPackage.toTlsBytes())
        val added = mobi.giza.compose.nostr.frost.AddedMember(erin.hex, erin.bundle.keyPackage.reference().toHex())
        danaCarries(statement(commitEvent(staged.result), GovernanceChange(adds = setOf(added)), epoch))
        dana.manager.installState(routingId, staged.pendingState)
        erin.manager.processWelcome(assertNotNull(staged.result.welcomeBytes), erin.bundle)
        erin.inbound.trackGroup(routingId)
        assertTrue(erin.hex in appGroup().currentMemberIdentities(), "Erin's signed add did not land")
    }

    /** Dana applies the commit inside the carrier this device sent. */
    private suspend fun danaFollows(carrier: GroupEvent) {
        val carried = assertIs<com.vitorpamplona.marmot.GroupEventResult.ApplicationMessage>(dana.inbound.processGroupEvent(carrier))
        val envelope = Event.fromJson(carried.innerEventJson)
        val statement = GovernanceCarrierEvent.statementOf(envelope) ?: envelope
        dana.inbound.processGroupEvent(assertNotNull(mobi.giza.compose.nostr.frost.GovernanceEvents.innerCommitOf(statement)))
    }

    @Test
    fun `a member's leave is committed by an admin's device inside its own envelope`() = runBlocking {
        governedRoom()
        appIsAdmin()
        erinAddedSigned()
        val epoch = appGroup().epoch

        val (framed, exporter) = erin.manager.leaveGroup(routingId)
        val leave = com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal(KeyPair()).sign(
            GroupEvent.build(encryptedContentBase64 = com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption.encrypt(framed, exporter), nostrGroupId = routingId)
        )
        // Every member pools the proposal; the commit only refers to it.
        dana.inbound.processGroupEvent(leave)
        MarmotStandIn.storeInApp(db, user, leave)
        val carrier = okTheLatestCommit()

        assertEquals(epoch + 1, appGroup().epoch)
        assertFalse(erin.hex in appGroup().currentMemberIdentities(), "Erin is still in the tree")
        danaFollows(carrier)
        assertFalse(erin.hex in dana.manager.getGroup(routingId)!!.currentMemberIdentities(), "Dana is in another group")
    }

    @Test
    fun `removing an admin is one signed commit that takes their admin entry with them`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val epoch = appGroup().epoch
        val danaLeaf = appGroup().members().first { (_, leaf) ->
            (leaf.credential as com.vitorpamplona.mls.tree.Credential.Basic).identity.toHexKey() == dana.hex
        }.first

        val prepared = GovernanceManager.prepare(appGroup(), routingId, GovernanceManager.removal(danaLeaf, dana.hex, appGroup().currentAdminIdentities()))
        val signed = statement(prepared.commitEvent, prepared.change, prepared.epoch)
        assertEquals(GovernanceChange(removes = setOf(dana.hex), admins = setOf(userHex)), prepared.change)
        GovernanceManager.publish(db, GovernanceManager.record(db, room(), userHex, prepared, signed.id, "s"), signed)
        okTheLatestCommit()

        assertEquals(epoch + 1, appGroup().epoch, "the removal took more than one commit")
        assertEquals(setOf(userHex), appGroup().currentAdminIdentities())
        assertFalse(dana.hex in appGroup().currentMemberIdentities())
        assertTrue(lines(ChatMessage.TYPE_ADMIN_REMOVED).isEmpty(), "a departure was captioned twice")
    }

    @Test
    fun `an invite signed by the group sends its Welcome once the carrier is accepted`() = runBlocking {
        governedRoom()
        appIsAdmin()
        MarmotStandIn.seedProfile(db, erin.hex, "Erin")
        erin.makeBundle()
        val welcomesBefore = db.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.kind == com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent.KIND }
        val packageRow = mobi.giza.compose.database.model.MarmotKeyPackage(
            id = erin.hex, publicKey = erin.hex,
            tlsEncodedMarmotKeyPackage = erin.bundle.keyPackage.toTlsBytes(), profile = mobi.giza.compose.nostr.MarmotProfile.CURRENT.wireName,
        )
        db.participantDao().upsert(listOf(mobi.giza.compose.database.model.Participant(participantPublicKey = erin.hex, chatRoomId = roomId, relayHint = null)))

        val prepared = GovernanceManager.prepare(appGroup(), routingId, GovernanceManager.addition(packageRow.tlsEncodedMarmotKeyPackage))
        val signed = statement(prepared.commitEvent, prepared.change, prepared.epoch)
        GovernanceManager.publish(db, GovernanceManager.record(db, room(), userHex, prepared, signed.id, "s", peerKeyPackageEventId = packageRow.id), signed)
        assertEquals(welcomesBefore, db.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.kind == com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent.KIND }, "the Welcome went before the commit was accepted")

        okTheLatestCommit()

        assertTrue(erin.hex in appGroup().currentMemberIdentities())
        assertEquals(welcomesBefore + 1, db.giftWrapPayloadDao().getAllGiftWrapUnsigned().count { it.kind == com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent.KIND }, "no Welcome for Erin")
    }

    @Test
    fun `a removal signed by the group, from another member, lands here`() = runBlocking {
        governedRoom()
        erinAddedSigned()
        val epoch = appGroup().epoch
        val erinLeaf = dana.manager.getGroup(routingId)!!.members().first { (_, leaf) ->
            (leaf.credential as com.vitorpamplona.mls.tree.Credential.Basic).identity.toHexKey() == erin.hex
        }.first

        val staged = dana.manager.stageRemoveMember(routingId, erinLeaf)
        danaCarries(statement(commitEvent(staged.result), GovernanceChange(removes = setOf(erin.hex)), epoch))

        assertEquals(epoch + 1, appGroup().epoch, "a signed removal was refused at the door")
        assertFalse(erin.hex in appGroup().currentMemberIdentities())
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).isEmpty())
    }

    // --- Phase 9: demotion and removal in a keyed room, then a rotation ------------

    @Test
    fun `in a governed keyed room an admin is offered demoting another, and stepping down`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val actions = AdminGovernance.memberActions(appGroup(), userHex, floor = 1)
        assertTrue(mobi.giza.compose.repository.model.MemberAction.REMOVE_AS_ADMIN in actions[dana.hex].orEmpty())
        assertTrue(mobi.giza.compose.repository.model.MemberAction.STEP_DOWN in actions[userHex].orEmpty(), "an admin's own row offered no step-down")
        val atTheFloor = AdminGovernance.memberActions(appGroup(), userHex, floor = 2)
        assertFalse(mobi.giza.compose.repository.model.MemberAction.REMOVE_AS_ADMIN in atTheFloor[dana.hex].orEmpty(), "the floor was ignored")
        assertFalse(mobi.giza.compose.repository.model.MemberAction.STEP_DOWN in atTheFloor[userHex].orEmpty(), "the floor was ignored for a step-down")
    }

    @Test
    fun `a step-down is proposed by the admin in the lowest leaf, never the one stepping down`() = runBlocking {
        governedRoom()
        appIsAdmin()
        // Dana made the room and holds leaf 0; the app holds leaf 1.
        assertEquals(dana.hex, AdminGovernance.stepDownProposer(appGroup(), userHex))
        assertEquals(userHex, AdminGovernance.stepDownProposer(appGroup(), dana.hex))
    }

    @Test
    fun `stepping down from a keyed room asks the other admins, and commits nothing`() = runBlocking {
        governedRoom()
        appIsAdmin()

        PromotionManager.requestStepDown(db, room(), userHex)

        val requests = db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.STEP_DOWN))
        assertEquals(listOf(userHex), requests.map { it.publicKey })
        assertTrue(db.marmotPublishObligationDao().getAll().isEmpty(), "a commit went out")
        assertTrue(db.governanceProposalDao().getAll().isEmpty(), "the one stepping down proposed it")
        assertTrue(userHex in appGroup().currentAdminIdentities())
        // Not this device's to take up: Dana's is the one that proposes it.
        assertEquals(0, PromotionManager.followStepDowns(db, userHex))
        assertEquals(1, db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.STEP_DOWN)).size)
    }

    @Test
    fun `the admin whose it is to propose a step-down takes the request up`() = runBlocking {
        governedRoom()
        appIsAdmin()
        danaSays(PromotionEvents.STEP_DOWN, "", PromotionEvents.stepDownTags(roomId))

        // Dana's request reaches `demote` on this device, which is the one to
        // propose it. This room has two admins under a floor of two, so the
        // demotion is refused there and the room says why; the request is used.
        assertEquals(0, PromotionManager.followStepDowns(db, userHex))
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).any { "as they asked" in it.content && "at least 2 admins" in it.content })
        assertTrue(db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.STEP_DOWN)).isEmpty(), "the request was kept")
    }

    @Test
    fun `a request from someone who is no longer an admin is dropped`() = runBlocking {
        governedRoom()
        // A request the app sent while it was an admin, filed after it stopped being one.
        db.marmotInnerEventDao().upsert(
            mobi.giza.compose.database.model.MarmotInnerEvent(
                id = "ab".repeat(32), publicKey = userHex, kind = PromotionEvents.STEP_DOWN,
                createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_000),
                tags = PromotionEvents.stepDownTags(roomId), content = "", chatRoomId = roomId,
            )
        )

        PromotionManager.followStepDowns(db, dana.hex)

        assertTrue(db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.STEP_DOWN)).isEmpty())
    }

    @Test
    fun `a signed demotion that lands owes a rotation without the member, and asks for one`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val prepared = GovernanceManager.prepare(appGroup(), routingId, ::demoteDana)
        val signed = statement(prepared.commitEvent, prepared.change, prepared.epoch)
        val proposal = GovernanceManager.record(db, room(), userHex, prepared, signed.id, "s", thenRotateWithout = dana.hex)

        GovernanceManager.publish(db, proposal, signed)
        assertTrue(GovernanceFollowThrough.rotationsOwed(db).isEmpty(), "a rotation was owed before the change landed")
        okTheLatestCommit()

        assertEquals(mobi.giza.compose.database.model.GovernanceProposalStage.APPLIED, db.governanceProposalDao().getById(proposal.id)!!.stage)
        assertEquals(listOf(proposal.id), GovernanceFollowThrough.rotationsOwed(db).map { it.id })

        // This room has no ceremony behind it, so the rotation cannot start: the
        // room says so, and the change is not asked about again.
        GovernanceFollowThrough.pass(db, user)
        assertEquals(mobi.giza.compose.database.model.GovernanceProposalStage.DONE, db.governanceProposalDao().getById(proposal.id)!!.stage)
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).any { "Shares section" in it.content })
        assertTrue(GovernanceFollowThrough.rotationsOwed(db).isEmpty())
    }

    /**
     * Another profile signed in on the phone runs the same pass over the same table. The change
     * is the room holder's, so it waits for that profile: rotating as the wrong one would fail
     * and mark it done, and the rotation would never be asked for again
     * (docs/two-profiles-in-one-group.md).
     */
    @Test
    fun `another profile's pass leaves a rotation owed to the room's own profile`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val prepared = GovernanceManager.prepare(appGroup(), routingId, ::demoteDana)
        val signed = statement(prepared.commitEvent, prepared.change, prepared.epoch)
        val proposal = GovernanceManager.record(db, room(), userHex, prepared, signed.id, "s", thenRotateWithout = dana.hex)
        GovernanceManager.publish(db, proposal, signed)
        okTheLatestCommit()

        GovernanceFollowThrough.pass(db, KeyPair())
        assertEquals(mobi.giza.compose.database.model.GovernanceProposalStage.APPLIED, db.governanceProposalDao().getById(proposal.id)!!.stage)
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).isEmpty(), "nothing is said in a room that is not theirs")

        GovernanceFollowThrough.pass(db, user)
        assertEquals(mobi.giza.compose.database.model.GovernanceProposalStage.DONE, db.governanceProposalDao().getById(proposal.id)!!.stage)
    }

    @Test
    fun `a demotion that landed while nobody watched still owes its rotation`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val prepared = GovernanceManager.prepare(appGroup(), routingId, ::demoteDana)
        val signed = statement(prepared.commitEvent, prepared.change, prepared.epoch)
        val proposal = GovernanceManager.record(db, room(), userHex, prepared, signed.id, "s", thenRotateWithout = dana.hex)
        GovernanceManager.publish(db, proposal, signed)
        okTheLatestCommit()
        // A restart between the OK and the row being marked.
        db.governanceProposalDao().upsert(db.governanceProposalDao().getById(proposal.id)!!.copy(stage = mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED))

        assertEquals(listOf(proposal.id), GovernanceFollowThrough.rotationsOwed(db).map { it.id })
    }

    // --- docs/admin-change-rotation.md --------------------------------------------

    private val ceremonyId = "c".repeat(64)

    /**
     * The room's key as this device holds it after its ceremony: [holders] dealt a
     * share each by a trusted dealer, in host-key order, [t] of them to sign, and a
     * key state naming it. Enough for the rules that read the key -- what this
     * device holds, the floor, a rotation -- without a ceremony or a signature.
     */
    private suspend fun roomKeyHeldBy(holders: List<String>, t: Int = 2) {
        // This device's own as a ceremony derives it, so a rotation it proposes can deal.
        val hosts = holders.map { holder ->
            if (holder == userHex) ChillDkgRitualManager.deriveHostPublicKey(user.privKey!!).value.toHex()
            else "02" + KeyPair().pubKey.toHexKey()
        }
        val ids = hosts.map { host -> hosts.sorted().indexOf(host) }
        val material = fr.acinq.bitcoin.crypto.frost.Frost.trustedDealerKeygen(
            fr.acinq.bitcoin.PrivateKey(fr.acinq.bitcoin.ByteVector32("ab".repeat(32))), holders.size, t,
        )
        val me = holders.indexOf(userHex)
        db.dkgSessionDao().upsert(
            mobi.giza.compose.database.model.DkgSession(
                id = ceremonyId, chatRoomId = roomId, coordinatorPublicKey = holders.first(), userPublicKey = userHex,
                threshold = t, participantCount = holders.size, stage = mobi.giza.compose.database.model.types.DkgRitualStage.COMPLETE,
                hostPublicKey = hosts[me], round1Random = "1".repeat(64), round2AuxRandom = "2".repeat(64),
                thresholdPublicKey = material.thresholdPublicKey.value.toHex(),
                secretShare = material.secretShares[ids[me]].value.toHex(),
                publicShares = material.publicShares.joinToString(",") { it.value.toHex() },
            )
        )
        holders.forEachIndexed { i, holder ->
            db.dkgSessionDao().upsert(
                mobi.giza.compose.database.model.DkgParticipantMessage(
                    sessionId = ceremonyId, userPublicKey = userHex, participantPublicKey = holder,
                    kind = mobi.giza.compose.nostr.dkg.DkgRitualEvents.HOST_KEY, payload = hosts[i],
                )
            )
        }
        db.groupKeyStateDao().upsert(
            mobi.giza.compose.database.model.GroupKeyState(
                chatRoomId = roomId, dkgSessionId = ceremonyId, thresholdPublicKey = material.thresholdPublicKey.value.toHex(),
                derivationPath = SharedKeyDerivation.formatPath(SharedKeyDerivation.MARMOT_ADMIN_GROUP_PATH),
                announcedBy = roomId, announcedAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_000),
            )
        )
    }

    /** A rotation of the room's key, proposed by Dana and still dealing. */
    private suspend fun rotationRunning(): mobi.giza.compose.database.model.ShareRefreshSession =
        mobi.giza.compose.database.model.ShareRefreshSession(
            id = "r".repeat(64), chatRoomId = roomId, dkgSessionId = ceremonyId, coordinatorPublicKey = dana.hex,
            userPublicKey = userHex, baseGeneration = 0, recipientIds = "0,1",
            round1Random = "3".repeat(64), auxRandom = "4".repeat(64),
        ).also { db.shareRefreshDao().upsert(it) }

    /**
     * Phase 6: the first promotion in a keyed room starts the rotation the
     * ceremony's generation needs, instead of sending the admin to rotate by hand.
     * Without the key to propose it with, it is refused as before.
     */
    @Test
    fun `making someone an admin at the ceremony's generation rotates the shares first`() = runBlocking {
        governedRoom()
        appIsAdmin()
        erinAddedSigned()
        roomKeyHeldBy(listOf(dana.hex, userHex))
        val refused = assertFailsWith<IllegalStateException> { PromotionManager.offer(db, room(), userHex, erin.hex) }
        assertTrue("Rotate the group's shares once" in refused.message.orEmpty(), refused.message)
        assertTrue(db.shareRefreshDao().getSessionsForKey(ceremonyId, userHex).isEmpty())

        PromotionManager.offer(db, room(), userHex, erin.hex, user.privKey!!)
        val rotation = db.shareRefreshDao().getSessionsForKey(ceremonyId, userHex).single()
        assertEquals(0, rotation.baseGeneration)
        assertEquals(emptyMap(), rotation.withheldStandings(), "the rotation before a promotion left someone out")
        assertEquals(listOf(erin.hex), db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.OFFER))
            .map { PromotionEvents.value(it.tags, PromotionEvents.TARGET_TAG) })

        // Another offer meanwhile waits on that rotation like any other change.
        assertEquals(
            AdminGovernance.ROTATION_PENDING_REFUSAL,
            assertFailsWith<IllegalStateException> { PromotionManager.offer(db, room(), userHex, erin.hex, user.privKey!!) }.message,
        )
    }

    /** Phase 6: an accepted first promotion waits for its rotation, and ends out loud, once, if the rotation does not finish. */
    @Test
    fun `an accepted first promotion waits for its rotation, and ends if the rotation is abandoned`() = runBlocking {
        governedRoom()
        appIsAdmin()
        erinAddedSigned()
        roomKeyHeldBy(listOf(dana.hex, userHex))
        PromotionManager.offer(db, room(), userHex, erin.hex, user.privKey!!)
        val offer = db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.OFFER)).single()
        assertFalse(PromotionManager.readyToPropose(db, room(), userHex, offer), "proposed while its rotation ran")
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).isEmpty())

        val rotation = db.shareRefreshDao().getSessionsForKey(ceremonyId, userHex).single()
        ShareRefreshManager.abandon(db, room(), rotation.id, userHex)
        assertFalse(PromotionManager.readyToPropose(db, room(), userHex, offer))
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).single().content.startsWith("Couldn't make Erin an admin"))
        assertTrue(db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.OFFER)).isEmpty(), "the offer stayed")
        assertTrue(PromotionManager.acceptedOffers(db, userHex).isEmpty())
    }

    /** H5: a step-down request that arrives during a rotation waits for it, and is taken up after. */
    @Test
    fun `a step-down request waits through a rotation and is taken up once it ends`() = runBlocking {
        governedRoom()
        appIsAdmin()
        roomKeyHeldBy(listOf(dana.hex, userHex))
        val rotation = rotationRunning()
        danaSays(PromotionEvents.STEP_DOWN, "", PromotionEvents.stepDownTags(roomId))
        assertEquals(0, PromotionManager.followStepDowns(db, userHex))
        assertEquals(1, db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.STEP_DOWN)).size, "the request was used up")
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).isEmpty())

        // The rotation ends; the next pass takes the request up. This room is at its
        // floor, so the demotion is refused there, out loud, and the request is used.
        db.shareRefreshDao().upsert(rotation.copy(stage = mobi.giza.compose.database.model.types.ShareRefreshStage.FAILED))
        PromotionManager.followStepDowns(db, userHex)
        assertTrue(db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.STEP_DOWN)).isEmpty())
        assertTrue(lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).any { "as they asked" in it.content })
    }

    /** H1, from the admin side: a demotion is not proposed while the shares are being rotated. */
    @Test
    fun `a demotion proposed while the shares are being rotated is refused, and nothing is signed`() = runBlocking {
        governedRoom()
        appIsAdmin()
        roomKeyHeldBy(listOf(dana.hex, userHex))
        rotationRunning()

        val refused = assertFailsWith<IllegalStateException> {
            GovernanceManager.propose(db, room(), userHex, thenRotateWithout = dana.hex, propose = ::demoteDana)
        }
        assertEquals(AdminGovernance.ROTATION_PENDING_REFUSAL, refused.message)
        assertTrue(db.governanceProposalDao().getAll().isEmpty())
        assertTrue(db.frostSigningSessionDao().getSessionsForChatRoom(roomId, userHex).isEmpty(), "a signature was asked for")
    }

    @Test
    fun `nobody is offered admin, and nobody asks to step down, while the shares are being rotated`() = runBlocking {
        governedRoom()
        appIsAdmin()
        erinAddedSigned()
        roomKeyHeldBy(listOf(dana.hex, userHex))
        rotationRunning()
        assertEquals(AdminGovernance.ROTATION_PENDING_REFUSAL, assertFailsWith<IllegalStateException> { PromotionManager.offer(db, room(), userHex, erin.hex) }.message)
        assertEquals(AdminGovernance.ROTATION_PENDING_REFUSAL, assertFailsWith<IllegalStateException> { PromotionManager.requestStepDown(db, room(), userHex) }.message)
        assertTrue(db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(PromotionEvents.OFFER, PromotionEvents.STEP_DOWN)).isEmpty())

        // The member rows say why, with the share holders' removal held and nobody else's.
        val options = chatRepository.memberActionOptions(room())
        val rotating = options.getValue(dana.hex).first { it.action == mobi.giza.compose.repository.model.MemberAction.REMOVE_AS_ADMIN }.blockers
        assertTrue(rotating.any { it is mobi.giza.compose.repository.model.MemberActionBlocker.RotationPending }, rotating.toString())
        val erinRemoval = options.getValue(erin.hex).first { it.action == mobi.giza.compose.repository.model.MemberAction.REMOVE_FROM_GROUP }.blockers
        assertTrue(erinRemoval.none { it is mobi.giza.compose.repository.model.MemberActionBlocker.RotationPending }, erinRemoval.toString())
    }

    /** A6: only a change that moves who holds a share waits on a rotation. */
    @Test
    fun `inviting or removing a member with no share does not touch the shares`() {
        val holders = setOf(dana.hex, userHex)
        assertFalse(AdminGovernance.touchesShares(GovernanceChange(removes = setOf(erin.hex)), holders))
        assertFalse(AdminGovernance.touchesShares(GovernanceChange(adds = setOf(mobi.giza.compose.nostr.frost.AddedMember(erin.hex, "r"))), holders))
        assertTrue(AdminGovernance.touchesShares(GovernanceChange(removes = setOf(dana.hex)), holders))
        assertTrue(AdminGovernance.touchesShares(GovernanceChange(admins = setOf(userHex)), holders))
    }

    @Test
    fun `a bare arrival does not block the same commit arriving later inside the group's signature`() = runBlocking {
        governedRoom()
        val epoch = appGroup().epoch
        val staged = stagedPromotion()
        val commit = commitEvent(staged.result)

        // 1. Bare copy arrives first: dropped with TYPE_CHANGE_NOT_APPLIED, leaving a
        // MarmotGroupEvent row behind for deduping repeated warnings.
        MarmotStandIn.storeInApp(db, user, commit)
        assertEquals(epoch, appGroup().epoch)
        assertFalse(appGroup().isLocalAdmin())
        assertEquals(1, lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).size)
        assertNotNull(db.marmotGroupEventDao().getMarmotGroupEventById(commit.id))

        // 2. The legitimate group-signed envelope carrying the very same commit arrives
        // later: it must still be admitted, advancing the epoch and replacing the refusal line.
        danaCarries(statement(commit, GovernanceChange(admins = setOf(dana.hex, userHex)), epoch))
        dana.manager.installState(routingId, staged.pendingState)

        assertEquals(epoch + 1, appGroup().epoch)
        assertTrue(appGroup().isLocalAdmin())
        assertEquals(0, lines(ChatMessage.TYPE_CHANGE_NOT_APPLIED).size)
        assertEquals(1, lines("processedCommit").size)
    }

    @Test
    fun `reindex replays an already-decrypted governance carrier whose commit was blocked by a prior bare arrival`() = runBlocking {
        governedRoom()
        val epoch = appGroup().epoch
        val staged = stagedPromotion()
        val commit = commitEvent(staged.result)
        val signedStatement = statement(commit, GovernanceChange(admins = setOf(dana.hex, userHex)), epoch)

        // 1. Bare commit arrived first and was dropped as changeNotApplied.
        MarmotStandIn.storeInApp(db, user, commit)
        assertEquals(epoch, appGroup().epoch)

        // 2. Simulate the carrier already having been decrypted into MarmotInnerEvent
        // before the fix (MLS ratchet already consumed), while a subsequent epoch+1 chat
        // message arrived and failed outer decryption.
        val carrierPayload = MarmotAppEvent.build(
            pubKey = dana.hex,
            kind = GovernanceCarrierEvent.KIND,
            content = signedStatement.toJson(),
            createdAt = 1_700_000_001,
            tags = GovernanceCarrierEvent.assembleTags(roomId),
        )
        val carrierEvent = dana.outbound.buildGroupEventFromBytes(routingId, carrierPayload.encodeToPayload()).signedEvent
        db.nostrEventDao().upsert(
            mobi.giza.compose.database.model.NostrEvent(
                id = carrierEvent.id,
                createdAt = kotlin.time.Instant.fromEpochSeconds(carrierEvent.createdAt),
                content = carrierEvent.content,
                sig = carrierEvent.sig,
                tags = carrierEvent.tags,
                kind = carrierEvent.kind,
                pubKey = carrierEvent.pubKey,
            )
        )
        db.marmotGroupEventDao().upsert(
            mobi.giza.compose.database.model.MarmotGroupEvent(
                id = carrierEvent.id,
                userPublicKey = userHex,
                publicKey = carrierEvent.pubKey,
                chatRoomId = roomId,
                signature = carrierEvent.sig,
                encryptedContent = carrierEvent.encryptedContent(),
                expiresAt = null,
            )
        )
        db.marmotInnerEventDao().upsert(
            mobi.giza.compose.database.model.MarmotInnerEvent(
                id = carrierPayload.id,
                publicKey = dana.hex,
                chatRoomId = roomId,
                kind = GovernanceCarrierEvent.KIND,
                tags = GovernanceCarrierEvent.assembleTags(roomId),
                content = signedStatement.toJson(),
                marmotGroupEventId = carrierEvent.id,
            )
        )

        // Advance Dana to epoch+1 and send a chat message that the app cannot decrypt yet.
        dana.manager.installState(routingId, staged.pendingState)
        val postCommitPayload = MarmotAppEvent.build(
            pubKey = dana.hex,
            kind = 9,
            content = "hello from epoch ${epoch + 1}",
            createdAt = 1_700_000_002,
            tags = emptyArray(),
        ).encodeToPayload()
        val postCommitMsg = dana.outbound.buildGroupEventFromBytes(routingId, postCommitPayload).signedEvent
        MarmotStandIn.storeInApp(db, user, postCommitMsg)
        assertEquals(1, lines(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER).size)

        // 3. Reindex replays the stored governance carrier, advances the epoch, and
        // immediately decrypts the epoch+1 chat message in the sweep.
        val report = db.nostrDao().reindexMarmotGroupEvents(roomId, user)
        assertEquals(epoch + 1, appGroup().epoch)
        assertTrue(appGroup().isLocalAdmin())
        assertTrue(report.recovered >= 1, "expected post-commit message to recover: $report")
        assertTrue(lines("message").any { it.content == "hello from epoch ${epoch + 1}" })
    }

    // --- H2 & M2: admin self-removal, floor boundary, re-invitation, and non-member admin guards ---

    /**
     * Sets up a governed room with [minimumAdmins], adding [extraPeers] and setting [initialAdmins]
     * in a single signed founding commit so the post-commit admin set already meets [minimumAdmins].
     */
    private suspend fun governedRoomWithFloor(
        minimumAdmins: Int,
        initialAdmins: List<String>,
        vararg extraPeers: Pair<MarmotStandIn, String>,
    ) {
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        val keyed = MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId)
        routingId = dana.createGroup("keyed", GovernanceMarker.describe(keyed, minimumAdmins = minimumAdmins))
        dana.inviteApp(db, marmotRepository, user, routingId, roomId = roomId)
        extraPeers.forEach { (peer, label) ->
            MarmotStandIn.seedProfile(db, peer.hex, label)
            peer.makeBundle()
        }
        val epoch = appGroup().epoch
        val prepared = GovernanceManager.prepare(dana.manager.getGroup(routingId)!!, routingId) { copy ->
            extraPeers.forEach { (peer, _) -> copy.proposeAdd(peer.bundle.keyPackage.toTlsBytes()) }
            copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(initialAdmins).encode())
        }
        danaCarries(statement(prepared.commitEvent, prepared.change, epoch))
        dana.manager.installState(routingId, prepared.staged.pendingState)
        val welcomeBytes = assertNotNull(prepared.staged.result.welcomeBytes)
        extraPeers.forEach { (peer, _) ->
            peer.manager.processWelcome(welcomeBytes, peer.bundle)
            peer.inbound.trackGroup(routingId)
        }
    }

    @Test
    fun `H2 - direct and folded admin self-remove are rejected, preserving the 3-admin floor and preventing silent restoration`() = runBlocking {
        val frank = MarmotStandIn()
        governedRoomWithFloor(
            minimumAdmins = 3,
            initialAdmins = listOf(dana.hex, userHex, erin.hex),
            erin to "Erin",
            frank to "Frank",
        )
        assertEquals(setOf(dana.hex, userHex, erin.hex), appGroup().currentAdminIdentities())

        // Craft an active-admin SelfRemove from Erin using a permissive policy (simulating a
        // modified peer that bypasses client-side authorizeSelfRemove).
        val rogueErin = com.vitorpamplona.mls.group.MlsGroup.restore(
            erin.manager.getGroup(routingId)!!.saveState(),
            permissiveMarmotPolicy(),
        )
        val (erinSelfRemoveBytes, _) = rogueErin.buildSelfRemoveProposalMessage()
        val erinExporter = rogueErin.exporterSecret()
        val erinSelfRemoveEvent = com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal(KeyPair()).sign(
            GroupEvent.build(
                encryptedContentBase64 = com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption.encrypt(
                    erinSelfRemoveBytes,
                    erinExporter,
                ),
                nostrGroupId = routingId,
            )
        )
        // Current marmot-kmp rejects the admin SelfRemove on arrival. Only a
        // deliberately permissive clone may hold it for the independent gate test.
        assertIs<GroupEventResult.Error>(dana.inbound.processGroupEvent(erinSelfRemoveEvent))
        assertIs<GroupEventResult.Error>(db.marmotEngine.inbound.processGroupEvent(erinSelfRemoveEvent))
        val hostileState = com.vitorpamplona.mls.group.MlsGroup.restore(
            dana.manager.getGroup(routingId)!!.saveState(),
            permissiveMarmotPolicy(),
        ).apply {
            processMessage(erinSelfRemoveBytes)
        }.saveState()
        val hostileAppGroup = com.vitorpamplona.mls.group.MlsGroup.restore(hostileState, MarmotGroupPolicy)

        val epoch = appGroup().epoch

        val filtered = dana.manager.stageCommit(routingId)
        assertFalse(
            erin.hex in GovernanceGate.commitMembershipDelta(filtered.priorState, filtered.result.framedCommitBytes),
            "the strict upstream stager carried the admin SelfRemove into a commit",
        )

        // Build the same hostile commits through the permissive state to exercise Giza's
        // independent governance gate rather than stopping at the upstream filter.
        val directCommit = com.vitorpamplona.mls.group.MlsGroup.restore(hostileState, permissiveMarmotPolicy()).commit()
        val directCommitEvent = commitEvent(directCommit)
        assertTrue(
            erin.hex in GovernanceGate.commitMembershipDelta(hostileState, directCommit.framedCommitBytes),
            "the hostile fixture lost Erin's SelfRemove before reaching the governance gate",
        )
        val ownEnvelope = Event(
            id = "1".repeat(64),
            pubKey = dana.hex,
            createdAt = 1_700_000_005,
            kind = OwnCommitEvent.KIND,
            tags = OwnCommitEvent.assembleTags(roomId, epoch),
            content = directCommitEvent.toJson(),
            sig = "",
        )
        assertTrue(GovernanceGate.admit(hostileAppGroup, roomId, ownEnvelope).isFailure, "active-admin SelfRemove was admitted in OwnCommitEvent")

        // 2. Folded into a signed GovernanceStatementEvent omitting Erin's removal MUST be rejected.
        val frankLeaf = dana.manager.getGroup(routingId)!!.members().first { (_, leaf) ->
            (leaf.credential as com.vitorpamplona.mls.tree.Credential.Basic).identity.toHexKey() == frank.hex
        }.first
        val foldedCommit = com.vitorpamplona.mls.group.MlsGroup.restore(hostileState, permissiveMarmotPolicy()).apply {
            proposeRemove(frankLeaf)
        }.commit()
        val foldedCommitEvent = commitEvent(foldedCommit)
        val omittingStatement = statement(foldedCommitEvent, GovernanceChange(removes = setOf(frank.hex)), epoch)
        assertTrue(
            GovernanceGate.admit(hostileAppGroup, roomId, omittingStatement).isFailure,
            "folded active-admin SelfRemove omitted from GovernanceChange was admitted",
        )

        // 3. Even when Erin is named in removes, failing to update AdminPolicyV1 (leaving a stale admin) or dropping below floor=3 is rejected.
        val staleAdminStatement = statement(foldedCommitEvent, GovernanceChange(removes = setOf(frank.hex, erin.hex)), epoch)
        assertTrue(
            GovernanceGate.admit(hostileAppGroup, roomId, staleAdminStatement).isFailure,
            "commit leaving departed admin in AdminPolicyV1 was admitted",
        )
        assertEquals(epoch, appGroup().epoch)
        assertEquals(setOf(dana.hex, userHex, erin.hex), appGroup().currentAdminIdentities())
    }

    @Test
    fun `H2 - 4-admin room allows removing one admin down to floor 3, and re-inviting them does not restore admin status`() = runBlocking {
        val frank = MarmotStandIn()
        governedRoomWithFloor(
            minimumAdmins = 3,
            initialAdmins = listOf(dana.hex, userHex, erin.hex, frank.hex),
            erin to "Erin",
            frank to "Frank",
        )
        assertEquals(4, appGroup().currentAdminIdentities().size)

        // Properly remove Erin AND update AdminPolicyV1 (4 -> 3 admins, meets floor=3).
        val erinLeaf = dana.manager.getGroup(routingId)!!.members().first { (_, leaf) ->
            (leaf.credential as com.vitorpamplona.mls.tree.Credential.Basic).identity.toHexKey() == erin.hex
        }.first
        val epoch1 = appGroup().epoch
        val prepared = GovernanceManager.prepare(
            dana.manager.getGroup(routingId)!!,
            routingId,
            GovernanceManager.removal(erinLeaf, erin.hex, dana.manager.getGroup(routingId)!!.currentAdminIdentities()),
        )
        danaCarries(statement(prepared.commitEvent, prepared.change, epoch1))
        dana.manager.installState(routingId, prepared.staged.pendingState)
        assertEquals(epoch1 + 1, appGroup().epoch)
        assertEquals(setOf(dana.hex, userHex, frank.hex), appGroup().currentAdminIdentities())
        assertFalse(erin.hex in appGroup().currentMemberIdentities())

        // Removing another admin now (3 -> 2) violates floor=3 and is refused at the gate.
        val frankLeaf = dana.manager.getGroup(routingId)!!.members().first { (_, leaf) ->
            (leaf.credential as com.vitorpamplona.mls.tree.Credential.Basic).identity.toHexKey() == frank.hex
        }.first
        val belowFloor = GovernanceManager.prepare(
            dana.manager.getGroup(routingId)!!,
            routingId,
            GovernanceManager.removal(frankLeaf, frank.hex, dana.manager.getGroup(routingId)!!.currentAdminIdentities()),
        )
        assertTrue(
            GovernanceGate.admit(appGroup(), roomId, statement(belowFloor.commitEvent, belowFloor.change, appGroup().epoch)).isFailure,
            "commit reducing active admins below floor=3 was admitted",
        )

        // Re-inviting Erin adds them back as a regular member, NOT an admin.
        erin.makeBundle()
        val epoch2 = appGroup().epoch
        val reinvite = dana.manager.stageAddMember(routingId, erin.bundle.keyPackage.toTlsBytes())
        val added = mobi.giza.compose.nostr.frost.AddedMember(erin.hex, erin.bundle.keyPackage.reference().toHex())
        danaCarries(statement(commitEvent(reinvite.result), GovernanceChange(adds = setOf(added)), epoch2))
        dana.manager.installState(routingId, reinvite.pendingState)

        assertTrue(erin.hex in appGroup().currentMemberIdentities())
        assertFalse(erin.hex in appGroup().currentAdminIdentities(), "re-invited former admin was restored as admin")
    }

    @Test
    fun `M2 - governed commit naming a non-member in AdminPolicyV1 is refused at both signing and admission`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val outsider = KeyPair().pubKey.toHexKey()
        val epoch = appGroup().epoch

        val malformedUpdate = AdminPolicyV1.ofHex(listOf(dana.hex, userHex, outsider)).encode()
        assertFailsWith<IllegalStateException> {
            dana.manager.stageAppDataUpdate(routingId, AdminPolicyV1.COMPONENT_ID, malformedUpdate)
        }

        // marmot-kmp now refuses this at staging too. Use a permissive clone to keep
        // exercising Giza's independent signing and admission gates on the same commit.
        val malformed = com.vitorpamplona.mls.group.MlsGroup.restore(
            dana.manager.getGroup(routingId)!!.saveState(),
            permissiveMarmotPolicy(),
        ).apply {
            proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, malformedUpdate)
        }.commit()
        val commit = commitEvent(malformed)
        val change = GovernanceChange(admins = setOf(dana.hex, userHex, outsider))
        val signed = statement(commit, change, epoch)

        assertNotNull(
            GovernanceManager.refusalOf(db, room(), signed),
            "signing gate allowed AdminPolicyV1 naming a non-member",
        )
        assertTrue(
            GovernanceGate.admit(appGroup(), roomId, signed).isFailure,
            "admission gate allowed AdminPolicyV1 naming a non-member",
        )
    }

    @Test
    fun `M2 - promotion revalidates target membership at readiness and proposal after target leaves`() = runBlocking<Unit> {
        governedRoom()
        appIsAdmin()
        erinAddedSigned()
        roomKeyHeldBy(listOf(dana.hex, userHex))
        // Move key to generation 1 with a matching signed GroupKeyState so no rotation is pending.
        val keyRow = db.dkgSessionDao().getSessionById(ceremonyId, userHex)!!
        val gen1 = mobi.giza.compose.database.model.KeyShareGeneration(
            dkgSessionId = ceremonyId,
            userPublicKey = userHex,
            generation = 1,
            secretShare = keyRow.secretShare,
            publicShares = keyRow.publicShares!!,
            state = mobi.giza.compose.database.model.types.ShareGenerationState.ACTIVE,
        )
        db.keyShareDao().upsert(gen1)
        val hosts = db.dkgSessionDao().getMessagesByKind(ceremonyId, userHex, mobi.giza.compose.nostr.dkg.DkgRitualEvents.HOST_KEY)
            .sortedBy { it.payload.lowercase() }
        db.keyShareDao().upsert(
            hosts.mapIndexed { idx, row ->
                mobi.giza.compose.database.model.KeyShareMember(
                    dkgSessionId = ceremonyId,
                    userPublicKey = userHex,
                    generation = 1,
                    participantId = idx,
                    memberPublicKey = row.participantPublicKey,
                    hostPublicKey = row.payload.lowercase(),
                    standing = mobi.giza.compose.database.model.types.ShareStanding.LIVE,
                )
            }
        )
        val existingState = GroupKeyStateManager.keyStateFor(db, roomId)!!
        db.groupKeyStateDao().upsert(
            existingState.copy(
                generation = 1,
                publicSharesHash = ShareGenerations.publicSharesHash(gen1.publicShareList()!!),
            )
        )
        val offerId = PromotionManager.offer(db, room(), userHex, erin.hex, user.privKey!!)
        val erinHost = "02" + KeyPair().pubKey.toHexKey()
        val accept = mobi.giza.compose.database.model.MarmotInnerEvent(
            id = "ac".repeat(32),
            publicKey = erin.hex,
            kind = PromotionEvents.ACCEPT,
            createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_010),
            tags = PromotionEvents.acceptTags(roomId, offerId, erinHost),
            content = "",
            chatRoomId = roomId,
        )
        db.marmotInnerEventDao().upsert(accept)
        val offer = assertNotNull(db.marmotInnerEventDao().getById(offerId))

        // Remove Erin before the accepted offer is proposed (TOCTOU window).
        val erinLeaf = dana.manager.getGroup(routingId)!!.members().first { (_, leaf) ->
            (leaf.credential as com.vitorpamplona.mls.tree.Credential.Basic).identity.toHexKey() == erin.hex
        }.first
        val removeErin = dana.manager.stageRemoveMember(routingId, erinLeaf)
        danaCarries(statement(commitEvent(removeErin.result), GovernanceChange(removes = setOf(erin.hex)), appGroup().epoch))
        dana.manager.installState(routingId, removeErin.pendingState)
        assertFalse(erin.hex in appGroup().currentMemberIdentities())

        // Both readyToPropose and direct propose must reject the departed target.
        assertFalse(PromotionManager.readyToPropose(db, room(), userHex, offer), "readyToPropose accepted departed member")
        assertEquals(null, db.marmotInnerEventDao().getById(offerId), "stale offer was not cleaned up")
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, room(), userHex, offer, accept)
        }
    }

    @Test
    fun `R6 - accepted promotion offer does not survive member remove and re-add cycle`() = runBlocking<Unit> {
        governedRoom()
        appIsAdmin()
        erinAddedSigned()
        roomKeyHeldBy(listOf(dana.hex, userHex))
        // Move key to generation 1 with a matching signed GroupKeyState so no rotation is pending.
        val keyRow = db.dkgSessionDao().getSessionById(ceremonyId, userHex)!!
        val gen1 = mobi.giza.compose.database.model.KeyShareGeneration(
            dkgSessionId = ceremonyId,
            userPublicKey = userHex,
            generation = 1,
            secretShare = keyRow.secretShare,
            publicShares = keyRow.publicShares!!,
            state = mobi.giza.compose.database.model.types.ShareGenerationState.ACTIVE,
        )
        db.keyShareDao().upsert(gen1)
        val hosts = db.dkgSessionDao().getMessagesByKind(ceremonyId, userHex, mobi.giza.compose.nostr.dkg.DkgRitualEvents.HOST_KEY)
            .sortedBy { it.payload.lowercase() }
        db.keyShareDao().upsert(
            hosts.mapIndexed { idx, row ->
                mobi.giza.compose.database.model.KeyShareMember(
                    dkgSessionId = ceremonyId,
                    userPublicKey = userHex,
                    generation = 1,
                    participantId = idx,
                    memberPublicKey = row.participantPublicKey,
                    hostPublicKey = row.payload.lowercase(),
                    standing = mobi.giza.compose.database.model.types.ShareStanding.LIVE,
                )
            }
        )
        val existingState = GroupKeyStateManager.keyStateFor(db, roomId)!!
        db.groupKeyStateDao().upsert(
            existingState.copy(
                generation = 1,
                publicSharesHash = ShareGenerations.publicSharesHash(gen1.publicShareList()!!),
            )
        )
        suspend fun erinJoinedEpoch(): Long =
            room().localParticipants.first { it.participant.participantPublicKey == erin.hex }.participant.joinedEpoch!!
        val initialOfferEpoch = appGroup().epoch
        val initialIncarnation = assertNotNull(PromotionManager.memberIncarnation(appGroup(), erin.hex, erinJoinedEpoch()))
        val offerId = PromotionManager.offer(db, room(), userHex, erin.hex, user.privKey!!)
        val erinHost = "02" + KeyPair().pubKey.toHexKey()
        val accept = mobi.giza.compose.database.model.MarmotInnerEvent(
            id = "ae".repeat(32),
            publicKey = erin.hex,
            kind = PromotionEvents.ACCEPT,
            createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_010),
            tags = PromotionEvents.acceptTags(
                roomId,
                offerId,
                erinHost,
                memberIncarnation = initialIncarnation,
                offerEpoch = initialOfferEpoch,
            ),
            content = "",
            chatRoomId = roomId,
        )
        db.marmotInnerEventDao().upsert(accept)
        val offer = assertNotNull(db.marmotInnerEventDao().getById(offerId))
        assertEquals(initialIncarnation, PromotionEvents.value(offer.tags, PromotionEvents.MEMBER_INCARNATION_TAG))

        // 1. Remove Erin: Layer 2 must immediately invalidate pending OFFER and ACCEPT rows.
        val erinLeaf = dana.manager.getGroup(routingId)!!.members().first { (_, leaf) ->
            (leaf.credential as com.vitorpamplona.mls.tree.Credential.Basic).identity.toHexKey() == erin.hex
        }.first
        val removeErin = dana.manager.stageRemoveMember(routingId, erinLeaf)
        val removalStatement = statement(commitEvent(removeErin.result), GovernanceChange(removes = setOf(erin.hex)), appGroup().epoch)
        danaCarries(removalStatement)
        dana.manager.installState(routingId, removeErin.pendingState)
        // Erin must process the removal before the re-add Welcome. Current marmot-kmp
        // correctly refuses a Welcome that would replace a still-live membership.
        erin.inbound.processGroupEvent(assertNotNull(mobi.giza.compose.nostr.frost.GovernanceEvents.innerCommitOf(removalStatement)))
        assertFalse(erin.hex in appGroup().currentMemberIdentities())
        assertEquals(null, db.marmotInnerEventDao().getById(offerId), "Removing member must delete pending OFFER")
        assertEquals(null, db.marmotInnerEventDao().getById(accept.id), "Removing member must delete pending ACCEPT")

        // 2. Re-add Erin with a fresh KeyPackage: Erin is a member again, with a new MLS leaf incarnation.
        erinAddedSigned()
        val newIncarnation = assertNotNull(PromotionManager.memberIncarnation(appGroup(), erin.hex, erinJoinedEpoch()))
        assertTrue(newIncarnation != initialIncarnation, "Re-added member must have a distinct MLS leaf incarnation")

        // 3. Even if the old pre-removal OFFER/ACCEPT are replayed or survived a missed removal commit,
        //    Layer 1 incarnation binding must reject them everywhere.
        db.marmotInnerEventDao().upsert(offer)
        db.marmotInnerEventDao().upsert(accept)
        assertTrue(PromotionManager.acceptedOffers(db, userHex).isEmpty(), "acceptedOffers must ignore stale incarnation offer")
        assertEquals(null, PromotionManager.pendingOffer(db, roomId, erin.hex), "pendingOffer must ignore stale incarnation offer")
        assertFalse(PromotionManager.readyToPropose(db, room(), userHex, offer), "readyToPropose must reject stale incarnation offer")
        assertEquals(null, db.marmotInnerEventDao().getById(offerId), "readyToPropose must delete stale OFFER")
        assertEquals(null, db.marmotInnerEventDao().getById(accept.id), "readyToPropose must delete stale ACCEPT")
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, room(), userHex, offer, accept)
        }
    }

    @Test
    fun `M2 - tagless ACCEPT and same-leaf same-key remove and re-add cannot replay promotion consent`() = runBlocking<Unit> {
        governedRoom()
        appIsAdmin()
        erinAddedSigned()
        roomKeyHeldBy(listOf(dana.hex, userHex))
        val keyRow = db.dkgSessionDao().getSessionById(ceremonyId, userHex)!!
        val gen1 = mobi.giza.compose.database.model.KeyShareGeneration(
            dkgSessionId = ceremonyId,
            userPublicKey = userHex,
            generation = 1,
            secretShare = keyRow.secretShare,
            publicShares = keyRow.publicShares!!,
            state = mobi.giza.compose.database.model.types.ShareGenerationState.ACTIVE,
        )
        db.keyShareDao().upsert(gen1)
        val hosts = db.dkgSessionDao().getMessagesByKind(ceremonyId, userHex, mobi.giza.compose.nostr.dkg.DkgRitualEvents.HOST_KEY)
            .sortedBy { it.payload.lowercase() }
        db.keyShareDao().upsert(
            hosts.mapIndexed { idx, row ->
                mobi.giza.compose.database.model.KeyShareMember(
                    dkgSessionId = ceremonyId,
                    userPublicKey = userHex,
                    generation = 1,
                    participantId = idx,
                    memberPublicKey = row.participantPublicKey,
                    hostPublicKey = row.payload.lowercase(),
                    standing = mobi.giza.compose.database.model.types.ShareStanding.LIVE,
                )
            }
        )
        val existingState = GroupKeyStateManager.keyStateFor(db, roomId)!!
        db.groupKeyStateDao().upsert(
            existingState.copy(
                generation = 1,
                publicSharesHash = ShareGenerations.publicSharesHash(gen1.publicShareList()!!),
            )
        )
        suspend fun erinJoinedEpoch(): Long =
            room().localParticipants.first { it.participant.participantPublicKey == erin.hex }.participant.joinedEpoch!!
        val initialEpoch = appGroup().epoch
        val initialIncarnation = assertNotNull(PromotionManager.memberIncarnation(appGroup(), erin.hex, erinJoinedEpoch()))
        assertTrue(initialIncarnation.startsWith("v3:"), "Incarnation must use joinedEpoch-bound v3 format")

        val offerId = PromotionManager.offer(db, room(), userHex, erin.hex, user.privKey!!)
        val offer = assertNotNull(db.marmotInnerEventDao().getById(offerId))
        assertEquals(initialEpoch.toString(), PromotionEvents.value(offer.tags, PromotionEvents.OFFER_EPOCH_TAG))

        // 1. Legacy tagless ACCEPT (missing member_incarnation) and missing/malformed offer_epoch ACCEPT must be rejected.
        val erinHost = "02" + KeyPair().pubKey.toHexKey()
        val taglessAccept = mobi.giza.compose.database.model.MarmotInnerEvent(
            id = "b1".repeat(32),
            publicKey = erin.hex,
            kind = PromotionEvents.ACCEPT,
            createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_010),
            tags = PromotionEvents.acceptTags(roomId, offerId, erinHost, memberIncarnation = null),
            content = "",
            chatRoomId = roomId,
        )
        db.marmotInnerEventDao().upsert(taglessAccept)
        assertTrue(
            PromotionManager.acceptedOffers(db, userHex).isEmpty(),
            "acceptedOffers must reject tagless ACCEPT without member_incarnation",
        )
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, room(), userHex, offer, taglessAccept)
        }
        db.marmotInnerEventDao().deleteById(taglessAccept.id)

        val missingEpochAccept = mobi.giza.compose.database.model.MarmotInnerEvent(
            id = "b3".repeat(32),
            publicKey = erin.hex,
            kind = PromotionEvents.ACCEPT,
            createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_010),
            tags = PromotionEvents.acceptTags(roomId, offerId, erinHost, memberIncarnation = initialIncarnation, offerEpoch = null),
            content = "",
            chatRoomId = roomId,
        )
        db.marmotInnerEventDao().upsert(missingEpochAccept)
        assertTrue(
            PromotionManager.acceptedOffers(db, userHex).isEmpty(),
            "acceptedOffers must reject ACCEPT missing offer_epoch when offer carries one",
        )
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, room(), userHex, offer, missingEpochAccept)
        }
        db.marmotInnerEventDao().deleteById(missingEpochAccept.id)

        val malformedEpochAccept = mobi.giza.compose.database.model.MarmotInnerEvent(
            id = "b4".repeat(32),
            publicKey = erin.hex,
            kind = PromotionEvents.ACCEPT,
            createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_010),
            tags = PromotionEvents.acceptTags(roomId, offerId, erinHost, memberIncarnation = initialIncarnation) +
                arrayOf(arrayOf(PromotionEvents.OFFER_EPOCH_TAG, "not-a-number")),
            content = "",
            chatRoomId = roomId,
        )
        db.marmotInnerEventDao().upsert(malformedEpochAccept)
        assertTrue(
            PromotionManager.acceptedOffers(db, userHex).isEmpty(),
            "acceptedOffers must reject ACCEPT with malformed offer_epoch",
        )
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, room(), userHex, offer, malformedEpochAccept)
        }
        db.marmotInnerEventDao().deleteById(malformedEpochAccept.id)

        // 2. Valid ACCEPT survives an unrelated own-key-update commit authored by Erin
        //    (LeafNodeSource.COMMIT rotates Erin's HPKE encryption key, NOT her membership).
        val matchingAccept = mobi.giza.compose.database.model.MarmotInnerEvent(
            id = "b2".repeat(32),
            publicKey = erin.hex,
            kind = PromotionEvents.ACCEPT,
            createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_011),
            tags = PromotionEvents.acceptTags(
                roomId,
                offerId,
                erinHost,
                memberIncarnation = initialIncarnation,
                offerEpoch = initialEpoch,
            ),
            content = "",
            chatRoomId = roomId,
        )
        db.marmotInnerEventDao().upsert(matchingAccept)
        assertEquals(1, PromotionManager.acceptedOffers(db, userHex).size)

        val erinUpdateEpoch = appGroup().epoch
        val erinSelfUpdate = erin.manager.stageCommit(routingId)
        val erinSelfCommitEvent = erin.outbound.buildCommitEvent(
            routingId,
            erinSelfUpdate.result.framedCommitBytes,
            erinSelfUpdate.result.preCommitExporterSecret,
        ).signedEvent
        val erinPayload = MarmotAppEvent.build(
            pubKey = erin.hex,
            kind = OwnCommitEvent.KIND,
            content = erinSelfCommitEvent.toJson(),
            createdAt = 1_700_000_012,
            tags = OwnCommitEvent.assembleTags(roomId, erinUpdateEpoch),
        ).encodeToPayload()
        val erinWrappedEvent = erin.outbound.buildGroupEventFromBytes(routingId, erinPayload).signedEvent
        dana.inbound.processGroupEvent(erinWrappedEvent)
        MarmotStandIn.storeInApp(db, user, erinWrappedEvent)
        erin.manager.installState(routingId, erinSelfUpdate.pendingState)
        dana.inbound.processGroupEvent(erinSelfCommitEvent)
        assertEquals(erinUpdateEpoch + 1, appGroup().epoch, "Erin's own key update must land")
        assertEquals(
            initialIncarnation,
            PromotionManager.memberIncarnation(appGroup(), erin.hex, erinJoinedEpoch()),
            "Committer own-leaf HPKE update must not break stable memberIncarnation",
        )
        assertEquals(
            1,
            PromotionManager.acceptedOffers(db, userHex).size,
            "Legitimate pending promotion must survive target's unrelated own-key-update commit",
        )

        // 3. Same-commit Remove(Erin) + Add(Erin):
        //    production commitMembershipDelta + processGroupMembershipChanges must detect the
        //    Remove+Add pair on both local and inbound paths, bump joinedEpoch, and delete pending consent.
        val erinLeaf = dana.manager.getGroup(routingId)!!.members().first { (_, leaf) ->
            (leaf.credential as com.vitorpamplona.mls.tree.Credential.Basic).identity.toHexKey() == erin.hex
        }.first
        val sameCommitEpoch = appGroup().epoch
        val danaPriorState = dana.manager.getGroup(routingId)!!.saveState()
        val erinReaddBundle = erin.makeBundle()
        val preparedSameCommit = GovernanceManager.prepare(dana.manager.getGroup(routingId)!!, routingId) { copy ->
            copy.proposeRemove(erinLeaf)
            copy.proposeAdd(erinReaddBundle.keyPackage.toTlsBytes())
        }
        // Verify local-commit delta extraction works on Dana's own locally authored commit too (confirmPublished path).
        val localDelta = GovernanceGate.commitMembershipDelta(
            priorState = danaPriorState,
            framedCommitBytes = preparedSameCommit.staged.result.framedCommitBytes,
        )
        assertTrue(
            erin.hex.lowercase() in localDelta,
            "commitMembershipDelta must detect same-commit Remove+Add on locally authored commit",
        )

        // Deliver via the full production inbound path (NostrDao -> MarmotInboundManager.processGroupMembershipChanges).
        danaCarries(statement(preparedSameCommit.commitEvent, preparedSameCommit.change, sameCommitEpoch))
        dana.manager.installState(routingId, preparedSameCommit.staged.pendingState)
        assertEquals(sameCommitEpoch + 1, appGroup().epoch)

        val erinAfter = room().localParticipants.first { it.participant.participantPublicKey == erin.hex }.participant
        assertEquals(
            sameCommitEpoch + 1,
            erinAfter.joinedEpoch,
            "Production inbound same-commit Remove+Add must advance joinedEpoch",
        )
        assertEquals(null, db.marmotInnerEventDao().getById(offerId), "Same-commit Remove+Add must delete pending OFFER")
        assertEquals(null, db.marmotInnerEventDao().getById(matchingAccept.id), "Same-commit Remove+Add must delete pending ACCEPT")

        // 4. Same-leaf / identical-key collision: create a fresh offer/accept for Erin's current leaf,
        //    then simulate a Remove+Add commit with byte-identical prior/current leaf incarnation via
        //    processGroupMembershipChanges(commitMembershipDelta = setOf(erin.hex)). Even when
        //    memberIncarnation collides identically, joinedEpoch advances and rejects consent replay.
        val currentEpoch = appGroup().epoch
        val currentIncarnation = assertNotNull(PromotionManager.memberIncarnation(appGroup(), erin.hex, erinJoinedEpoch()))
        val offer2Id = PromotionManager.offer(db, room(), userHex, erin.hex, user.privKey!!)
        val offer2 = assertNotNull(db.marmotInnerEventDao().getById(offer2Id))
        val accept2 = mobi.giza.compose.database.model.MarmotInnerEvent(
            id = "b5".repeat(32),
            publicKey = erin.hex,
            kind = PromotionEvents.ACCEPT,
            createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_020),
            tags = PromotionEvents.acceptTags(
                roomId,
                offer2Id,
                erinHost,
                memberIncarnation = currentIncarnation,
                offerEpoch = currentEpoch,
            ),
            content = "",
            chatRoomId = roomId,
        )
        db.marmotInnerEventDao().upsert(accept2)
        assertEquals(1, PromotionManager.acceptedOffers(db, userHex).size)

        // Advance MLS epoch by 1 (keeping Erin's exact same leaf/signature key -> identical incarnation before delta),
        // and deliver commitMembershipDelta = setOf(erin.hex) through processGroupMembershipChanges.
        val advanceUpdate = dana.manager.stageCommit(routingId)
        danaSays(OwnCommitEvent.KIND, commitEvent(advanceUpdate.result).toJson(), OwnCommitEvent.assembleTags(roomId, currentEpoch))
        dana.manager.installState(routingId, advanceUpdate.pendingState)
        assertEquals(currentEpoch + 1, appGroup().epoch)
        assertEquals(currentIncarnation, PromotionManager.memberIncarnation(appGroup(), erin.hex, erinJoinedEpoch()))

        MarmotInboundManager.processGroupMembershipChanges(
            database = db,
            localChatRoom = room(),
            mlsGroup = appGroup(),
            announceAdditions = false,
            priorIncarnations = PromotionManager.allMemberIncarnations(appGroup()),
            commitMembershipDelta = setOf(erin.hex),
            commitCreatedAt = null,
        )
        assertTrue(
            PromotionManager.memberIncarnation(appGroup(), erin.hex, erinJoinedEpoch()) != currentIncarnation,
            "v3 memberIncarnation must no longer collide across same-leaf/same-key Remove+Add once joinedEpoch advances",
        )
        val erinCollidingAfter = room().localParticipants.first { it.participant.participantPublicKey == erin.hex }.participant
        assertEquals(currentEpoch + 1, erinCollidingAfter.joinedEpoch)
        assertEquals(null, db.marmotInnerEventDao().getById(offer2Id))
        assertEquals(null, db.marmotInnerEventDao().getById(accept2.id))

        // Even if the old OFFER and ACCEPT are replayed afterward with the colliding leaf incarnation,
        // joinedEpoch > offer_epoch must reject them everywhere.
        db.marmotInnerEventDao().upsert(offer2)
        db.marmotInnerEventDao().upsert(accept2)
        assertTrue(
            PromotionManager.acceptedOffers(db, userHex).isEmpty(),
            "acceptedOffers must reject pre-readd offer when Participant.joinedEpoch > offer_epoch",
        )
        assertEquals(
            null,
            PromotionManager.pendingOffer(db, roomId, erin.hex),
            "pendingOffer must reject pre-readd offer even with colliding leaf incarnation",
        )
        assertFalse(
            PromotionManager.readyToPropose(db, room(), userHex, offer2),
            "readyToPropose must reject pre-readd offer even with colliding leaf incarnation",
        )
        assertFailsWith<IllegalStateException> {
            PromotionManager.propose(db, room(), userHex, offer2, accept2)
        }
    }

    @Test
    fun `governed envelope publication is atomic on broadcast or proposal-stage failure and resumable via retryPendingSigned`() = runBlocking {
        governedRoom()
        appIsAdmin()
        val epoch = appGroup().epoch
        val (proposal, signed) = appProposes(::demoteDana)
        // Record the signed statement in GroupSignedEventDao just as FrostSigningManager.recordSignedEvents
        // does before invoking GovernanceManager.onSigned(...).
        db.groupSignedEventDao().record(
            mobi.giza.compose.database.model.GroupSignedEvent.fromEvent(
                event = signed,
                chatRoomId = roomId,
                derivationPath = "m/0",
                frostSigningSessionId = proposal.frostSigningSessionId,
            )
        )

        // 1. Failure on BroadcastNostrEventRequest insert MUST roll back both the durable
        //    MarmotPublishObligation row and the in-memory publish gate, leaving proposal SIGNING.
        val requestsBefore = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size
        db.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_broadcast_insert_once " +
                    "BEFORE INSERT ON BroadcastNostrEventRequest " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-broadcast-insert-failure'); END"
            ) { it.step() }
        }
        assertFailsWith<Throwable> {
            GovernanceManager.publish(db, proposal, signed)
        }
        db.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_broadcast_insert_once") { it.step() }
        }
        assertTrue(
            db.marmotPublishObligationDao().getAll().isEmpty(),
            "Failed envelope publish must roll back durable MarmotPublishObligation row",
        )
        assertTrue(
            db.marmotEngine.gate.canPrepareLocalCommit(routingId),
            "Failed envelope publish must roll back in-memory gate so room is not wedged",
        )
        assertEquals(
            requestsBefore,
            db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size,
            "Failed envelope publish must leave no broadcast requests",
        )
        assertEquals(
            mobi.giza.compose.database.model.GovernanceProposalStage.SIGNING,
            db.governanceProposalDao().getById(proposal.id)?.stage,
            "Failed envelope publish must leave proposal in SIGNING stage",
        )

        // 2. Failure on GovernanceProposal PUBLISHED upsert MUST also roll back the obligation and
        //    broadcast requests so a carrier is never broadcast while the proposal stays SIGNING.
        db.useWriterConnection { conn ->
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_proposal_published_once " +
                    "BEFORE INSERT ON GovernanceProposal " +
                    "WHEN NEW.stage = 'PUBLISHED' " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-proposal-upsert-failure'); END"
            ) { it.step() }
            conn.usePrepared(
                "CREATE TEMP TRIGGER fail_proposal_published_update_once " +
                    "BEFORE UPDATE ON GovernanceProposal " +
                    "WHEN NEW.stage = 'PUBLISHED' " +
                    "BEGIN SELECT RAISE(ABORT, 'simulated-proposal-update-failure'); END"
            ) { it.step() }
        }
        assertFailsWith<Throwable> {
            GovernanceManager.publish(db, proposal, signed)
        }
        db.useWriterConnection { conn ->
            conn.usePrepared("DROP TRIGGER temp.fail_proposal_published_once") { it.step() }
            conn.usePrepared("DROP TRIGGER temp.fail_proposal_published_update_once") { it.step() }
        }
        assertTrue(
            db.marmotPublishObligationDao().getAll().isEmpty(),
            "Failed proposal stage transition must roll back durable MarmotPublishObligation row",
        )
        assertTrue(
            db.marmotEngine.gate.canPrepareLocalCommit(routingId),
            "Failed proposal stage transition must roll back in-memory gate",
        )
        assertEquals(
            requestsBefore,
            db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size,
            "Failed proposal stage transition must roll back broadcast requests",
        )
        assertEquals(
            mobi.giza.compose.database.model.GovernanceProposalStage.SIGNING,
            db.governanceProposalDao().getById(proposal.id)?.stage,
        )

        // 3. Resumable retry: GovernanceManager.retryPendingSigned (invoked by GovernanceFollowThrough.pass)
        //    picks up the SIGNING proposal from GroupSignedEventDao, publishes atomically as PUBLISHED,
        //    and confirming the carrier transitions the proposal cleanly to APPLIED.
        GovernanceManager.retryPendingSigned(db)
        assertEquals(
            mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED,
            db.governanceProposalDao().getById(proposal.id)?.stage,
            "retryPendingSigned must atomically publish the signed proposal",
        )
        assertFalse(db.marmotEngine.gate.canPrepareLocalCommit(routingId))
        val requestsAfterRetry = db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size
        assertTrue(requestsAfterRetry > requestsBefore)

        // Calling retryPendingSigned again is a clean no-op once PUBLISHED.
        GovernanceManager.retryPendingSigned(db)
        assertEquals(requestsAfterRetry, db.broadcastNostrEventRequestDao().getAllBroadcastNostrEventRequests().size)

        // Calling publish() directly with the stale SIGNING snapshot while the winner's publish
        // gate is raised MUST NOT regress PUBLISHED -> STALE or post a bogus "overtaken" line.
        val staleAnnouncementsBefore = db.chatMessageDao().getChatMessagesByChatRoomId(roomId)
            .count { it.chatMessage.content.contains("overtaken", ignoreCase = true) }
        GovernanceManager.publish(db, proposal, signed)
        assertEquals(
            mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED,
            db.governanceProposalDao().getById(proposal.id)?.stage,
            "Duplicate publish() with stale SIGNING snapshot must NOT regress PUBLISHED to STALE",
        )
        assertEquals(
            0,
            db.governanceProposalDao().markStaleIfSigning(proposal.id, kotlin.time.Clock.System.now()),
            "Conditional SIGNING -> STALE update must be a no-op once PUBLISHED",
        )
        assertEquals(
            staleAnnouncementsBefore,
            db.chatMessageDao().getChatMessagesByChatRoomId(roomId)
                .count { it.chatMessage.content.contains("overtaken", ignoreCase = true) },
            "Duplicate publish() must not emit a bogus overtaken announcement",
        )

        // Relay OK confirms the carrier, installs the commit, and runs markAppliedOnConfirmed -> APPLIED.
        lastCarrier()
        assertEquals(epoch + 1, appGroup().epoch)
        assertEquals(
            mobi.giza.compose.database.model.GovernanceProposalStage.APPLIED,
            db.governanceProposalDao().getById(proposal.id)?.stage,
            "Confirming retried governed carrier must transition proposal to APPLIED",
        )
    }

    @Test
    fun `H5 conditional - contaminated framedCommitBytes in surviving SIGNING proposal heals from commitEvent or fails closed to STALE`() = runBlocking<Unit> {
        governedRoom()
        appIsAdmin()
        val epoch = appGroup().epoch

        // 1. Direct engine defense-in-depth: MarmotEngine.prepareEnvelopeObligation rejects contaminated
        //    framedCommitBytes == preCommitExporterSecret before writing any MarmotPublishObligation row.
        val (proposal1, signed1) = appProposes(::demoteDana)
        val cleanCommitRow1 = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(proposal1.commitEventId))
        val trueFramedBytes1 = cleanCommitRow1.framedCommitBytes.copyOf()
        val leakedExporter1 = cleanCommitRow1.preCommitExporterSecret.copyOf()
        assertTrue(trueFramedBytes1.isNotEmpty() && !trueFramedBytes1.contentEquals(leakedExporter1))

        val priorState1 = com.vitorpamplona.mls.group.MlsGroupState.decodeTls(
            proposal1.priorStateHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
        )
        val pendingState1 = com.vitorpamplona.mls.group.MlsGroupState.decodeTls(
            proposal1.pendingStateHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
        )
        assertFalse(
            GovernanceGate.isValidFramedCommit(priorState1, leakedExporter1, leakedExporter1),
            "Contaminated 32-byte exporter secret must fail GovernanceGate.isValidFramedCommit",
        )
        assertTrue(
            GovernanceGate.isValidFramedCommit(priorState1, trueFramedBytes1, leakedExporter1),
            "Genuine TLS-framed MLS commit must pass GovernanceGate.isValidFramedCommit",
        )
        assertFailsWith<IllegalArgumentException> {
            db.marmotEngine.prepareEnvelopeObligation(
                routingId = routingId,
                staged = com.vitorpamplona.marmot.groups.MlsGroupManager.StagedCommit(
                    result = CommitResult(
                        commitBytes = cleanCommitRow1.commitBytes,
                        welcomeBytes = cleanCommitRow1.welcomeBytes,
                        groupInfoBytes = cleanCommitRow1.groupInfoBytes,
                        framedCommitBytes = leakedExporter1,
                        preCommitExporterSecret = leakedExporter1,
                    ),
                    priorState = priorState1,
                    pendingState = pendingState1,
                ),
                payload = byteArrayOf(1),
                relays = listOf("wss://relay.example"),
            )
        }

        // 2. Recoverable legacy contamination: contaminate MarmotCommitResult.framedCommitBytes = preCommitExporterSecret
        //    (encrypted at rest under v57), then run GovernanceManager.publish().
        //    publish() must recover trueFramedBytes1 from proposal1.commitEventJson via preCommitExporterSecret,
        //    heal MarmotCommitResult, and NEVER store preCommitExporterSecret in MarmotPublishObligation.bytes!
        db.marmotCommitResultDao().upsert(cleanCommitRow1.copy(framedCommitBytes = leakedExporter1))
        GovernanceManager.publish(db, proposal1, signed1)

        val obligations = db.marmotPublishObligationDao().getAll()
        assertEquals(1, obligations.size)
        val liveObligation = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
        assertTrue(
            liveObligation.outboundBytes.contentEquals(trueFramedBytes1),
            "Publish obligation outboundBytes must contain recovered TLS-framed commit bytes, never preCommitExporterSecret",
        )
        assertFalse(liveObligation.outboundBytes.contentEquals(leakedExporter1))
        val encodedObligationHex = obligations.single().bytes.toHex()
        assertTrue(trueFramedBytes1.toHex() in encodedObligationHex)
        assertFalse(
            leakedExporter1.toHex() in encodedObligationHex,
            "Persisted MarmotPublishObligation.bytes must not contain leaked preCommitExporterSecret",
        )
        val healedRow = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(proposal1.commitEventId))
        assertTrue(healedRow.framedCommitBytes.contentEquals(trueFramedBytes1))

        val carrier = lastCarrier()
        assertEquals(epoch + 1, appGroup().epoch)
        val carried = assertIs<com.vitorpamplona.marmot.GroupEventResult.ApplicationMessage>(dana.inbound.processGroupEvent(carrier))
        val statement = assertNotNull(GovernanceCarrierEvent.statementOf(Event.fromJson(carried.innerEventJson)))
        dana.inbound.processGroupEvent(assertNotNull(mobi.giza.compose.nostr.frost.GovernanceEvents.innerCommitOf(statement)))
        assertEquals(setOf(userHex), dana.manager.getGroup(routingId)!!.currentAdminIdentities())

        // 3. Unrecoverable contamination (both framedCommitBytes AND commitEvent.content corrupted):
        //    publish() must fail closed to STALE, scrub framedCommitBytes, and create ZERO publish obligations.
        val (proposal2, signed2) = appProposes { copy ->
            copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(userHex)).encode())
        }
        val cleanCommitRow2 = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(proposal2.commitEventId))
        db.marmotCommitResultDao().upsert(
            cleanCommitRow2.copy(
                framedCommitBytes = cleanCommitRow2.preCommitExporterSecret,
                preCommitExporterSecret = ByteArray(32) { 0x42 },
            ),
        )
        GovernanceManager.publish(db, proposal2, signed2)

        assertEquals(
            mobi.giza.compose.database.model.GovernanceProposalStage.STALE,
            db.governanceProposalDao().getById(proposal2.id)?.stage,
            "Unrecoverable contaminated commit row must transition SIGNING -> STALE",
        )
        assertTrue(
            db.marmotPublishObligationDao().getAll().isEmpty(),
            "Unrecoverable contaminated commit row must enqueue zero publish obligations",
        )
        val scrubbedRow2 = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(proposal2.commitEventId))
        assertEquals(0, scrubbedRow2.framedCommitBytes.size, "Contaminated framedCommitBytes must be cleared to empty")
        assertNotNull(scrubbedRow2.deletedAt)
    }

    @Test
    fun `Kimi-P1 3 - legacy PUBLISHED obligation and rejectedObligationBytes with contaminated outboundBytes heal on confirmPublished and recoverRejectedCommit or fail closed`() =
        runBlocking<Unit> {
            governedRoom()
            appIsAdmin()

            // 1. Create and publish a real governed proposal, then contaminate its ALREADY-PUBLISHED
            //    MarmotPublishObligation.outboundBytes and MarmotCommitResult.framedCommitBytes with
            //    preCommitExporterSecret (simulating a pre-fix PUBLISHED obligation surviving upgrade).
            val (proposalA, signedA) = appProposes { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(userHex)).encode())
            }
            GovernanceManager.publish(db, proposalA, signedA)
            assertEquals(
                mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED,
                db.governanceProposalDao().getById(proposalA.id)?.stage,
            )

            val cleanPendingA = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            val trueFramedA = cleanPendingA.outboundBytes
            val commitRowA = assertNotNull(db.marmotCommitResultDao().getByObligationId(cleanPendingA.obligationId))
            val leakedExporterA = commitRowA.preCommitExporterSecret
            assertEquals(32, leakedExporterA.size)

            // Pre-fix `gate.prepare(..., outboundBytes = leakedExporterA)` computed `obligationId = idFor(leakedExporterA)`
            // and persisted that ID on both MarmotPublishObligation and MarmotCommitResult.
            val legacyObligationIdA = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation.idFor(leakedExporterA)
            val contaminatedObligationA = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation(
                obligationId = legacyObligationIdA,
                groupId = cleanPendingA.groupId,
                outboundBytes = leakedExporterA,
                recipientScope = cleanPendingA.recipientScope,
                priorState = cleanPendingA.priorState,
                pendingState = cleanPendingA.pendingState,
            )
            db.marmotPublishObligationDao().delete(cleanPendingA.obligationId)
            db.marmotCommitResultDao().upsert(
                commitRowA.copy(
                    obligationId = legacyObligationIdA,
                    framedCommitBytes = leakedExporterA,
                    rejectedObligationBytes = contaminatedObligationA.encodeTls(),
                ),
            )
            db.marmotPublishObligationDao().upsert(
                mobi.giza.compose.database.model.MarmotPublishObligation(
                    obligationId = legacyObligationIdA,
                    bytes = contaminatedObligationA.encodeTls(),
                ),
            )
            // Simulate post-upgrade app restart opening a fresh MarmotEngine over the surviving PUBLISHED obligation row.
            val upgradedEngineA = MarmotEngine(db)
            upgradedEngineA.ensureRestored()
            assertTrue(
                upgradedEngineA.gate.allPending().single().outboundBytes.contentEquals(leakedExporterA),
                "Precondition: restored gate obligation holds contaminated 32-byte exporter secret",
            )

            // pendingObligationBytes + confirmPublished MUST heal framedCommitBytes from proposalA.commitEventJson / NostrEvent
            // before recording local convergence or running membership delta, and advance the live group cleanly!
            assertNotNull(upgradedEngineA.pendingObligationBytes(legacyObligationIdA))
            val epochBeforeA = upgradedEngineA.groupFor(routingId)!!.epoch
            val confirmOutcomeA = upgradedEngineA.confirmPublished(legacyObligationIdA)
            assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, confirmOutcomeA)
            assertEquals(epochBeforeA + 1L, upgradedEngineA.groupFor(routingId)!!.epoch)
            // Reload db.marmotEngine's view to the newly persisted state so subsequent appProposes uses epochBeforeA + 1.
            db.marmotEngine.groupManager.installState(routingId, cleanPendingA.pendingState)
            db.marmotEngine.reconcileGateWithStore()

            val healedCommitRowA = assertNotNull(db.marmotCommitResultDao().getByObligationId(legacyObligationIdA))
            assertTrue(
                healedCommitRowA.framedCommitBytes.contentEquals(trueFramedA),
                "confirmPublished must heal contaminated MarmotCommitResult.framedCommitBytes",
            )
            assertNotNull(
                healedCommitRowA.confirmedAt,
                "confirmPublished must stamp confirmedAt under the preserved obligationId",
            )

            // Sync Dana to epochBeforeA + 1 so we can test recoverRejectedCommit next.
            val carrierA = lastCarrier()
            val carriedA = assertIs<com.vitorpamplona.marmot.GroupEventResult.ApplicationMessage>(dana.inbound.processGroupEvent(carrierA))
            val statementA = assertNotNull(GovernanceCarrierEvent.statementOf(Event.fromJson(carriedA.innerEventJson)))
            dana.inbound.processGroupEvent(assertNotNull(mobi.giza.compose.nostr.frost.GovernanceEvents.innerCommitOf(statementA)))

            // 2. Test recoverRejectedCommit + replayConfirmedSideEffects on a contaminated rejected obligation!
            val (proposalB, signedB) = appProposes { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(dana.hex, userHex)).encode())
            }
            GovernanceManager.publish(db, proposalB, signedB)
            val cleanPendingB = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            val trueFramedB = cleanPendingB.outboundBytes
            val commitRowB = assertNotNull(db.marmotCommitResultDao().getByObligationId(cleanPendingB.obligationId))
            val leakedExporterB = commitRowB.preCommitExporterSecret
            val legacyObligationIdB = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation.idFor(leakedExporterB)
            val contaminatedBytesB = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation(
                obligationId = legacyObligationIdB,
                groupId = cleanPendingB.groupId,
                outboundBytes = leakedExporterB,
                recipientScope = cleanPendingB.recipientScope,
                priorState = cleanPendingB.priorState,
                pendingState = cleanPendingB.pendingState,
            ).encodeTls()
            assertTrue(db.marmotEngine.discardRejected(cleanPendingB.obligationId))
            db.marmotCommitResultDao().upsert(
                commitRowB.copy(
                    obligationId = legacyObligationIdB,
                    framedCommitBytes = leakedExporterB,
                    rejectedObligationBytes = contaminatedBytesB,
                ),
            )

            val epochBeforeB = appGroup().epoch
            val recoverOutcomeB = db.marmotEngine.recoverRejectedCommit(contaminatedBytesB)
            assertEquals(MarmotEngine.CommitApplyOutcome.APPLIED, recoverOutcomeB)
            assertEquals(epochBeforeB + 1L, appGroup().epoch)
            val healedCommitRowB = assertNotNull(db.marmotCommitResultDao().getByObligationId(legacyObligationIdB))
            assertTrue(healedCommitRowB.framedCommitBytes.contentEquals(trueFramedB))
            assertNotNull(healedCommitRowB.confirmedAt)
            // Replay confirmed side effects with contaminated bytes also heals cleanly without throwing.
            db.marmotEngine.replayConfirmedSideEffects(contaminatedBytesB)

            // Sync Dana to epochBeforeB + 1 so we can test unrecoverable fail-closed next.
            val carrierB = lastCarrier()
            val carriedB = assertIs<com.vitorpamplona.marmot.GroupEventResult.ApplicationMessage>(dana.inbound.processGroupEvent(carrierB))
            val statementB = assertNotNull(GovernanceCarrierEvent.statementOf(Event.fromJson(carriedB.innerEventJson)))
            dana.inbound.processGroupEvent(assertNotNull(mobi.giza.compose.nostr.frost.GovernanceEvents.innerCommitOf(statementB)))

            // 3. Unrecoverable PUBLISHED contamination (both framedCommitBytes AND encrypted commit events corrupted):
            //    confirmPublished MUST fail closed (NOT_APPLICABLE), drop the gate obligation, scrub commit bytes,
            //    mark the PUBLISHED GovernanceProposal STALE, and leave live MLS epoch untouched!
            val (proposalC, signedC) = appProposes { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(userHex)).encode())
            }
            GovernanceManager.publish(db, proposalC, signedC)
            val cleanPendingC = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            val commitRowC = assertNotNull(db.marmotCommitResultDao().getByObligationId(cleanPendingC.obligationId))
            val legacyObligationIdC = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation.idFor(
                commitRowC.preCommitExporterSecret,
            )
            val contaminatedObligationC = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation(
                obligationId = legacyObligationIdC,
                groupId = cleanPendingC.groupId,
                outboundBytes = commitRowC.preCommitExporterSecret,
                recipientScope = cleanPendingC.recipientScope,
                priorState = cleanPendingC.priorState,
                pendingState = cleanPendingC.pendingState,
            )
            // Corrupt proposalC.commitEventJson and stored kind:445 NostrEvent rows so recovery is impossible.
            db.governanceProposalDao().upsert(proposalC.copy(stage = mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED, commitEventJson = "{}"))
            for (ev in db.nostrEventDao().getMarmotGroupNostrEventsByChatRoomId(routingId)) {
                db.nostrEventDao().upsert(ev.copy(content = "corrupted"))
            }
            db.marmotPublishObligationDao().delete(cleanPendingC.obligationId)
            db.marmotCommitResultDao().upsert(
                commitRowC.copy(
                    obligationId = legacyObligationIdC,
                    framedCommitBytes = commitRowC.preCommitExporterSecret,
                    rejectedObligationBytes = contaminatedObligationC.encodeTls(),
                ),
            )
            db.marmotPublishObligationDao().upsert(
                mobi.giza.compose.database.model.MarmotPublishObligation(
                    obligationId = legacyObligationIdC,
                    bytes = contaminatedObligationC.encodeTls(),
                ),
            )
            val upgradedEngineC = MarmotEngine(db)
            upgradedEngineC.ensureRestored()

            val epochBeforeC = upgradedEngineC.groupFor(routingId)!!.epoch
            val outcomeC = upgradedEngineC.confirmPublished(legacyObligationIdC)
            assertEquals(MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE, outcomeC)
            assertEquals(epochBeforeC, upgradedEngineC.groupFor(routingId)!!.epoch, "Unrecoverable contaminated PUBLISHED obligation must not advance live MLS epoch")
            assertTrue(upgradedEngineC.gate.allPending().isEmpty(), "Unrecoverable obligation must be resolved out of publish gate")
            db.marmotEngine.reconcileGateWithStore()
            assertEquals(
                mobi.giza.compose.database.model.GovernanceProposalStage.STALE,
                db.governanceProposalDao().getById(proposalC.id)?.stage,
                "Unrecoverable PUBLISHED proposal must transition to STALE",
            )
            val scrubbedRowC = assertNotNull(db.marmotCommitResultDao().getByObligationId(legacyObligationIdC))
            assertEquals(0, scrubbedRowC.framedCommitBytes.size)
            kotlin.test.assertNull(scrubbedRowC.rejectedObligationBytes)

            // 4. Kimi-P1 #1: Competing commit B from the same priorState MUST NEVER be substituted
            //    into contaminated obligation A when proposalA.commitEventJson and commitRowA.id are corrupted!
            val (proposalD, signedD) = appProposes { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(dana.hex, userHex)).encode())
            }
            GovernanceManager.publish(db, proposalD, signedD)
            val cleanPendingD = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            val commitRowD = assertNotNull(db.marmotCommitResultDao().getByObligationId(cleanPendingD.obligationId))
            val legacyObligationIdD = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation.idFor(
                commitRowD.preCommitExporterSecret,
            )
            // Build an unrelated competing kind:445 commit targeting the SAME room/epoch from priorState
            // (so GroupEventEncryption.decrypt with exporterSecret succeeds) and store it in NostrEvent!
            val competingClone = com.vitorpamplona.mls.group.MlsGroup.restore(
                cleanPendingD.priorState,
                com.vitorpamplona.marmot.groups.MarmotGroupPolicy,
            )
            competingClone.proposeAppDataUpdate(
                AdminPolicyV1.COMPONENT_ID,
                AdminPolicyV1.ofHex(listOf(userHex)).encode(),
            )
            val competingResult = competingClone.commit()
            assertFalse(
                competingResult.framedCommitBytes.contentEquals(cleanPendingD.outboundBytes),
                "Competing commit B must differ from obligation D's commit",
            )
            val competingGroupEvent = db.marmotEngine.outbound.buildCommitEvent(
                routingId,
                competingResult.framedCommitBytes,
                commitRowD.preCommitExporterSecret,
            ).signedEvent
            db.nostrEventDao().upsert(
                mobi.giza.compose.database.model.NostrEvent(
                    id = competingGroupEvent.id,
                    pubKey = competingGroupEvent.pubKey,
                    createdAt = kotlin.time.Instant.fromEpochSeconds(competingGroupEvent.createdAt),
                    content = competingGroupEvent.content,
                    sig = competingGroupEvent.sig,
                    tags = competingGroupEvent.tags,
                    kind = competingGroupEvent.kind,
                ),
            )
            // Corrupt proposalD.commitEventJson and the exact kind:445 for proposalD while leaving competingGroupEvent valid.
            val contaminatedObligationD = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation(
                obligationId = legacyObligationIdD,
                groupId = cleanPendingD.groupId,
                outboundBytes = commitRowD.preCommitExporterSecret,
                recipientScope = cleanPendingD.recipientScope,
                priorState = cleanPendingD.priorState,
                pendingState = cleanPendingD.pendingState,
            )
            db.governanceProposalDao().upsert(
                proposalD.copy(
                    stage = mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED,
                    commitEventJson = "{}",
                ),
            )
            db.nostrEventDao().getNostrEventById(commitRowD.id)?.let { ev ->
                db.nostrEventDao().upsert(ev.copy(content = "corrupted"))
            }
            db.marmotPublishObligationDao().delete(cleanPendingD.obligationId)
            db.marmotCommitResultDao().upsert(
                commitRowD.copy(
                    obligationId = legacyObligationIdD,
                    framedCommitBytes = commitRowD.preCommitExporterSecret,
                    rejectedObligationBytes = contaminatedObligationD.encodeTls(),
                ),
            )
            db.marmotPublishObligationDao().upsert(
                mobi.giza.compose.database.model.MarmotPublishObligation(
                    obligationId = legacyObligationIdD,
                    bytes = contaminatedObligationD.encodeTls(),
                ),
            )
            val upgradedEngineD = MarmotEngine(db)
            upgradedEngineD.ensureRestored()
            val epochBeforeD = upgradedEngineD.groupFor(routingId)!!.epoch
            val outcomeD = upgradedEngineD.confirmPublished(legacyObligationIdD)
            assertEquals(
                MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE,
                outcomeD,
                "Compromised/corrupted obligation D must NEVER heal by substituting competing same-epoch commit B",
            )
            assertEquals(epochBeforeD, upgradedEngineD.groupFor(routingId)!!.epoch)
            db.marmotEngine.reconcileGateWithStore()

            // Advance one clean epoch so Step 5 runs on a distinct preCommitExporterSecret / obligationId
            // instead of colliding with Step 4's unapplied commitRowD.
            val (proposalAdvance, signedAdvance) = appProposes { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(userHex, dana.hex)).encode())
            }
            GovernanceManager.publish(db, proposalAdvance, signedAdvance)
            val advancePending = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            assertEquals(
                MarmotEngine.CommitApplyOutcome.APPLIED,
                db.marmotEngine.confirmPublished(advancePending.obligationId),
            )

            // 5. Kimi-P1 #2: Already-confirmed row (confirmedAt != null) whose rejectedObligationBytes is
            //    unrecoverable must preserve rejectedObligationBytes, confirmedAt, deletedAt, proposal stage,
            //    and follow-ups while throwing an explicit error in replayConfirmedSideEffects!
            val (proposalE, signedE) = appProposes { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(dana.hex, userHex)).encode())
            }
            GovernanceManager.publish(db, proposalE, signedE)
            val cleanPendingE = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            val commitRowE = assertNotNull(db.marmotCommitResultDao().getByObligationId(cleanPendingE.obligationId))
            val legacyObligationIdE = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation.idFor(
                commitRowE.preCommitExporterSecret,
            )
            val contaminatedSnapshotBytesE = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation(
                obligationId = legacyObligationIdE,
                groupId = cleanPendingE.groupId,
                outboundBytes = commitRowE.preCommitExporterSecret,
                recipientScope = cleanPendingE.recipientScope,
                priorState = cleanPendingE.priorState,
                pendingState = cleanPendingE.pendingState,
            ).encodeTls()
            assertTrue(db.marmotEngine.discardRejected(cleanPendingE.obligationId))
            // Install pendingState and mark commitRowE already confirmed, with corrupted commitEventJson/NostrEvent.
            db.marmotEngine.groupManager.installState(routingId, cleanPendingE.pendingState)
            val confirmedTsE = kotlin.time.Clock.System.now()
            db.governanceProposalDao().upsert(
                proposalE.copy(
                    stage = mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED,
                    commitEventJson = "{}",
                ),
            )
            db.nostrEventDao().getNostrEventById(commitRowE.id)?.let { ev ->
                db.nostrEventDao().upsert(ev.copy(content = "corrupted"))
            }
            db.marmotCommitResultDao().upsert(
                commitRowE.copy(
                    obligationId = legacyObligationIdE,
                    framedCommitBytes = commitRowE.preCommitExporterSecret,
                    rejectedObligationBytes = contaminatedSnapshotBytesE,
                    confirmedAt = confirmedTsE,
                    deletedAt = null,
                ),
            )
            var followUpCancelledOrRanE = false
            db.marmotEngine.registerFollowUp(legacyObligationIdE) { followUpCancelledOrRanE = true }

            assertFailsWith<IllegalStateException> {
                db.marmotEngine.replayConfirmedSideEffects(contaminatedSnapshotBytesE)
            }
            assertFalse(followUpCancelledOrRanE)
            val preservedRowE = assertNotNull(db.marmotCommitResultDao().getByObligationId(legacyObligationIdE))
            assertEquals(commitRowE.id, preservedRowE.id)
            assertNotNull(preservedRowE.confirmedAt)
            kotlin.test.assertNull(preservedRowE.deletedAt, "Confirmed commit row must NOT be marked deletedAt when replay fails")
            assertNotNull(
                preservedRowE.rejectedObligationBytes,
                "Confirmed commit row must preserve rejectedObligationBytes for future retry",
            )
            assertTrue(
                preservedRowE.rejectedObligationBytes!!.contentEquals(contaminatedSnapshotBytesE),
            )
            assertEquals(
                mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED,
                db.governanceProposalDao().getById(proposalE.id)?.stage,
                "Confirmed PUBLISHED proposal must NOT be downgraded to STALE",
            )
        }

    @Test
    fun `Kimi-P1 1 - two colliding same-prior legacy obligation IDs never cross-heal or cross-confirm`(): Unit =
        runBlocking<Unit> {
            governedRoom()
            appIsAdmin()
            val priorState = appGroup().saveState()
            val preCommitExporterSecret = com.vitorpamplona.mls.group.MlsGroup.restore(
                priorState,
                com.vitorpamplona.marmot.groups.MarmotGroupPolicy,
            ).let {
                com.vitorpamplona.mls.schedule.KeySchedule.Companion.mlsExporter(
                    it.saveState().epochSecrets.exporterSecret,
                    "marmot",
                    ByteArray(0),
                    32,
                )
            }
            val sharedLegacyId = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation.idFor(
                preCommitExporterSecret,
            )

            // Publish commit A from priorState, capture its artifacts, and discard back to priorState.
            val (proposalA, signedA) = appProposes { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(userHex)).encode())
            }
            GovernanceManager.publish(db, proposalA, signedA)
            val pendingA = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            val commitRowA = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(proposalA.commitEventId))
            db.broadcastNostrEventRequestDao().upsert(
                mobi.giza.compose.database.model.BroadcastNostrEventRequest(
                    nostrEventId = commitRowA.id,
                    relayURL = "wss://relay.example.com",
                ),
            )
            val reqA = assertNotNull(
                db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(commitRowA.id),
            )
            val trueFramedA = commitRowA.framedCommitBytes
            assertTrue(db.marmotEngine.discardRejected(pendingA.obligationId))

            // Publish distinct competing commit B from the EXACT same priorState.
            val (proposalB, signedB) = appProposes { copy ->
                copy.proposeAppDataUpdate(
                    AdminPolicyV1.COMPONENT_ID,
                    AdminPolicyV1.ofHex(listOf(dana.hex)).encode(),
                )
            }
            GovernanceManager.publish(db, proposalB, signedB)
            val pendingB = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            val commitRowB = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(proposalB.commitEventId))
            db.broadcastNostrEventRequestDao().upsert(
                mobi.giza.compose.database.model.BroadcastNostrEventRequest(
                    nostrEventId = commitRowB.id,
                    relayURL = "wss://relay.example.com",
                ),
            )
            val reqB = assertNotNull(
                db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(commitRowB.id),
            )
            val trueFramedB = commitRowB.framedCommitBytes
            assertTrue(db.marmotEngine.discardRejected(pendingB.obligationId))

            // Cryptographic pendingState binding rejects cross-commit bytes at the same priorState.
            assertTrue(
                GovernanceGate.isValidFramedCommit(
                    priorState = priorState,
                    framedCommitBytes = trueFramedA,
                    preCommitExporterSecret = preCommitExporterSecret,
                    pendingState = pendingA.pendingState,
                ),
            )
            assertFalse(
                GovernanceGate.isValidFramedCommit(
                    priorState = priorState,
                    framedCommitBytes = trueFramedB,
                    preCommitExporterSecret = preCommitExporterSecret,
                    pendingState = pendingA.pendingState,
                ),
                "Competing same-prior commit B must fail pendingState validation for A",
            )

            // Simulate legacy pre-fix rows for BOTH A and B sharing the same legacy obligationId
            // (with identical timestamps and both having contaminated framedCommitBytes = exporterSecret).
            val fixedTs = kotlin.time.Instant.fromEpochSeconds(1_790_000_000L)
            val contaminatedObligationA = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation(
                obligationId = sharedLegacyId,
                groupId = pendingA.groupId,
                outboundBytes = preCommitExporterSecret,
                recipientScope = pendingA.recipientScope,
                priorState = priorState,
                pendingState = pendingA.pendingState,
            )
            db.marmotPublishObligationDao().upsert(
                mobi.giza.compose.database.model.MarmotPublishObligation(
                    obligationId = sharedLegacyId,
                    bytes = contaminatedObligationA.encodeTls(),
                ),
            )
            db.marmotCommitResultDao().upsert(
                commitRowA.copy(
                    obligationId = sharedLegacyId,
                    framedCommitBytes = preCommitExporterSecret,
                    rejectedObligationBytes = contaminatedObligationA.encodeTls(),
                    confirmedAt = null,
                    deletedAt = null,
                    updatedAt = fixedTs,
                ),
            )
            db.marmotCommitResultDao().upsert(
                commitRowB.copy(
                    obligationId = sharedLegacyId,
                    framedCommitBytes = preCommitExporterSecret,
                    rejectedObligationBytes = null,
                    confirmedAt = null,
                    deletedAt = null,
                    updatedAt = fixedTs,
                ),
            )
            db.governanceProposalDao().upsert(
                proposalA.copy(stage = mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED),
            )
            db.governanceProposalDao().upsert(
                proposalB.copy(stage = mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED),
            )
            var followUpRan = false
            db.marmotEngine.gate.restore()
            assertEquals(sharedLegacyId, db.marmotEngine.gate.allPending().single().obligationId)
            db.marmotEngine.registerFollowUp(sharedLegacyId) { followUpRan = true }
            db.marmotEngine.reconcileGateWithStore()

            // 1. Out-of-scope / rejection / competing confirmation for B (commitEventId = commitRowB.id)
            //    MUST NOT confirm, snapshot A onto B, or discard gate obligation A!
            kotlin.test.assertNull(
                db.marmotEngine.pendingObligationBytes(sharedLegacyId, commitEventId = commitRowB.id),
                "Competing carrier B must not see pending gate obligation owned by A",
            )
            assertNotNull(
                db.marmotEngine.pendingObligationBytes(sharedLegacyId, commitEventId = commitRowA.id),
                "Authoritative carrier A must see its pending gate obligation",
            )

            db.broadcastNostrEventRequestDao().upsert(
                mobi.giza.compose.database.model.BroadcastNostrEventRequest(
                    nostrEventId = commitRowB.id,
                    relayURL = "wss://reject-relay.example.com",
                ),
            )
            val reqBReject = assertNotNull(
                db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitRowB.id)
                    .firstOrNull { it.relayURL == "wss://reject-relay.example.com" },
            )
            // Mark reqB REJECTED first so rejecting reqBReject rejects B across all relays in scope.
            db.broadcastNostrEventRequestDao().upsert(
                reqB.copy(status = mobi.giza.compose.database.model.BroadcastStatus.REJECTED),
            )
            nostrRepository.broadcastProcessed(reqBReject, mobi.giza.compose.database.model.BroadcastStatus.REJECTED, "refused")
            kotlin.test.assertNull(
                db.marmotCommitResultDao().getMarmotCommitRequestById(commitRowB.id)?.rejectedObligationBytes,
                "Rejecting colliding B must NOT snapshot A onto B",
            )
            assertNotNull(
                db.marmotEngine.gate.allPending().singleOrNull { it.obligationId == sharedLegacyId },
                "Rejecting colliding B must NOT discard gate obligation A",
            )
            assertFalse(followUpRan)

            db.broadcastNostrEventRequestDao().upsert(
                mobi.giza.compose.database.model.BroadcastNostrEventRequest(
                    nostrEventId = commitRowB.id,
                    relayURL = "wss://relay.example.com",
                ),
            )
            val reqBCheck1 = assertNotNull(
                db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitRowB.id)
                    .firstOrNull { it.relayURL == "wss://relay.example.com" },
            )
            // Also poison B.rejectedObligationBytes with A's snapshot (GPT-P1): even with poisoned
            // rejectedObligationBytes AND intact carrier B (Case 2a), B must fail closed!
            db.marmotCommitResultDao().upsert(
                commitRowB.copy(
                    obligationId = sharedLegacyId,
                    framedCommitBytes = preCommitExporterSecret,
                    rejectedObligationBytes = contaminatedObligationA.encodeTls(),
                    confirmedAt = null,
                    deletedAt = null,
                    updatedAt = fixedTs,
                ),
            )
            nostrRepository.broadcastProcessed(reqBCheck1, mobi.giza.compose.database.model.BroadcastStatus.PUBLISHED, null)
            assertFalse(followUpRan, "Competing B confirmation must not fire or drop A's follow-up")
            assertEquals(
                mobi.giza.compose.database.model.BroadcastStatus.REJECTED,
                db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqBCheck1.id)?.status,
            )
            assertNotNull(db.marmotEngine.gate.allPending().singleOrNull { it.obligationId == sharedLegacyId })
            kotlin.test.assertNull(db.marmotCommitResultDao().getMarmotCommitRequestById(commitRowB.id)?.confirmedAt)

            // Case 2b (GPT-P1 / Kimi-P1 #1): Poisoned B.rejectedObligationBytes = A AND corrupted
            // NostrEvent(B.id) (unknown pendingState proof = null) MUST ALSO fail closed without
            // recovering A via B or confirming B!
            val originalEventB = assertNotNull(db.nostrEventDao().getNostrEventById(commitRowB.id))
            db.nostrEventDao().upsert(originalEventB.copy(content = "corrupted-carrier-b"))
            db.marmotCommitResultDao().upsert(
                commitRowB.copy(
                    obligationId = sharedLegacyId,
                    framedCommitBytes = preCommitExporterSecret,
                    rejectedObligationBytes = contaminatedObligationA.encodeTls(),
                    confirmedAt = null,
                    deletedAt = null,
                    updatedAt = fixedTs,
                ),
            )
            assertEquals(
                MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE,
                db.marmotEngine.recoverRejectedCommit(
                    obligationBytes = contaminatedObligationA.encodeTls(),
                    commitEventId = commitRowB.id,
                ),
                "Unproven B with poisoned rejectedObligationBytes=A must NOT recover A",
            )
            db.broadcastNostrEventRequestDao().upsert(
                mobi.giza.compose.database.model.BroadcastNostrEventRequest(
                    nostrEventId = commitRowB.id,
                    relayURL = "wss://relay2.example.com",
                ),
            )
            val reqBCheck2 = assertNotNull(
                db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestsByNostrEventId(commitRowB.id)
                    .firstOrNull { it.relayURL == "wss://relay2.example.com" },
            )
            nostrRepository.broadcastProcessed(reqBCheck2, mobi.giza.compose.database.model.BroadcastStatus.PUBLISHED, null)
            assertEquals(
                mobi.giza.compose.database.model.BroadcastStatus.REJECTED,
                db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(reqBCheck2.id)?.status,
            )
            assertNotNull(db.marmotEngine.gate.allPending().singleOrNull { it.obligationId == sharedLegacyId })
            kotlin.test.assertNull(db.marmotCommitResultDao().getMarmotCommitRequestById(commitRowB.id)?.confirmedAt)

            // Case 2c (GPT-P1): Colliding row B holds A's VALID framedCommitBytes while NostrEvent(B.id)
            // is B's own valid carrier event (simulating a row healed by pre-fix 3deb recovery).
            // B MUST NOT confirm, discard, pendingObligationBytes, or recover A's obligation!
            db.nostrEventDao().upsert(originalEventB)
            db.marmotCommitResultDao().upsert(
                commitRowB.copy(
                    obligationId = sharedLegacyId,
                    framedCommitBytes = trueFramedA,
                    rejectedObligationBytes = null,
                    confirmedAt = null,
                    deletedAt = null,
                    updatedAt = fixedTs,
                ),
            )
            kotlin.test.assertNull(
                db.marmotEngine.pendingObligationBytes(sharedLegacyId, commitEventId = commitRowB.id),
                "Poisoned B.framedCommitBytes=A with B's own carrier must not pass pendingObligationBytes",
            )
            assertFalse(
                db.marmotEngine.discardRejected(sharedLegacyId, commitEventId = commitRowB.id),
                "Poisoned B.framedCommitBytes=A with B's own carrier must not discard A's gate obligation",
            )
            assertEquals(
                MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE,
                db.marmotEngine.confirmPublished(sharedLegacyId, commitEventId = commitRowB.id),
                "Poisoned B.framedCommitBytes=A with B's own carrier must not confirm A's obligation",
            )
            assertEquals(
                MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE,
                db.marmotEngine.recoverRejectedCommit(
                    obligationBytes = contaminatedObligationA.encodeTls(),
                    commitEventId = commitRowB.id,
                ),
                "Poisoned B.framedCommitBytes=A with B's own carrier must not recover A",
            )
            assertNotNull(db.marmotEngine.gate.allPending().singleOrNull { it.obligationId == sharedLegacyId })
            kotlin.test.assertNull(db.marmotCommitResultDao().getMarmotCommitRequestById(commitRowB.id)?.confirmedAt)

            // Case 2d (GPT-P1 with missing NostrEvent(B.id)): Deleting NostrEvent(B.id) while leaving
            // B.framedCommitBytes=A on a legacy colliding obligation must also fail closed!
            db.useWriterConnection { conn ->
                conn.usePrepared("DELETE FROM NostrEvent WHERE id = ?") { stmt ->
                    stmt.bindText(1, commitRowB.id)
                    stmt.step()
                }
            }
            kotlin.test.assertNull(db.marmotEngine.pendingObligationBytes(sharedLegacyId, commitEventId = commitRowB.id))
            assertFalse(db.marmotEngine.discardRejected(sharedLegacyId, commitEventId = commitRowB.id))
            assertEquals(
                MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE,
                db.marmotEngine.confirmPublished(sharedLegacyId, commitEventId = commitRowB.id),
            )
            assertEquals(
                MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE,
                db.marmotEngine.recoverRejectedCommit(
                    obligationBytes = contaminatedObligationA.encodeTls(),
                    commitEventId = commitRowB.id,
                ),
            )
            assertNotNull(db.marmotEngine.gate.allPending().singleOrNull { it.obligationId == sharedLegacyId })
            kotlin.test.assertNull(db.marmotCommitResultDao().getMarmotCommitRequestById(commitRowB.id)?.confirmedAt)

            // Restore original eventB and unconfirmed B row so we can verify confirming A leaves B unconfirmed.
            db.nostrEventDao().upsert(originalEventB)
            db.marmotCommitResultDao().upsert(
                commitRowB.copy(
                    obligationId = sharedLegacyId,
                    framedCommitBytes = trueFramedB,
                    rejectedObligationBytes = null,
                    confirmedAt = null,
                    deletedAt = null,
                    updatedAt = fixedTs,
                ),
            )

            // 2. Confirming A via DatabaseNostrRepository (immutable commitEventId = commitRowA.id) heals ONLY A,
            //    installs A's pendingState, confirms ONLY commitRowA, runs A's follow-up, and leaves commitRowB UNCONFIRMED!
            nostrRepository.broadcastProcessed(reqA, mobi.giza.compose.database.model.BroadcastStatus.PUBLISHED, null)
            assertTrue(followUpRan)
            assertTrue(
                appGroup().saveState().groupContext.toTlsBytes().contentEquals(pendingA.pendingState.groupContext.toTlsBytes()),
            )
            val confirmedA = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(commitRowA.id))
            assertNotNull(confirmedA.confirmedAt)
            assertTrue(confirmedA.framedCommitBytes.contentEquals(trueFramedA))
            val untouchedB = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(commitRowB.id))
            kotlin.test.assertNull(
                untouchedB.confirmedAt,
                "Confirming legacy commit A must NEVER confirm colliding legacy commit B sharing the same obligationId",
            )
        }

    @Test
    fun `GLM-P2 - sole unprovable legacy obligation reaches destructive cleanup and unblocks room`(): Unit =
        runBlocking<Unit> {
            governedRoom()
            appIsAdmin()
            val (proposal, signed) = appProposes { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(userHex)).encode())
            }
            GovernanceManager.publish(db, proposal, signed)
            val cleanPending = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            val commitRow = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(proposal.commitEventId))
            val legacyObligationId = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation.idFor(
                commitRow.preCommitExporterSecret,
            )
            val contaminatedObligation = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation(
                obligationId = legacyObligationId,
                groupId = cleanPending.groupId,
                outboundBytes = commitRow.preCommitExporterSecret,
                recipientScope = cleanPending.recipientScope,
                priorState = cleanPending.priorState,
                pendingState = cleanPending.pendingState,
            )
            db.marmotPublishObligationDao().delete(cleanPending.obligationId)
            db.marmotCommitResultDao().upsert(
                commitRow.copy(
                    obligationId = legacyObligationId,
                    framedCommitBytes = commitRow.preCommitExporterSecret,
                    rejectedObligationBytes = null,
                    confirmedAt = null,
                    deletedAt = null,
                ),
            )
            db.marmotPublishObligationDao().upsert(
                mobi.giza.compose.database.model.MarmotPublishObligation(
                    obligationId = legacyObligationId,
                    bytes = contaminatedObligation.encodeTls(),
                ),
            )
            db.governanceProposalDao().upsert(
                proposal.copy(
                    stage = mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED,
                    commitEventJson = "{}",
                ),
            )
            db.useWriterConnection { conn ->
                conn.usePrepared("DELETE FROM NostrEvent WHERE id = ?") { stmt ->
                    stmt.bindText(1, commitRow.id)
                    stmt.step()
                }
            }

            val upgraded = MarmotEngine(db)
            upgraded.ensureRestored()
            val outcome = upgraded.confirmPublished(legacyObligationId, commitEventId = commitRow.id)
            assertEquals(MarmotEngine.CommitApplyOutcome.NOT_APPLICABLE, outcome)
            assertTrue(
                upgraded.gate.allPending().isEmpty(),
                "Sole unprovable legacy obligation must be cleared from gate instead of wedging room permanently",
            )
            val scrubbedRow = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(commitRow.id))
            assertEquals(0, scrubbedRow.framedCommitBytes.size)
            assertNotNull(scrubbedRow.deletedAt)
            assertEquals(
                mobi.giza.compose.database.model.GovernanceProposalStage.STALE,
                db.governanceProposalDao().getById(proposal.id)?.stage,
            )

            // Sync db.marmotEngine gate and confirm a follow-up commit succeeds cleanly.
            db.marmotEngine.reconcileGateWithStore()
            assertTrue(db.marmotEngine.gate.canPrepareLocalCommit(routingId))
        }

    @Test
    fun `Kimi carrier-auth - extractAuthenticatedCommitBytes requires room signature, room match, epoch match, and sender leaf match`(): Unit =
        runBlocking<Unit> {
            governedRoom()
            val priorState = appGroup().saveState()
            val exporterSecret = com.vitorpamplona.mls.group.MlsGroup.restore(
                priorState,
                com.vitorpamplona.marmot.groups.MarmotGroupPolicy,
            ).exporterSecret()
            val epoch = priorState.groupContext.epoch
            val staged = stagedPromotion()
            val innerCommit = commitEvent(staged.result)
            val change = GovernanceChange(admins = setOf(dana.hex, userHex))

            suspend fun carryFromDana(
                innerAuthorHex: String,
                carrierRoomId: String,
                statementEvent: Event,
            ): GroupEvent {
                val payload = MarmotAppEvent.build(
                    pubKey = innerAuthorHex,
                    kind = GovernanceCarrierEvent.KIND,
                    content = statementEvent.toJson(),
                    createdAt = 1_700_000_010,
                    tags = GovernanceCarrierEvent.assembleTags(carrierRoomId),
                ).encodeToPayload()
                return dana.outbound.buildGroupEventFromBytes(routingId, payload).signedEvent
            }

            // 1. Valid room-signed statement matches staged framedCommitBytes.
            val validCarrier = carryFromDana(
                innerAuthorHex = dana.hex,
                carrierRoomId = roomId,
                statementEvent = statement(innerCommit, change, epoch, signer = roomKey),
            )
            val extractedValid = GovernanceGate.extractAuthenticatedCommitBytes(
                priorState = priorState,
                groupEvent = validCarrier,
                preCommitExporterSecret = exporterSecret,
                chatRoomId = roomId,
            )
            assertNotNull(extractedValid)
            assertTrue(extractedValid.contentEquals(staged.result.framedCommitBytes))

            // 2. Non-room statement signer must be rejected (RoomSignatureCheck.isSignedByRoom).
            val wrongSignerCarrier = carryFromDana(
                innerAuthorHex = dana.hex,
                carrierRoomId = roomId,
                statementEvent = statement(innerCommit, change, epoch, signer = dana.keyPair),
            )
            kotlin.test.assertNull(
                GovernanceGate.extractAuthenticatedCommitBytes(
                    priorState = priorState,
                    groupEvent = wrongSignerCarrier,
                    preCommitExporterSecret = exporterSecret,
                    chatRoomId = roomId,
                ),
                "Statement signed by member instead of room key must fail extractAuthenticatedCommitBytes",
            )

            // 3. Wrong room d-tag must be rejected.
            val otherRoomKey = KeyPair()
            val otherRoomId = otherRoomKey.pubKey.toHexKey()
            val wrongRoomStatement = NostrSignerSync(otherRoomKey).signNormal<Event>(
                createdAt = 1_700_000_011,
                kind = GovernanceStatementEvent.KIND,
                tags = GovernanceStatementEvent.assembleTags(otherRoomId, epoch, change, proposer = dana.hex),
                content = innerCommit.toJson(),
            )
            val wrongRoomCarrier = carryFromDana(
                innerAuthorHex = dana.hex,
                carrierRoomId = otherRoomId,
                statementEvent = wrongRoomStatement,
            )
            kotlin.test.assertNull(
                GovernanceGate.extractAuthenticatedCommitBytes(
                    priorState = priorState,
                    groupEvent = wrongRoomCarrier,
                    preCommitExporterSecret = exporterSecret,
                    chatRoomId = roomId,
                ),
                "Carrier/statement targeting another room must fail extractAuthenticatedCommitBytes",
            )

            // 4. Wrong epoch tag must be rejected.
            val wrongEpochCarrier = carryFromDana(
                innerAuthorHex = dana.hex,
                carrierRoomId = roomId,
                statementEvent = statement(innerCommit, change, epoch + 1L, signer = roomKey),
            )
            kotlin.test.assertNull(
                GovernanceGate.extractAuthenticatedCommitBytes(
                    priorState = priorState,
                    groupEvent = wrongEpochCarrier,
                    preCommitExporterSecret = exporterSecret,
                    chatRoomId = roomId,
                ),
                "Statement for wrong epoch must fail extractAuthenticatedCommitBytes",
            )

            // 5. Spoofed inner MarmotAppEvent pubKey (not Dana's MLS sender leaf identity) must be rejected.
            val spoofedSenderCarrier = carryFromDana(
                innerAuthorHex = userHex,
                carrierRoomId = roomId,
                statementEvent = statement(innerCommit, change, epoch, signer = roomKey),
            )
            kotlin.test.assertNull(
                GovernanceGate.extractAuthenticatedCommitBytes(
                    priorState = priorState,
                    groupEvent = spoofedSenderCarrier,
                    preCommitExporterSecret = exporterSecret,
                    chatRoomId = roomId,
                ),
                "Carrier with spoofed inner MarmotAppEvent.pubKey != MLS sender leaf must fail extractAuthenticatedCommitBytes",
            )
        }

    @Test
    fun `Low-1 - sole legacy obligation whose outboundBytes validate cleanly is preserved when NostrEvent is missing`(): Unit =
        runBlocking<Unit> {
            governedRoom()
            appIsAdmin()
            val priorState = appGroup().saveState()
            val preCommitExporterSecret = com.vitorpamplona.mls.group.MlsGroup.restore(
                priorState,
                com.vitorpamplona.marmot.groups.MarmotGroupPolicy,
            ).exporterSecret()
            val legacyId = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation.idFor(
                preCommitExporterSecret,
            )

            val (proposal, signed) = appProposes { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(listOf(userHex)).encode())
            }
            GovernanceManager.publish(db, proposal, signed)
            val pending = assertNotNull(db.marmotEngine.gate.allPending().singleOrNull())
            val commitRow = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(proposal.commitEventId))
            val validFramedBytes = commitRow.framedCommitBytes
            assertTrue(validFramedBytes.isNotEmpty())
            assertTrue(db.marmotEngine.discardRejected(pending.obligationId))

            // Seed a sole legacy obligationId = idFor(preCommitExporterSecret) whose obligation.outboundBytes
            // already contains VALID framedCommitBytes, while NostrEvent(commitRow.id) has been deleted/evicted.
            val legacyValidObligation = com.vitorpamplona.marmot.protocolCore.MarmotPublishObligation(
                obligationId = legacyId,
                groupId = pending.groupId,
                outboundBytes = validFramedBytes,
                recipientScope = pending.recipientScope,
                priorState = priorState,
                pendingState = pending.pendingState,
            )
            val encodedSnapshot = legacyValidObligation.encodeTls()
            db.marmotPublishObligationDao().upsert(
                mobi.giza.compose.database.model.MarmotPublishObligation(
                    obligationId = legacyId,
                    bytes = encodedSnapshot,
                ),
            )
            db.marmotCommitResultDao().upsert(
                commitRow.copy(
                    obligationId = legacyId,
                    framedCommitBytes = ByteArray(0),
                    rejectedObligationBytes = encodedSnapshot,
                    confirmedAt = null,
                    deletedAt = null,
                ),
            )
            db.governanceProposalDao().upsert(
                proposal.copy(stage = mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED),
            )
            db.useWriterConnection { conn ->
                conn.usePrepared("DELETE FROM NostrEvent WHERE id = ?") { stmt ->
                    stmt.bindText(1, commitRow.id)
                    stmt.step()
                }
            }

            var followUpRan = false
            db.marmotEngine.registerFollowUp(legacyId) { followUpRan = true }

            // Cannot prove ownership without NostrEvent(commitRow.id), and must NOT fall through to
            // destructive cleanup when outboundBytes already validate cleanly.
            val sanitized = db.marmotEngine.sanitizeObligationForTest(
                obligation = legacyValidObligation,
                commitEventId = commitRow.id,
                resolveFromGateOnUnrecoverable = true,
            )
            kotlin.test.assertNull(sanitized)
            assertFalse(followUpRan)
            val preservedRow = assertNotNull(db.marmotCommitResultDao().getMarmotCommitRequestById(commitRow.id))
            kotlin.test.assertNull(preservedRow.deletedAt, "Preserved sole legacy row must not be marked deleted")
            val preservedSnapshot = assertNotNull(preservedRow.rejectedObligationBytes)
            assertTrue(preservedSnapshot.contentEquals(encodedSnapshot))
            assertEquals(
                mobi.giza.compose.database.model.GovernanceProposalStage.PUBLISHED,
                db.governanceProposalDao().getById(proposal.id)?.stage,
            )
        }

    @Test
    fun `a linked device is one member and one governance vote, and a non-last device can leave`(): Unit =
        runBlocking<Unit> {
            governedRoom(accountDevices = true)
            val joinedBefore = room().localParticipants.single { it.participant.participantPublicKey == dana.hex }.participant.joinedEpoch
            val deviceLeaf = danaAddsDevice()

            assertEquals(joinedBefore, room().localParticipants.single { it.participant.participantPublicKey == dana.hex }.participant.joinedEpoch)
            assertEquals(3, appGroup().members().size)
            assertEquals(setOf(userHex, dana.hex), appGroup().currentMemberIdentities())
            assertEquals(setOf(dana.hex), appGroup().currentAdminIdentities())
            assertEquals(2, Participant.fromMlsGroup(appGroup(), roomId, null).size)
            val prepared = GovernanceManager.prepare(appGroup(), routingId) { }
            assertEquals(setOf(userHex, dana.hex), prepared.postMembers)
            assertEquals(setOf(dana.hex), prepared.postAdmins)

            val removal = dana.manager.stageRemoveMembers(routingId, listOf(deviceLeaf))
            danaSays(
                OwnCommitEvent.KIND,
                commitEvent(removal.result).toJson(),
                OwnCommitEvent.assembleTags(roomId, appGroup().epoch),
            )
            dana.manager.installState(routingId, removal.pendingState)

            assertEquals(2, appGroup().members().size)
            assertEquals(setOf(userHex, dana.hex), appGroup().currentMemberIdentities())
            assertEquals(setOf(dana.hex), appGroup().currentAdminIdentities())
            assertEquals(2, Participant.fromMlsGroup(appGroup(), roomId, null).size)
        }

    @Test
    fun `membership reconciliation deletes duplicate account rows`(): Unit = runBlocking<Unit> {
        governedRoom(accountDevices = true)
        danaAddsDevice()
        val duplicate = Participant(participantPublicKey = dana.hex, chatRoomId = roomId, relayHint = null)
        db.participantDao().upsert(listOf(duplicate))

        MarmotInboundManager.processGroupMembershipChanges(
            database = db,
            localChatRoom = room(),
            mlsGroup = appGroup(),
            commitMembershipDelta = setOf(dana.hex),
            accountInternalDeviceChange = true,
            commitCreatedAt = null,
        )

        assertEquals(2, room().accountParticipants.size)
        val rows = db.participantDao().findParticipantsByChatRoomId(roomId)
        assertEquals(2, rows.size, rows.joinToString { "${it.id}:${it.participantPublicKey.take(8)}:${it.deletedAt}" })
        assertEquals(2, room().localParticipants.count { it.participant.deletedAt == null })
    }

    @Test
    fun `whole-account removal stages every leaf, not only the first matching leaf`(): Unit =
        runBlocking<Unit> {
            governedRoom(accountDevices = true)
            appIsAdmin()
            erinAddedSigned()
            val admins = dana.manager.stageAppDataUpdate(
                routingId,
                AdminPolicyV1.COMPONENT_ID,
                AdminPolicyV1.ofHex(listOf(dana.hex, userHex, erin.hex)).encode(),
            )
            danaCarries(statement(commitEvent(admins.result), GovernanceChange(admins = setOf(dana.hex, userHex, erin.hex)), appGroup().epoch))
            dana.manager.installState(routingId, admins.pendingState)
            danaAddsDevice()
            roomKeyHeldBy(listOf(dana.hex, userHex, erin.hex))

            db.marmotOutboundDao().removeMember(room(), dana.hex)
            val session = assertNotNull(db.frostSigningSessionDao().getLatestSessionForChatRoom(roomId, userHex)).id
            val proposal = db.governanceProposalDao().getBySession(session).single()
            val pending = com.vitorpamplona.mls.group.MlsGroup.restore(
                MlsGroupState.decodeTls(proposal.pendingStateHex.hexToByteArray()),
                MarmotGroupPolicy,
            )

            assertFalse(dana.hex in pending.currentMemberIdentities())
            assertEquals(setOf(userHex, erin.hex), pending.currentAdminIdentities())
            assertEquals(setOf(userHex, erin.hex), pending.currentMemberIdentities())
            assertEquals(2, Participant.fromMlsGroup(pending, roomId, null).size)
        }

    @Test
    fun `governed disband succeeds via GovernanceManager when disbanding account holds two device leaves`(): Unit =
        runBlocking<Unit> {
            governedRoom(accountDevices = true)
            appIsAdmin()
            // Enable GroupLifecycleV1 on the room so disbanding is a single governed commit.
            val (enableProp, enableSigned) = appProposes(GovernanceManager.enablingDisbanding)
            GovernanceManager.publish(db, enableProp, enableSigned)
            val enableCarrier = lastCarrier()
            val carriedEnable = assertIs<GroupEventResult.ApplicationMessage>(dana.inbound.processGroupEvent(enableCarrier))
            val enableStatement = assertNotNull(GovernanceCarrierEvent.statementOf(Event.fromJson(carriedEnable.innerEventJson)))
            dana.inbound.processGroupEvent(assertNotNull(mobi.giza.compose.nostr.frost.GovernanceEvents.innerCommitOf(enableStatement)))
            assertTrue(appGroup().currentGroupState().requires(com.vitorpamplona.marmot.appComponents.AppComponentIds.GROUP_LIFECYCLE_V1))

            // Give the local app account a second device leaf and deliver that commit to Dana.
            val userDevice2 = CurrentProfileGroupFactory.createKeyPackage(com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal(user))
            val (addResult, addObligationId) = db.marmotEngine.prepareGatedCommit(
                routingId = routingId,
                relays = listOf("wss://relay.example"),
                installImmediately = false,
            ) { manager, id ->
                manager.stageAddMember(id, userDevice2.keyPackage.toTlsBytes())
            }
            val addCommitEvent = db.marmotEngine.outbound.buildCommitEvent(
                routingId,
                addResult.framedCommitBytes,
                addResult.preCommitExporterSecret,
            ).signedEvent
            assertEquals(
                MarmotEngine.CommitApplyOutcome.APPLIED,
                db.marmotEngine.confirmPublished(assertNotNull(addObligationId)),
            )
            assertIs<GroupEventResult.CommitProcessed>(dana.inbound.processGroupEvent(addCommitEvent))
            assertEquals(3, appGroup().members().size)

            // GovernanceManager.propose(..., disbanding) must succeed even though user's second leaf is removed,
            // and GovernanceGate.admit must admit the resulting signed disband statement.
            roomKeyHeldBy(listOf(dana.hex, userHex))
            val preparedDisband = GovernanceManager.prepare(appGroup(), routingId, GovernanceManager.disbanding)
            val sessionId = GovernanceManager.propose(db, room(), userHex, propose = GovernanceManager.disbanding)
            assertEquals(1, db.governanceProposalDao().getBySession(sessionId).size)
            val disbandSigned = statement(preparedDisband.commitEvent, preparedDisband.change, preparedDisband.epoch)
            assertEquals(
                null,
                GovernanceGate.admit(dana.manager.getGroup(routingId)!!, roomId, disbandSigned).exceptionOrNull()?.message,
            )
        }

    @Test
    fun `GovernanceManager rejects partial Remove plus Add rotation and admits full-account Remove plus Add`(): Unit =
        runBlocking<Unit> {
            governedRoom(accountDevices = true)
            appIsAdmin()
            erinAddedSigned()
            roomKeyHeldBy(listOf(dana.hex, userHex))

            // Give non-admin Erin a second device leaf, synced to Dana and the local app.
            val erin2Bundle = CurrentProfileGroupFactory.createKeyPackage(erin.signer)
            val erinAddEpoch = appGroup().epoch
            val erinStagedAdd = erin.manager.stageAddMember(routingId, erin2Bundle.keyPackage.toTlsBytes())
            val erinAddCommit = erin.outbound.buildCommitEvent(
                routingId,
                erinStagedAdd.result.framedCommitBytes,
                erinStagedAdd.result.preCommitExporterSecret,
            ).signedEvent
            val erinAddCarrier = erin.outbound.buildGroupEventFromBytes(
                routingId,
                MarmotAppEvent.build(
                    pubKey = erin.hex,
                    kind = OwnCommitEvent.KIND,
                    content = erinAddCommit.toJson(),
                    createdAt = 1_700_000_018,
                    tags = OwnCommitEvent.assembleTags(roomId, erinAddEpoch),
                ).encodeToPayload(),
            ).signedEvent
            dana.inbound.processGroupEvent(erinAddCarrier)
            MarmotStandIn.storeInApp(db, user, erinAddCarrier)
            erin.manager.installState(routingId, erinStagedAdd.pendingState)
            dana.inbound.processGroupEvent(erinAddCommit)

            val erinLeaves = appGroup().members().mapNotNull { (idx, leaf) ->
                idx.takeIf { (leaf.credential as? com.vitorpamplona.mls.tree.Credential.Basic)?.identity?.toHexKey() == erin.hex }
            }.sorted()
            assertEquals(2, erinLeaves.size)
            val erinLeaf1 = erinLeaves[0]
            val erinLeaf2 = erinLeaves[1]

            val replacement = erin.makeBundle().keyPackage.toTlsBytes()
            val partialRefusal = assertFailsWith<IllegalStateException> {
                GovernanceManager.propose(db, room(), userHex) { copy ->
                    copy.proposeRemove(erinLeaf2)
                    copy.proposeAdd(replacement)
                }
            }
            assertEquals("A whole-account removal cannot leave a device behind", partialRefusal.message)

            val fullPrepared = GovernanceManager.prepare(appGroup(), routingId) { copy ->
                copy.proposeRemove(erinLeaf1)
                copy.proposeRemove(erinLeaf2)
                copy.proposeAdd(replacement)
            }
            val sessionId = GovernanceManager.propose(db, room(), userHex) { copy ->
                copy.proposeRemove(erinLeaf1)
                copy.proposeRemove(erinLeaf2)
                copy.proposeAdd(replacement)
            }
            assertEquals(1, db.governanceProposalDao().getBySession(sessionId).size)
            val signed = statement(fullPrepared.commitEvent, fullPrepared.change, fullPrepared.epoch)
            assertEquals(
                null,
                GovernanceGate.admit(dana.manager.getGroup(routingId)!!, roomId, signed).exceptionOrNull()?.message,
            )
        }

    @Test
    fun `removing the lowest-index device leaf preserves memberIncarnation and pending OFFER plus ACCEPT consent`(): Unit =
        runBlocking<Unit> {
            governedRoom(accountDevices = true)
            appIsAdmin()
            erinAddedSigned()
            roomKeyHeldBy(listOf(dana.hex, userHex))

            // Give Erin a second device leaf, synced to both Dana and the local app.
            val erin2Bundle = CurrentProfileGroupFactory.createKeyPackage(erin.signer)
            val erinAddEpoch = appGroup().epoch
            val erinStagedAdd = erin.manager.stageAddMember(routingId, erin2Bundle.keyPackage.toTlsBytes())
            val erinAddCommit = erin.outbound.buildCommitEvent(
                routingId,
                erinStagedAdd.result.framedCommitBytes,
                erinStagedAdd.result.preCommitExporterSecret,
            ).signedEvent
            val erinAddPayload = MarmotAppEvent.build(
                pubKey = erin.hex,
                kind = OwnCommitEvent.KIND,
                content = erinAddCommit.toJson(),
                createdAt = 1_700_000_020,
                tags = OwnCommitEvent.assembleTags(roomId, erinAddEpoch),
            ).encodeToPayload()
            val erinAddCarrier = erin.outbound.buildGroupEventFromBytes(routingId, erinAddPayload).signedEvent
            dana.inbound.processGroupEvent(erinAddCarrier)
            MarmotStandIn.storeInApp(db, user, erinAddCarrier)
            erin.manager.installState(routingId, erinStagedAdd.pendingState)
            dana.inbound.processGroupEvent(erinAddCommit)

            val erin2Manager = com.vitorpamplona.marmot.groups.MlsGroupManager(com.vitorpamplona.marmot.client.InMemoryMlsGroupStateStore())
            erin2Manager.processWelcome(assertNotNull(erinStagedAdd.result.welcomeBytes), erin2Bundle)
            val erinLeaves = appGroup().members().mapNotNull { (idx, leaf) ->
                idx.takeIf { (leaf.credential as? com.vitorpamplona.mls.tree.Credential.Basic)?.identity?.toHexKey() == erin.hex }
            }.sorted()
            assertEquals(2, erinLeaves.size)
            val lowestLeaf = erinLeaves[0]
            assertEquals(erin.manager.getGroup(routingId)!!.leafIndex, lowestLeaf)

            suspend fun erinJoinedEpoch(): Long =
                room().localParticipants.single { it.participant.participantPublicKey == erin.hex }.participant.joinedEpoch!!
            val initialJoinedEpoch = erinJoinedEpoch()
            val initialIncarnation = assertNotNull(PromotionManager.memberIncarnation(appGroup(), erin.hex, initialJoinedEpoch))
            assertTrue(initialIncarnation.startsWith("v3:account:"))

            val offerId = PromotionManager.offer(db, room(), userHex, erin.hex, user.privKey!!)
            assertEquals(offerId, PromotionManager.pendingOffer(db, roomId, erin.hex)?.id)

            // Remove Erin's lowest-index leaf from Erin's second device: unanswered OFFER must stay valid.
            val erin2Outbound = com.vitorpamplona.marmot.MarmotOutboundProcessor(erin2Manager)
            val removeLowEpoch = appGroup().epoch
            val removeLowStaged = erin2Manager.stageRemoveMembers(routingId, listOf(lowestLeaf))
            val removeLowCommit = erin2Outbound.buildCommitEvent(
                routingId,
                removeLowStaged.result.framedCommitBytes,
                removeLowStaged.result.preCommitExporterSecret,
            ).signedEvent
            val removeLowPayload = MarmotAppEvent.build(
                pubKey = erin.hex,
                kind = OwnCommitEvent.KIND,
                content = removeLowCommit.toJson(),
                createdAt = 1_700_000_021,
                tags = OwnCommitEvent.assembleTags(roomId, removeLowEpoch),
            ).encodeToPayload()
            val removeLowCarrier = erin2Outbound.buildGroupEventFromBytes(routingId, removeLowPayload).signedEvent
            dana.inbound.processGroupEvent(removeLowCarrier)
            MarmotStandIn.storeInApp(db, user, removeLowCarrier)
            erin2Manager.installState(routingId, removeLowStaged.pendingState)
            dana.inbound.processGroupEvent(removeLowCommit)

            assertEquals(initialJoinedEpoch, erinJoinedEpoch())
            assertEquals(initialIncarnation, PromotionManager.memberIncarnation(appGroup(), erin.hex, erinJoinedEpoch()))
            assertEquals(offerId, PromotionManager.pendingOffer(db, roomId, erin.hex)?.id)

            // Add a third device for Erin, record ACCEPT consent, then remove Erin's new lowest-index leaf:
            // ACCEPT consent MUST also remain valid across lowest-leaf removal.
            val erinHost = "02" + KeyPair().pubKey.toHexKey()
            db.marmotInnerEventDao().upsert(
                mobi.giza.compose.database.model.MarmotInnerEvent(
                    id = "c1".repeat(32),
                    publicKey = erin.hex,
                    kind = PromotionEvents.ACCEPT,
                    createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_022),
                    tags = PromotionEvents.acceptTags(
                        roomId,
                        offerId,
                        erinHost,
                        memberIncarnation = initialIncarnation,
                        offerEpoch = erinAddEpoch + 1,
                    ),
                    content = "",
                    chatRoomId = roomId,
                ),
            )
            assertEquals(1, PromotionManager.acceptedOffers(db, userHex).size)

            val erin3Bundle = CurrentProfileGroupFactory.createKeyPackage(erin.signer)
            val add3Staged = erin2Manager.stageAddMember(routingId, erin3Bundle.keyPackage.toTlsBytes())
            val add3Commit = erin2Outbound.buildCommitEvent(
                routingId,
                add3Staged.result.framedCommitBytes,
                add3Staged.result.preCommitExporterSecret,
            ).signedEvent
            val add3Carrier = erin2Outbound.buildGroupEventFromBytes(
                routingId,
                MarmotAppEvent.build(
                    pubKey = erin.hex,
                    kind = OwnCommitEvent.KIND,
                    content = add3Commit.toJson(),
                    createdAt = 1_700_000_023,
                    tags = OwnCommitEvent.assembleTags(roomId, appGroup().epoch),
                ).encodeToPayload(),
            ).signedEvent
            MarmotStandIn.storeInApp(db, user, add3Carrier)
            erin2Manager.installState(routingId, add3Staged.pendingState)
            dana.inbound.processGroupEvent(add3Carrier)
            dana.inbound.processGroupEvent(add3Commit)

            val erin3Manager = com.vitorpamplona.marmot.groups.MlsGroupManager(com.vitorpamplona.marmot.client.InMemoryMlsGroupStateStore())
            erin3Manager.processWelcome(assertNotNull(add3Staged.result.welcomeBytes), erin3Bundle)
            val erin3Outbound = com.vitorpamplona.marmot.MarmotOutboundProcessor(erin3Manager)
            val erin2Leaf = erin2Manager.getGroup(routingId)!!.leafIndex
            val remove2Staged = erin3Manager.stageRemoveMembers(routingId, listOf(erin2Leaf))
            val remove2Commit = erin3Outbound.buildCommitEvent(
                routingId,
                remove2Staged.result.framedCommitBytes,
                remove2Staged.result.preCommitExporterSecret,
            ).signedEvent
            val remove2Carrier = erin3Outbound.buildGroupEventFromBytes(
                routingId,
                MarmotAppEvent.build(
                    pubKey = erin.hex,
                    kind = OwnCommitEvent.KIND,
                    content = remove2Commit.toJson(),
                    createdAt = 1_700_000_024,
                    tags = OwnCommitEvent.assembleTags(roomId, appGroup().epoch),
                ).encodeToPayload(),
            ).signedEvent
            MarmotStandIn.storeInApp(db, user, remove2Carrier)

            assertEquals(initialJoinedEpoch, erinJoinedEpoch())
            assertEquals(initialIncarnation, PromotionManager.memberIncarnation(appGroup(), erin.hex, erinJoinedEpoch()))
            assertEquals(1, PromotionManager.acceptedOffers(db, userHex).size)
        }

    @Test
    fun `confirmPublished of a locally authored account-internal device commit preserves joinedEpoch and promotion OFFER plus ACCEPT`(): Unit =
        runBlocking<Unit> {
            governedRoom(accountDevices = true)
            val initialJoinedEpoch = assertNotNull(
                room().localParticipants.single { it.participant.participantPublicKey == userHex }.participant.joinedEpoch,
            )
            val initialIncarnation = assertNotNull(PromotionManager.memberIncarnation(appGroup(), userHex, initialJoinedEpoch))
            val offerId = "d1".repeat(32)
            db.marmotInnerEventDao().upsert(
                mobi.giza.compose.database.model.MarmotInnerEvent(
                    id = offerId,
                    publicKey = dana.hex,
                    kind = PromotionEvents.OFFER,
                    createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_030),
                    tags = arrayOf(
                        arrayOf("d", roomId),
                        arrayOf(PromotionEvents.TARGET_TAG, userHex),
                        arrayOf(PromotionEvents.OFFER_EPOCH_TAG, appGroup().epoch.toString()),
                        arrayOf(PromotionEvents.MEMBER_INCARNATION_TAG, initialIncarnation),
                    ),
                    content = "",
                    chatRoomId = roomId,
                ),
            )
            db.marmotInnerEventDao().upsert(
                mobi.giza.compose.database.model.MarmotInnerEvent(
                    id = "d2".repeat(32),
                    publicKey = userHex,
                    kind = PromotionEvents.ACCEPT,
                    createdAt = kotlin.time.Instant.fromEpochSeconds(1_700_000_031),
                    tags = PromotionEvents.acceptTags(
                        roomId,
                        offerId,
                        "02" + KeyPair().pubKey.toHexKey(),
                        memberIncarnation = initialIncarnation,
                        offerEpoch = appGroup().epoch,
                    ),
                    content = "",
                    chatRoomId = roomId,
                ),
            )

            // Locally author and confirm an account-internal device Add for the local account.
            val userDevice2 = CurrentProfileGroupFactory.createKeyPackage(com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal(user))
            val (_, obligationId) = db.marmotEngine.prepareGatedCommit(
                routingId = routingId,
                relays = listOf("wss://relay.example"),
                installImmediately = false,
            ) { manager, id ->
                manager.stageAddMember(id, userDevice2.keyPackage.toTlsBytes())
            }
            assertEquals(
                MarmotEngine.CommitApplyOutcome.APPLIED,
                db.marmotEngine.confirmPublished(assertNotNull(obligationId)),
            )

            val afterParticipant = room().localParticipants.single { it.participant.participantPublicKey == userHex }.participant
            assertEquals(initialJoinedEpoch, afterParticipant.joinedEpoch)
            val remainingPromoEvents = db.marmotInnerEventDao().getByChatRoomAndKinds(
                roomId,
                listOf(PromotionEvents.OFFER, PromotionEvents.ACCEPT),
            )
            assertEquals(setOf(offerId, "d2".repeat(32)), remainingPromoEvents.map { it.id }.toSet())
        }

    @Test
    fun `commitMembershipDeltaOrNull fails closed on undecryptable bytes and returns emptySet for non-commit`() = runBlocking {
        val legacyRoomId = "88".repeat(32)
        val created = MarmotGroupFactory.create(
            creator = user,
            roomId = legacyRoomId,
            name = "legacy-delta",
            description = null,
            adminPublicKeys = listOf(userHex),
            relays = listOf("wss://relay.example"),
            profile = mobi.giza.compose.nostr.MarmotProfile.LEGACY,
        )
        val priorState = created.group.saveState()

        // Corrupt framed bytes fail closed (null).
        assertEquals(null, GovernanceGate.commitMembershipDeltaOrNull(priorState, byteArrayOf(0x01, 0x02, 0x03)))

        // Valid encrypted non-commit application message returns emptySet (not null).
        val appBytes = created.group.encrypt("hello".encodeToByteArray())
        assertEquals(emptySet(), GovernanceGate.commitMembershipDeltaOrNull(priorState, appBytes))

        // GroupEvent with an unmatching outer key fails closed (null).
        val outerEncrypted = com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption.encrypt(
            mlsMessageBytes = appBytes,
            groupKey = created.group.exporterSecret(),
        )
        val groupEvent = NostrSignerSync(KeyPair()).sign<GroupEvent>(
            GroupEvent.build(outerEncrypted, created.routingId, createdAt = 1_800_000_000L),
        )
        assertEquals(
            emptySet(),
            GovernanceGate.commitMembershipDeltaOrNull(priorState, groupEvent, listOf(created.group.exporterSecret())),
        )
        assertEquals(
            null,
            GovernanceGate.commitMembershipDeltaOrNull(priorState, groupEvent, listOf(ByteArray(32) { 0x42 })),
        )
    }

    @Test
    fun `legacy inbound commit fences removed member before processGroupMembershipChanges runs`() = runBlocking {
        val legacyRoomId = "99".repeat(32)
        val peer1 = KeyPair()
        val peer2 = KeyPair()
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, peer1.pubKey.toHexKey(), "Peer1")
        MarmotStandIn.seedProfile(db, peer2.pubKey.toHexKey(), "Peer2")
        val created = MarmotGroupFactory.create(
            creator = user,
            roomId = legacyRoomId,
            name = "legacy-fence",
            description = null,
            adminPublicKeys = listOf(userHex, peer1.pubKey.toHexKey()),
            relays = listOf("wss://relay.example"),
            profile = mobi.giza.compose.nostr.MarmotProfile.LEGACY,
        )
        val kp1 = CurrentProfileGroupFactory.createKeyPackage(com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal(peer1))
        val kp2 = CurrentProfileGroupFactory.createKeyPackage(com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal(peer2))
        val addPeer1 = created.group.addMember(kp1.keyPackage.toTlsBytes())
        val peer1Group = com.vitorpamplona.mls.group.MlsGroup.processWelcome(
            welcomeBytes = assertNotNull(addPeer1.welcomeBytes),
            bundle = kp1,
            policy = MarmotGroupPolicy,
        )
        val addPeer2 = created.group.addMember(kp2.keyPackage.toTlsBytes())
        peer1Group.processFramedCommit(addPeer2.framedCommitBytes)

        val storedStateHex = created.group.saveState().encodeTls().toHex()
        assertNotNull(
            chatRepository.getOrCreateChatRoom(
                chatRoomId = legacyRoomId,
                activeUserPublicKey = userHex,
                relayHint = null,
                defaultSubject = "legacy-fence",
                description = null,
                mlsGroupState = storedStateHex,
            ),
        )
        chatRepository.recordMarmotRouting(chatRoomId = legacyRoomId, routingId = created.routingId)

        // Peer1 removes peer2 in a legacy commit; deliver it via NostrDao.
        val peer2Leaf = peer1Group.members().first { (_, leaf) ->
            (leaf.credential as com.vitorpamplona.mls.tree.Credential.Basic).identity.toHexKey() == peer2.pubKey.toHexKey()
        }.first
        val exporterSecret = created.group.exporterSecret()
        val commit = peer1Group.removeMember(peer2Leaf)
        val outer = com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption.encrypt(
            mlsMessageBytes = commit.framedCommitBytes,
            groupKey = exporterSecret,
        )
        val groupEvent = NostrSignerSync(KeyPair()).sign<GroupEvent>(
            GroupEvent.build(outer, created.routingId, createdAt = 1_800_000_100L),
        )
        var calledHook = false
        var peer2AdmittedAtHook: Boolean? = null
        MarmotInboundManager.beforeMembershipChangesForTest = { target ->
            if (target == legacyRoomId) {
                calledHook = true
                peer2AdmittedAtHook = runBlocking {
                    mobi.giza.compose.nostr.media.MembershipFence.shared.admit(legacyRoomId, peer2.pubKey.toHexKey()) { true }
                }
            }
        }
        try {
            db.nostrDao().storeNostrEvent(
                nostrEvent = mobi.giza.compose.database.model.NostrEvent(
                    id = groupEvent.id,
                    pubKey = groupEvent.pubKey,
                    kind = groupEvent.kind,
                    tags = groupEvent.tags,
                    content = groupEvent.content,
                    sig = groupEvent.sig,
                    createdAt = kotlin.time.Instant.fromEpochSeconds(groupEvent.createdAt),
                ),
                relayURL = "wss://relay.example",
                synchronizationRelayURLs = listOf("wss://relay.example"),
                level = 0,
                activeKeyPair = user,
            )
            assertTrue(calledHook, "expected beforeMembershipChangesForTest to run for legacy inbound commit")
            assertEquals(
                null,
                peer2AdmittedAtHook,
                "legacy inbound commit must fence removed member BEFORE processGroupMembershipChanges runs",
            )
        } finally {
            MarmotInboundManager.beforeMembershipChangesForTest = null
            mobi.giza.compose.nostr.media.MembershipFence.shared.membersAre(legacyRoomId, listOf(userHex, peer1.pubKey.toHexKey(), peer2.pubKey.toHexKey()))
        }
    }
}
