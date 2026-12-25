package mobi.giza.compose.managers

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room3.Room
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import com.vitorpamplona.marmot.appComponents.CurrentProfileGroupFactory
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.mls.messages.CommitResult
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.builder.getRoomDatabase
import mobi.giza.compose.database.model.BroadcastStatus
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.repository.DatabaseChatRepository
import mobi.giza.compose.database.repository.DatabaseMarmotRepository
import mobi.giza.compose.database.repository.DatabaseNostrRepository
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.frost.AddedMember
import mobi.giza.compose.nostr.frost.FrostSigningEvents
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.OwnCommitEvent
import mobi.giza.compose.nostr.frost.PromotionEvents
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.mls.tree.Credential
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import fr.acinq.phoenix.security.JvmKeyStore
import mobi.giza.compose.security.DatabaseSecretKeySource
import java.io.File

/**
 * Verifies automatic replay of out-of-order Marmot events when an epoch advances,
 * including clearing stale undecryptable placeholders for silent protocol payloads.
 */
class MarmotAutoReplayJvmTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val db: GizaDatabase = getRoomDatabase(Room.inMemoryDatabaseBuilder<GizaDatabase>())
    private val scope = CoroutineScope(Dispatchers.Default)
    private val marmotRepository = DatabaseMarmotRepository(db, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName)
    private val chatRepository = DatabaseChatRepository(db, scope)
    private val nostrRepository = DatabaseNostrRepository(db, scope)

    private val user = KeyPair()
    private val userHex = user.pubKey.toHexKey()
    private val publicUser = KeyPair(pubKey = user.pubKey)
    private val hostSeed = ByteArray(32) { 9 }
    private val dana = MarmotStandIn()
    private val roomKey = KeyPair()
    private val roomId = roomKey.pubKey.toHexKey()

    @AfterTest
    fun closeDb() {
        db.nostrDao().beforeProtocolDispatchForTest = null
        db.nostrDao().afterProtocolDispatchForTest = null
        db.nostrDao().beforeAutoReplaySweepForTest = null
        db.nostrDao().autoReplayCandidatesForTest = null
        MarmotInboundManager.beforeMembershipChangesForTest = null
        db.close()
    }

    private class RecordingRemoteSigner(
        private val delegate: NostrSignerInternal,
    ) : NostrSigner(delegate.pubKey) {
        var forbidCalls = true
        var failDecrypt = false
        var decryptions = 0

        override fun isWriteable(): Boolean = true
        override suspend fun <T : Event> sign(createdAt: Long, kind: Int, tags: Array<Array<String>>, content: String): T =
            delegate.sign(createdAt, kind, tags, content)
        override suspend fun nip04Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip04Encrypt(plaintext, toPublicKey)
        override suspend fun nip04Decrypt(ciphertext: String, fromPublicKey: HexKey): String = delegate.nip04Decrypt(ciphertext, fromPublicKey)
        override suspend fun nip44Encrypt(plaintext: String, toPublicKey: HexKey): String = delegate.nip44Encrypt(plaintext, toPublicKey)
        override suspend fun nip44Decrypt(ciphertext: String, fromPublicKey: HexKey): String {
            check(!forbidCalls) { "NIP-46 decrypt ran inside transactional indexing" }
            if (failDecrypt) throw RuntimeException("Amber offline")
            decryptions++
            return delegate.nip44Decrypt(ciphertext, fromPublicKey)
        }
        override suspend fun decryptZapEvent(event: ZapRequestEvent): PrivateZapEvent = delegate.decryptZapEvent(event)
        override suspend fun deriveKey(nonce: HexKey): HexKey = delegate.deriveKey(nonce)
        override suspend fun signPsbt(psbtHex: String): String = delegate.signPsbt(psbtHex)
        override fun hasForegroundSupport(): Boolean = true
    }

    private fun asNostrEvent(event: Event) = NostrEvent(
        id = event.id,
        pubKey = event.pubKey,
        kind = event.kind,
        tags = event.tags,
        content = event.content,
        sig = event.sig,
        createdAt = Instant.fromEpochSeconds(event.createdAt),
    )

    private fun localSigningIdentity(): Identity {
        val priv = PrivateKey(user.privKey!!)
        return Identity.signing(
            id = priv.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = priv,
            userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath {
                temporaryFolder.newFolder().resolve("user.preferences_pb").path.toPath()
            }),
            internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath {
                temporaryFolder.newFolder().resolve("internal.preferences_pb").path.toPath()
            }),
            hostKeySeed = hostSeed,
        )
    }

    private suspend fun setupRoom(governed: Boolean): String {
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        val targetRoomId = if (governed) roomId else ""
        val routingId = if (governed) {
            val keyed = MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId)
            dana.createGroup("governed", GovernanceMarker.describe(keyed, minimumAdmins = 1))
        } else {
            dana.createGroup("ungoverned")
        }
        val appRoomId = if (governed) roomId else routingId
        dana.inviteApp(db, marmotRepository, user, routingId, roomId = appRoomId)
        assertEquals(governed, GovernanceGate.isGoverned(db.marmotEngine.groupFor(routingId)!!))
        return if (targetRoomId.isNotEmpty()) appRoomId else routingId
    }

    private suspend fun commitAddPeer(routingId: String): Pair<CommitResult, com.vitorpamplona.mls.group.MlsGroupState> {
        val peerKeyPackage = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        val staged = dana.manager.stageAddMember(routingId, peerKeyPackage.toTlsBytes())
        return staged.result to staged.pendingState
    }

    private suspend fun commitPromotion(routingId: String): Pair<CommitResult, com.vitorpamplona.mls.group.MlsGroupState> {
        val staged = dana.manager.stageAppDataUpdate(
            routingId,
            AdminPolicyV1.COMPONENT_ID,
            AdminPolicyV1.ofHex(listOf(dana.hex, userHex)).encode(),
        )
        return staged.result to staged.pendingState
    }

    private fun statement(
        commit: GroupEvent,
        change: GovernanceChange,
        epoch: Long,
        createdAt: Long = 1_700_000_000,
        targetRoomKey: KeyPair = roomKey,
    ): Event = NostrSignerSync(targetRoomKey).signNormal<Event>(
        createdAt = createdAt,
        kind = GovernanceStatementEvent.KIND,
        tags = GovernanceStatementEvent.assembleTags(targetRoomKey.pubKey.toHexKey(), epoch, change, proposer = dana.hex),
        content = commit.toJson(),
    )

    private suspend fun wrapCarrier(
        routingId: String,
        statement: Event,
        createdAt: Long,
        targetRoomId: HexKey = roomId,
    ): GroupEvent {
        val payload = MarmotAppEvent.build(
            pubKey = dana.hex,
            kind = GovernanceCarrierEvent.KIND,
            content = statement.toJson(),
            createdAt = createdAt,
            tags = GovernanceCarrierEvent.assembleTags(targetRoomId),
        ).encodeToPayload()
        return dana.outbound.buildGroupEventFromBytes(routingId, payload).signedEvent
    }

    private suspend fun buildChatGroupEvent(routingId: String, text: String, createdAt: Long): GroupEvent {
        val payload = MarmotAppEvent.build(
            pubKey = dana.hex,
            kind = 9,
            content = text,
            createdAt = createdAt,
            tags = emptyArray(),
        ).encodeToPayload()
        return dana.outbound.buildGroupEventFromBytes(routingId, payload).signedEvent
    }

    private suspend fun buildFrostSignatureGroupEvent(routingId: String, createdAt: Long): GroupEvent {
        val payload = MarmotAppEvent.build(
            pubKey = dana.hex,
            kind = FrostSigningEvents.SIGNATURE,
            content = "00".repeat(64),
            createdAt = createdAt,
            tags = arrayOf(arrayOf("session", "a".repeat(64)), arrayOf("e", "b".repeat(64))),
        ).encodeToPayload()
        return dana.outbound.buildGroupEventFromBytes(routingId, payload).signedEvent
    }

    private suspend fun transcript(chatRoomId: String) =
        db.chatMessageDao().getChatMessagesByChatRoomId(chatRoomId).map { it.chatMessage }

    @Test
    fun `out-of-order epoch N+1 chat message auto-recovers when ungoverned commit arrives`() = runBlocking {
        val routingId = setupRoom(governed = false)
        val initialEpoch = db.marmotEngine.groupFor(routingId)!!.epoch

        val (commitResult, pendingState) = commitAddPeer(routingId)
        val commitEvent = dana.outbound.buildCommitEvent(
            routingId,
            commitResult.framedCommitBytes,
            commitResult.preCommitExporterSecret,
        ).signedEvent
        dana.manager.installState(routingId, pendingState)

        // Epoch N+1 message arrives BEFORE the N -> N+1 commit.
        val lateMsg = buildChatGroupEvent(routingId, "arrived before commit", createdAt = 1_700_000_010)
        MarmotStandIn.storeInApp(db, user, lateMsg)
        assertEquals(initialEpoch, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(1, transcript(routingId).count { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // Now the commit arrives; auto-replay must decrypt lateMsg without manual reindex.
        MarmotStandIn.storeInApp(db, user, commitEvent)

        assertEquals(initialEpoch + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        val lines = transcript(routingId)
        assertTrue(lines.none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(lines.any { it.messageType == ChatMessage.TYPE_MESSAGE && it.content == "arrived before commit" })
    }

    @Test
    fun `out-of-order silent FROST protocol message placeholder is cleared on governed commit arrival`() = runBlocking {
        val routingId = dana.createGroup(
            "governed",
            GovernanceMarker.describe(
                MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId),
                minimumAdmins = 1,
            ),
        )
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        dana.inviteApp(db, marmotRepository, user, routingId, roomId = roomId)

        val epoch = db.marmotEngine.groupFor(routingId)!!.epoch
        val (commitResult, pendingState) = commitPromotion(routingId)
        val commitEvent = dana.outbound.buildCommitEvent(
            routingId,
            commitResult.framedCommitBytes,
            commitResult.preCommitExporterSecret,
        ).signedEvent
        val carrierEvent = wrapCarrier(
            routingId,
            statement(commitEvent, GovernanceChange(admins = setOf(dana.hex, userHex)), epoch),
            createdAt = 1_700_000_001,
        )
        dana.manager.installState(routingId, pendingState)

        // Epoch N+1 silent FROST signature arrives before the governed carrier.
        val frostSig = buildFrostSignatureGroupEvent(routingId, createdAt = 1_700_000_002)
        MarmotStandIn.storeInApp(db, user, frostSig)
        assertEquals(1, transcript(roomId).count { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // Governed carrier arrives -> applies commit AND replays frostSig AND clears placeholder.
        MarmotStandIn.storeInApp(db, user, carrierEvent)

        assertEquals(epoch + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertTrue(transcript(roomId).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertNotNull(db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE)).singleOrNull())

        val report = db.nostrDao().reindexMarmotGroupEvents(roomId, user)
        assertEquals(0, report.failed)
    }

    @Test
    fun `multi-hop out-of-order governed chain recovers across epochs automatically`() = runBlocking {
        val routingId = dana.createGroup(
            "governed",
            GovernanceMarker.describe(
                MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId),
                minimumAdmins = 1,
            ),
        )
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        dana.inviteApp(db, marmotRepository, user, routingId, roomId = roomId)
        val epochN = db.marmotEngine.groupFor(routingId)!!.epoch

        // Build N -> N+1 governed carrier (admin promotion).
        val (commit1Result, state1) = commitPromotion(routingId)
        val commit1 = dana.outbound.buildCommitEvent(
            routingId,
            commit1Result.framedCommitBytes,
            commit1Result.preCommitExporterSecret,
        ).signedEvent
        val carrier1 = wrapCarrier(
            routingId,
            statement(commit1, GovernanceChange(admins = setOf(dana.hex, userHex)), epochN, createdAt = 1_700_000_001),
            createdAt = 1_700_000_002,
        )
        dana.manager.installState(routingId, state1)

        // Build (N+1) -> (N+2) governed carrier (member addition) + Epoch N+2 chat & FROST signature.
        val addedPeer = KeyPair()
        val addedPeerHex = addedPeer.pubKey.toHexKey()
        val addedPeerPkg = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(addedPeer)).keyPackage
        val staged2 = dana.manager.stageAddMember(routingId, addedPeerPkg.toTlsBytes())
        val commit2 = dana.outbound.buildCommitEvent(
            routingId,
            staged2.result.framedCommitBytes,
            staged2.result.preCommitExporterSecret,
        ).signedEvent
        val carrier2 = wrapCarrier(
            routingId,
            statement(
                commit2,
                GovernanceChange(adds = setOf(AddedMember(addedPeerHex, addedPeerPkg.reference().toHex()))),
                epochN + 1,
                createdAt = 1_700_000_003,
            ),
            createdAt = 1_700_000_004,
        )
        dana.manager.installState(routingId, staged2.pendingState)

        val msgEpoch2 = buildChatGroupEvent(routingId, "multi-hop chat", createdAt = 1_700_000_005)
        val frostEpoch2 = buildFrostSignatureGroupEvent(routingId, createdAt = 1_700_000_006)

        // Deliver Epoch N+2 messages and (N+1)->(N+2) carrier BEFORE N->(N+1) carrier.
        MarmotStandIn.storeInApp(db, user, msgEpoch2)
        MarmotStandIn.storeInApp(db, user, frostEpoch2)
        MarmotStandIn.storeInApp(db, user, carrier2)
        assertEquals(epochN, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(3, transcript(roomId).count { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // Deliver N->(N+1) carrier: must cascade to Epoch N+2 and recover all 3 out-of-order events.
        MarmotStandIn.storeInApp(db, user, carrier1)

        assertEquals(epochN + 2, db.marmotEngine.groupFor(routingId)!!.epoch)
        val lines = transcript(roomId)
        assertTrue(lines.none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(lines.any { it.messageType == ChatMessage.TYPE_MESSAGE && it.content == "multi-hop chat" })
        assertEquals(
            1,
            db.marmotInnerEventDao().getByChatRoomAndKinds(roomId, listOf(FrostSigningEvents.SIGNATURE)).size,
        )
    }

    @Test
    fun `confirming own outbound commit auto-replays peer epoch N+1 message that arrived first`() = runBlocking {
        val signedInRepo = DatabaseNostrRepository(db, scope, MutableStateFlow(localSigningIdentity()))
        val routingId = setupRoom(governed = false)
        // Promote app user to admin so it may author an Add commit.
        val (promoteResult, promoteState) = commitPromotion(routingId)
        dana.manager.installState(routingId, promoteState)
        MarmotStandIn.storeInApp(
            db,
            user,
            dana.outbound.buildCommitEvent(routingId, promoteResult.framedCommitBytes, promoteResult.preCommitExporterSecret).signedEvent,
        )
        val baseEpoch = db.marmotEngine.groupFor(routingId)!!.epoch

        val peer = KeyPair()
        val peerHex = peer.pubKey.toHexKey()
        MarmotStandIn.seedProfile(db, peerHex, "Peer")
        val peerPkg = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
        val room = db.chatRoomDao().findChatRoomById(routingId)!!
        chatRepository.inviteMember(
            room,
            peerHex,
            MarmotKeyPackage(
                id = peerHex,
                publicKey = peerHex,
                tlsEncodedMarmotKeyPackage = peerPkg.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            ),
        )
        val ourCommitNostr = db.nostrEventDao().getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .last { db.marmotCommitResultDao().getMarmotCommitRequestById(it.id) != null }
        val ourCommit = ourCommitNostr.toGroupEvent(userHex)!!

        // Relay echo gave Dana our commit while our own relay OK hasn't confirmed locally yet.
        dana.inbound.processGroupEvent(ourCommit)
        val lateMsg = buildChatGroupEvent(routingId, "peer sent before our OK", createdAt = 1_700_000_020)
        signedInRepo.saveNostrEvent(asNostrEvent(lateMsg), "wss://relay.example", listOf("wss://relay.example"), 0, user)
        assertEquals(baseEpoch, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(1, transcript(routingId).count { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // Now relay OK arrives for our staged commit -> must install AND auto-replay lateMsg.
        val req = db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(ourCommitNostr.id)!!
        signedInRepo.broadcastProcessed(req, BroadcastStatus.PUBLISHED)

        assertEquals(baseEpoch + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        val lines = transcript(routingId)
        assertTrue(lines.none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(lines.any { it.messageType == ChatMessage.TYPE_MESSAGE && it.content == "peer sent before our OK" })
    }

    @Test
    fun `remote signer auto-replays out-of-order direct message without NIP-46 calls inside transaction`() = runBlocking {
        val routingId = setupRoom(governed = false)
        val signer = RecordingRemoteSigner(NostrSignerInternal(user))
        val id = PrivateKey(user.privKey!!).publicKey().xOnly().toWalletId()
        val identity = Identity.remoteSigner(
            id = id,
            config = RemoteSignerConfig(
                userPublicKey = userHex,
                remoteSignerPublicKey = userHex,
                relays = listOf("wss://relay.example"),
                clientPrivateKey = PrivateKey(user.privKey!!),
                hostKeySeed = hostSeed,
            ),
            signer = signer,
            userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath {
                temporaryFolder.newFolder().resolve("user.preferences_pb").path.toPath()
            }),
            internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath {
                temporaryFolder.newFolder().resolve("internal.preferences_pb").path.toPath()
            }),
        )
        val remoteRepo = DatabaseNostrRepository(db, scope, MutableStateFlow(identity))

        val (commitResult, pendingState) = commitAddPeer(routingId)
        val commitEvent = dana.outbound.buildCommitEvent(
            routingId,
            commitResult.framedCommitBytes,
            commitResult.preCommitExporterSecret,
        ).signedEvent
        dana.manager.installState(routingId, pendingState)

        val now = TimeUtils.now()
        val wrap = MarmotDirectMessage.wrap(
            signer = dana.signer,
            recipientPublicKey = userHex,
            kind = ChatMessageEvent.KIND,
            createdAt = now,
            tags = emptyArray(),
            content = "secret from N+1",
        )
        val directMsg = dana.outbound.buildAppEvent(
            routingId,
            MarmotDirectMessage.envelope(dana.hex, userHex, wrap, now),
        ).signedEvent

        // Deliver directMsg before commit while NIP-46 calls are forbidden inside transaction.
        signer.forbidCalls = true
        remoteRepo.saveNostrEvent(asNostrEvent(directMsg), "wss://relay.example", listOf("wss://relay.example"), 0, publicUser)
        assertEquals(0, signer.decryptions)
        assertEquals(1, transcript(routingId).count { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // Deliver commit1 through DAO with forbidCalls = true:
        // auto-replay opens MLS outer layer inside tx with 0 NIP-46 calls and defers inner wrap.
        val storeOutcome = db.nostrDao().storeNostrEventWithOutcome(
            nostrEvent = asNostrEvent(commitEvent),
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = publicUser,
            preOpened = null,
            hostKeySeed = hostSeed,
            signer = signer,
        )
        assertEquals(0, signer.decryptions)
        assertEquals(1, storeOutcome.recoveredDirectMessages.size)

        // Complete outside transaction and mutex once NIP-46 calls are permitted.
        signer.forbidCalls = false
        remoteRepo.completeDirectMessageIfRemote(storeOutcome.recoveredDirectMessages.single(), publicUser, signer)

        val linesAfterFirstCommit = transcript(routingId)
        assertTrue(linesAfterFirstCommit.none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(linesAfterFirstCommit.any { it.messageType == ChatMessage.TYPE_DIRECT_MESSAGE && it.content == "secret from N+1" })
        assertEquals(2, signer.decryptions)

        // End-to-end repository saveNostrEvent path: another out-of-order DM recovered via completeStoreOutcomeAfterUnlock.
        val (commitResult2, pendingState2) = commitAddPeer(routingId)
        val commitEvent2 = dana.outbound.buildCommitEvent(
            routingId,
            commitResult2.framedCommitBytes,
            commitResult2.preCommitExporterSecret,
        ).signedEvent
        dana.manager.installState(routingId, pendingState2)

        val wrap2 = MarmotDirectMessage.wrap(
            signer = dana.signer,
            recipientPublicKey = userHex,
            kind = ChatMessageEvent.KIND,
            createdAt = now + 1,
            tags = emptyArray(),
            content = "secret from N+2",
        )
        val directMsg2 = dana.outbound.buildAppEvent(
            routingId,
            MarmotDirectMessage.envelope(dana.hex, userHex, wrap2, now + 1),
        ).signedEvent
        remoteRepo.saveNostrEvent(asNostrEvent(directMsg2), "wss://relay.example", listOf("wss://relay.example"), 0, publicUser)
        assertEquals(1, transcript(routingId).count { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        remoteRepo.saveNostrEvent(asNostrEvent(commitEvent2), "wss://relay.example", listOf("wss://relay.example"), 0, publicUser)
        val linesAfterSecondCommit = transcript(routingId)
        assertTrue(linesAfterSecondCommit.none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(linesAfterSecondCommit.any { it.messageType == ChatMessage.TYPE_DIRECT_MESSAGE && it.content == "secret from N+2" })
        assertEquals(4, signer.decryptions)
    }

    @Test
    fun `pre-join events and permanently undecryptable noise stay bounded`() = runBlocking {
        val bob = MarmotStandIn()
        val alice = MarmotStandIn()
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, alice.hex, "Alice")
        val routingId = alice.createGroup("guarded")
        val bobPkg = bob.makeBundle().keyPackage.toTlsBytes()
        alice.commitLocally(routingId) { alice.manager.addMember(routingId, bobPkg) }
        alice.inviteApp(db, marmotRepository, user, routingId)
        val joinedAt = db.chatRoomDao().findChatRoomById(routingId)!!.chatRoom.joinedGroupAt!!

        // Pre-join placeholder manually present before joinedAt must stay untouched.
        val preJoinId = "1".repeat(64)
        db.nostrEventDao().upsert(
            NostrEvent(
                id = preJoinId,
                pubKey = alice.hex,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", routingId)),
                content = "bad",
                sig = "0".repeat(128),
                createdAt = Instant.fromEpochSeconds(joinedAt.epochSeconds - 60),
            )
        )
        db.marmotGroupEventDao().upsert(
            mobi.giza.compose.database.model.MarmotGroupEvent(
                id = preJoinId,
                userPublicKey = userHex,
                publicKey = alice.hex,
                chatRoomId = routingId,
                signature = "0".repeat(128),
                encryptedContent = "bad",
                createdAt = Instant.fromEpochSeconds(joinedAt.epochSeconds - 60),
                expiresAt = null,
            )
        )
        db.chatMessageDao().upsert(
            ChatMessage(
                content = "Undecryptable Message",
                messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                chatRoomId = routingId,
                senderPublicKey = alice.hex,
                isUserMessage = false,
                giftWrapPayloadId = null,
                marmotGroupEventId = preJoinId,
                marmotInnerEventId = null,
                createdAt = Instant.fromEpochSeconds(joinedAt.epochSeconds - 60),
            )
        )

        // Permanently unreadable event from after join stays undecryptable cleanly without looping.
        val garbageId = "2".repeat(64)
        MarmotStandIn.storeInApp(
            db,
            user,
            GroupEvent(garbageId, alice.hex, joinedAt.epochSeconds + 10, arrayOf(arrayOf("h", routingId)), "not-valid-ciphertext", "0".repeat(128)),
        )

        // Trigger an ordinary epoch advance from Alice and confirm pre-join + garbage stay bounded.
        val aliceAdded = alice.commitLocally(routingId) {
            alice.manager.addMember(
                routingId,
                CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage.toTlsBytes(),
            )
        }
        val alicesCommit = alice.outbound.buildCommitEvent(
            routingId,
            aliceAdded.framedCommitBytes,
            aliceAdded.preCommitExporterSecret,
        ).signedEvent
        MarmotStandIn.storeInApp(db, user, alicesCommit)

        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, db.chatMessageDao().getChatMessagesByMarmotGroupEventId(preJoinId)!!.messageType)
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, db.chatMessageDao().getChatMessagesByMarmotGroupEventId(garbageId)!!.messageType)
    }

    @Test
    fun `newest permanent failures cannot starve an older recoverable event across epoch advances`() = runBlocking {
        val routingId = setupRoom(governed = false)
        val initialEpoch = db.marmotEngine.groupFor(routingId)!!.epoch
        val replayBase = db.chatRoomDao().findChatRoomById(routingId)!!.chatRoom.joinedGroupAt!!.epochSeconds + 10

        val (commitResult1, pendingState1) = commitAddPeer(routingId)
        val commitEvent1 = dana.outbound.buildCommitEvent(
            routingId,
            commitResult1.framedCommitBytes,
            commitResult1.preCommitExporterSecret,
        ).signedEvent
        dana.manager.installState(routingId, pendingState1)

        val (commitResult2, pendingState2) = commitAddPeer(routingId)
        val commitEvent2 = dana.outbound.buildCommitEvent(
            routingId,
            commitResult2.framedCommitBytes,
            commitResult2.preCommitExporterSecret,
        ).signedEvent
        dana.manager.installState(routingId, pendingState2)

        val recoverable = buildChatGroupEvent(routingId, "older recoverable message", createdAt = replayBase)
        MarmotStandIn.storeInApp(db, user, recoverable)

        val noiseIds = mutableSetOf<HexKey>()
        repeat(101) { index ->
            val id = index.toString(16).padStart(64, '0')
            val createdAt = Instant.fromEpochSeconds(replayBase + 100L + index)
            noiseIds += id
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = id,
                    pubKey = dana.hex,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", routingId)),
                    content = "not-valid-ciphertext-$index",
                    sig = "0".repeat(128),
                    createdAt = createdAt,
                )
            )
            db.marmotGroupEventDao().upsert(
                MarmotGroupEvent(
                    id = id,
                    userPublicKey = userHex,
                    publicKey = dana.hex,
                    chatRoomId = routingId,
                    signature = "0".repeat(128),
                    encryptedContent = "not-valid-ciphertext-$index",
                    createdAt = createdAt,
                    expiresAt = null,
                )
            )
            db.chatMessageDao().upsert(
                ChatMessage(
                    content = "Undecryptable Message",
                    messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                    chatRoomId = routingId,
                    senderPublicKey = dana.hex,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = id,
                    marmotInnerEventId = null,
                    createdAt = createdAt,
                )
            )
        }

        val candidatePages = mutableListOf<List<HexKey>>()
        db.nostrDao().autoReplayCandidatesForTest = { candidatePages.add(it) }

        MarmotStandIn.storeInApp(db, user, commitEvent1)

        assertEquals(initialEpoch + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(1, candidatePages.size)
        assertEquals(100, candidatePages.single().size)
        assertEquals(
            ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
            transcript(routingId).single { it.marmotGroupEventId == recoverable.id }.messageType,
        )

        MarmotStandIn.storeInApp(db, user, commitEvent2)

        assertEquals(initialEpoch + 2, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(2, candidatePages.size)
        assertTrue(candidatePages.all { it.size <= 100 })
        assertEquals(102, candidatePages.flatten().toSet().size)
        assertTrue(
            transcript(routingId).any {
                it.marmotGroupEventId == recoverable.id &&
                    it.messageType == ChatMessage.TYPE_MESSAGE &&
                    it.content == "older recoverable message"
            }
        )
        assertEquals(
            noiseIds.size,
            transcript(routingId).count {
                it.marmotGroupEventId in noiseIds && it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER
            },
        )
    }

    @Test
    fun `sustained older-than-cursor backfill cannot starve newly arrived recoverable events`() = runBlocking {
        val routingId = setupRoom(governed = false)
        val nowSeconds = TimeUtils.now()
        val room = db.chatRoomDao().findChatRoomById(routingId)!!.chatRoom
        db.chatRoomDao().upsert(room.copy(joinedGroupAt = Instant.fromEpochSeconds(nowSeconds - 3600)))

        val (c1, p1) = commitAddPeer(routingId)
        val commit1 = dana.outbound.buildCommitEvent(routingId, c1.framedCommitBytes, c1.preCommitExporterSecret).signedEvent
        dana.manager.installState(routingId, p1)

        val (c2, p2) = commitAddPeer(routingId)
        val commit2 = dana.outbound.buildCommitEvent(routingId, c2.framedCommitBytes, c2.preCommitExporterSecret).signedEvent
        dana.manager.installState(routingId, p2)

        // Built at epoch+2 BEFORE any epoch+3 commit so commit2 unlocks it.
        val freshRecoverable = buildChatGroupEvent(routingId, "newer legitimate arrival", createdAt = nowSeconds)

        suspend fun seedBackdatedNoise(prefix: String, count: Int, baseCreatedAt: Long) {
            repeat(count) { index ->
                val id = (prefix + index.toString(16).padStart(4, '0')).padEnd(64, 'a')
                val createdAt = Instant.fromEpochSeconds(baseCreatedAt - index)
                db.nostrEventDao().upsert(
                    NostrEvent(
                        id = id,
                        pubKey = dana.hex,
                        kind = GroupEvent.KIND,
                        tags = arrayOf(arrayOf("h", routingId)),
                        content = "backfill-$prefix-$index",
                        sig = "0".repeat(128),
                        createdAt = createdAt,
                    )
                )
                db.marmotGroupEventDao().upsert(
                    MarmotGroupEvent(
                        id = id,
                        userPublicKey = userHex,
                        publicKey = dana.hex,
                        chatRoomId = routingId,
                        signature = "0".repeat(128),
                        encryptedContent = "backfill-$prefix-$index",
                        createdAt = createdAt,
                        expiresAt = null,
                    )
                )
                db.chatMessageDao().upsert(
                    ChatMessage(
                        content = "Undecryptable Message",
                        messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                        chatRoomId = routingId,
                        senderPublicKey = dana.hex,
                        isUserMessage = false,
                        giftWrapPayloadId = null,
                        marmotGroupEventId = id,
                        marmotInnerEventId = null,
                        createdAt = createdAt,
                    )
                )
            }
        }

        // Seed initial 110 backdated failures (T-500..T-609) -> Epoch 1 establishes an active cursor.
        seedBackdatedNoise("11", count = 110, baseCreatedAt = nowSeconds - 500)
        val candidatePages = mutableListOf<List<HexKey>>()
        db.nostrDao().autoReplayCandidatesForTest = { candidatePages.add(it) }

        MarmotStandIn.storeInApp(db, user, commit1)
        assertEquals(1, candidatePages.size)
        assertEquals(100, candidatePages[0].size)

        // Sustained older-than-cursor backfill (100 rows older than cursor) + legitimate newer arrival (at nowSeconds).
        seedBackdatedNoise("22", count = 100, baseCreatedAt = nowSeconds - 700)
        MarmotStandIn.storeInApp(db, user, freshRecoverable)
        seedBackdatedNoise("33", count = 100, baseCreatedAt = nowSeconds - 900)

        MarmotStandIn.storeInApp(db, user, commit2)

        assertEquals(2, candidatePages.size)
        assertTrue(candidatePages.all { it.size <= 100 })
        assertTrue(freshRecoverable.id in candidatePages[1], "Fresh recoverable arrival must not be starved behind backdated backfill")
        assertTrue(
            transcript(routingId).any {
                it.marmotGroupEventId == freshRecoverable.id &&
                    it.messageType == ChatMessage.TYPE_MESSAGE &&
                    it.content == "newer legitimate arrival"
            }
        )
    }

    @Test
    fun `exact 100-row backlog page does not waste the next recovery trigger`() = runBlocking {
        val routingId = setupRoom(governed = false)
        val nowSeconds = TimeUtils.now()
        val room = db.chatRoomDao().findChatRoomById(routingId)!!.chatRoom
        db.chatRoomDao().upsert(room.copy(joinedGroupAt = Instant.fromEpochSeconds(nowSeconds - 3600)))

        val (c1, p1) = commitAddPeer(routingId)
        val commit1 = dana.outbound.buildCommitEvent(routingId, c1.framedCommitBytes, c1.preCommitExporterSecret).signedEvent
        dana.manager.installState(routingId, p1)

        val (c2, p2) = commitAddPeer(routingId)
        val commit2 = dana.outbound.buildCommitEvent(routingId, c2.framedCommitBytes, c2.preCommitExporterSecret).signedEvent
        dana.manager.installState(routingId, p2)

        repeat(100) { index ->
            val id = ("99" + index.toString(16).padStart(4, '0')).padEnd(64, 'b')
            val createdAt = Instant.fromEpochSeconds(nowSeconds - 1000 + index)
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = id,
                    pubKey = dana.hex,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", routingId)),
                    content = "exact-100-$index",
                    sig = "0".repeat(128),
                    createdAt = createdAt,
                )
            )
            db.marmotGroupEventDao().upsert(
                MarmotGroupEvent(
                    id = id,
                    userPublicKey = userHex,
                    publicKey = dana.hex,
                    chatRoomId = routingId,
                    signature = "0".repeat(128),
                    encryptedContent = "exact-100-$index",
                    createdAt = createdAt,
                    expiresAt = null,
                )
            )
            db.chatMessageDao().upsert(
                ChatMessage(
                    content = "Undecryptable Message",
                    messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                    chatRoomId = routingId,
                    senderPublicKey = dana.hex,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = id,
                    marmotInnerEventId = null,
                    createdAt = createdAt,
                )
            )
        }

        val candidatePages = mutableListOf<List<HexKey>>()
        db.nostrDao().autoReplayCandidatesForTest = { candidatePages.add(it) }

        MarmotStandIn.storeInApp(db, user, commit1)
        assertEquals(1, candidatePages.size)
        assertEquals(100, candidatePages[0].size)

        val arrivedAfterFullPage = buildChatGroupEvent(routingId, "recovered immediately", createdAt = nowSeconds)
        MarmotStandIn.storeInApp(db, user, arrivedAfterFullPage)
        MarmotStandIn.storeInApp(db, user, commit2)

        assertEquals(2, candidatePages.size)
        assertTrue(arrivedAfterFullPage.id in candidatePages[1])
        assertTrue(
            transcript(routingId).any {
                it.marmotGroupEventId == arrivedAfterFullPage.id &&
                    it.messageType == ChatMessage.TYPE_MESSAGE &&
                    it.content == "recovered immediately"
            }
        )
    }

    @Test
    fun `auto-replay does not run or close an open convergence pass`() = runBlocking {
        val alice = MarmotStandIn()
        val bob = MarmotStandIn()
        MarmotStandIn.seedProfile(db, userHex, "us")
        val routingId = alice.createGroup("forked")
        val bobPkg = bob.makeBundle()
        val addBob = alice.commitLocally(routingId) { alice.manager.addMember(routingId, bobPkg.keyPackage.toTlsBytes()) }
        bob.manager.processWelcome(assertNotNull(addBob.welcomeBytes), bobPkg).also { (_, id) -> bob.inbound.trackGroup(id) }
        alice.commitLocally(routingId) {
            val staged = alice.manager.stageAppDataUpdate(
                routingId,
                AdminPolicyV1.COMPONENT_ID,
                AdminPolicyV1.of(listOf(alice.keyPair.pubKey, bob.keyPair.pubKey)).encode(),
            )
            alice.manager.installState(routingId, staged.pendingState)
            staged.result
        }
        bob.inbound.processGroupEvent(alice.lastCommitEvent(routingId))
        alice.inviteApp(db, marmotRepository, user, routingId)
        bob.inbound.processGroupEvent(alice.lastCommitEvent(routingId))

        // Fork at the shared epoch: Alice and Bob each add a peer.
        val peerX = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        val peerY = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(KeyPair())).keyPackage
        alice.commitLocally(routingId) { alice.manager.addMember(routingId, peerX.toTlsBytes()) }
        bob.commitLocally(routingId) { bob.manager.addMember(routingId, peerY.toTlsBytes()) }

        // Deliver Alice's commit, Bob's conflicting commit (opens convergence pass), and a message on Alice's fork.
        MarmotStandIn.storeInApp(db, user, alice.lastCommitEvent(routingId))
        MarmotStandIn.storeInApp(db, user, bob.lastCommitEvent(routingId))
        assertTrue(db.marmotEngine.inbound.openConvergencePasses().containsKey(routingId))
        assertFalse(db.marmotEngine.inbound.convergenceStatus(routingId).allowsOutboundWork)

        // Calling autoReplayUnresolvedMarmotGroupEvents directly while forked must leave pass open.
        val deferred = db.nostrDao().autoReplayUnresolvedMarmotGroupEvents(routingId, user)
        assertTrue(deferred.isEmpty())
        assertTrue(db.marmotEngine.inbound.openConvergencePasses().containsKey(routingId))
        assertFalse(db.marmotEngine.inbound.convergenceStatus(routingId).allowsOutboundWork)
    }

    @Test
    fun `keyless or mismatched identity skips auto-replay and preserves deferred DMs`() = runBlocking {
        val routingId = setupRoom(governed = false)
        val (promoteResult, promoteState) = commitPromotion(routingId)
        dana.manager.installState(routingId, promoteState)
        MarmotStandIn.storeInApp(
            db,
            user,
            dana.outbound.buildCommitEvent(routingId, promoteResult.framedCommitBytes, promoteResult.preCommitExporterSecret).signedEvent,
        )
        val baseEpoch = db.marmotEngine.groupFor(routingId)!!.epoch

        val peer = KeyPair()
        val peerHex = peer.pubKey.toHexKey()
        MarmotStandIn.seedProfile(db, peerHex, "Peer")
        val peerPkg = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
        chatRepository.inviteMember(
            db.chatRoomDao().findChatRoomById(routingId)!!,
            peerHex,
            MarmotKeyPackage(
                id = peerHex,
                publicKey = peerHex,
                tlsEncodedMarmotKeyPackage = peerPkg.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            ),
        )
        val ourCommitNostr = db.nostrEventDao().getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .last { db.marmotCommitResultDao().getMarmotCommitRequestById(it.id) != null }
        dana.inbound.processGroupEvent(ourCommitNostr.toGroupEvent(userHex)!!)

        val now = TimeUtils.now()
        val wrap = MarmotDirectMessage.wrap(
            signer = dana.signer,
            recipientPublicKey = userHex,
            kind = ChatMessageEvent.KIND,
            createdAt = now,
            tags = emptyArray(),
            content = "must not become unreadable",
        )
        val dmEvent = dana.outbound.buildAppEvent(
            routingId,
            MarmotDirectMessage.envelope(dana.hex, userHex, wrap, now),
        ).signedEvent
        nostrRepository.saveNostrEvent(asNostrEvent(dmEvent), "wss://relay.example", listOf("wss://relay.example"), 0, publicUser)
        assertEquals(1, transcript(routingId).count { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // Confirm own commit with activeIdentity == null (nostrRepository):
        // commit installs epoch, but keyless auto-replay skips instead of losing the DM.
        val req = db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(ourCommitNostr.id)!!
        nostrRepository.broadcastProcessed(req, BroadcastStatus.PUBLISHED)
        assertEquals(baseEpoch + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        val afterConfirm = transcript(routingId).single { it.marmotGroupEventId == dmEvent.id }
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, afterConfirm.messageType)

        // Direct keyless store at Epoch N+1 also defers an inbound DM for userHex instead of marking Unreadable.
        val wrap2 = MarmotDirectMessage.wrap(
            signer = dana.signer,
            recipientPublicKey = userHex,
            kind = ChatMessageEvent.KIND,
            createdAt = now + 1,
            tags = emptyArray(),
            content = "keyless defer stays recoverable",
        )
        val dmEvent2 = dana.outbound.buildAppEvent(
            routingId,
            MarmotDirectMessage.envelope(dana.hex, userHex, wrap2, now + 1),
        ).signedEvent
        MarmotStandIn.storeInApp(db, publicUser, dmEvent2)
        val deferred2 = transcript(routingId).single { it.marmotGroupEventId == dmEvent2.id }
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, deferred2.messageType)

        // When the real identity later runs reopenInbox (startup drain), both DMs recover cleanly.
        val signedInRepo = DatabaseNostrRepository(db, scope, MutableStateFlow(localSigningIdentity()))
        signedInRepo.reopenInbox(user)

        val lines = transcript(routingId)
        assertTrue(lines.none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(lines.any { it.messageType == ChatMessage.TYPE_DIRECT_MESSAGE && it.content == "must not become unreadable" })
        assertTrue(lines.any { it.messageType == ChatMessage.TYPE_DIRECT_MESSAGE && it.content == "keyless defer stays recoverable" })
    }

    @Test
    fun `duplicate broadcastProcessed after PUBLISHED also drains unresolved outer events`() = runBlocking {
        val routingId = setupRoom(governed = false)
        val (promoteResult, promoteState) = commitPromotion(routingId)
        dana.manager.installState(routingId, promoteState)
        MarmotStandIn.storeInApp(
            db,
            user,
            dana.outbound.buildCommitEvent(routingId, promoteResult.framedCommitBytes, promoteResult.preCommitExporterSecret).signedEvent,
        )

        val peer = KeyPair()
        val peerHex = peer.pubKey.toHexKey()
        MarmotStandIn.seedProfile(db, peerHex, "Peer")
        val peerPkg = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
        chatRepository.inviteMember(
            db.chatRoomDao().findChatRoomById(routingId)!!,
            peerHex,
            MarmotKeyPackage(
                id = peerHex,
                publicKey = peerHex,
                tlsEncodedMarmotKeyPackage = peerPkg.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            ),
        )
        val ourCommitNostr = db.nostrEventDao().getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .last { db.marmotCommitResultDao().getMarmotCommitRequestById(it.id) != null }
        dana.inbound.processGroupEvent(ourCommitNostr.toGroupEvent(userHex)!!)

        val lateMsg = buildChatGroupEvent(routingId, "drained on duplicate OK", createdAt = 1_700_000_030)
        nostrRepository.saveNostrEvent(asNostrEvent(lateMsg), "wss://relay.example", listOf("wss://relay.example"), 0, user)

        // First OK arrives while activeIdentity is null -> installs commit & marks PUBLISHED without replay.
        val req = db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(ourCommitNostr.id)!!
        nostrRepository.broadcastProcessed(req, BroadcastStatus.PUBLISHED)
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, transcript(routingId).single { it.marmotGroupEventId == lateMsg.id }.messageType)

        // Second/duplicate OK arrives once signed-in -> must still drain lateMsg.
        val signedInRepo = DatabaseNostrRepository(db, scope, MutableStateFlow(localSigningIdentity()))
        signedInRepo.broadcastProcessed(req, BroadcastStatus.PUBLISHED)
        val lines = transcript(routingId)
        assertTrue(lines.none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(lines.any { it.messageType == ChatMessage.TYPE_MESSAGE && it.content == "drained on duplicate OK" })
    }

    @Test
    fun `deferred remote DM placeholder survives failed completion followed by epoch advance and reindex`() = runBlocking {
        val routingId = setupRoom(governed = false)
        val signer = RecordingRemoteSigner(NostrSignerInternal(user))
        val priv = PrivateKey(user.privKey!!)
        val identity = Identity.remoteSigner(
            id = priv.publicKey().xOnly().toWalletId(),
            config = RemoteSignerConfig(
                userPublicKey = userHex,
                remoteSignerPublicKey = userHex,
                relays = listOf("wss://relay.example"),
                clientPrivateKey = priv,
                hostKeySeed = hostSeed,
            ),
            signer = signer,
            userPrefs = UserPrefs(PreferenceDataStoreFactory.createWithPath {
                temporaryFolder.newFolder().resolve("user.preferences_pb").path.toPath()
            }),
            internalPrefs = InternalPrefs(PreferenceDataStoreFactory.createWithPath {
                temporaryFolder.newFolder().resolve("internal.preferences_pb").path.toPath()
            }),
        )
        val remoteRepo = DatabaseNostrRepository(db, scope, MutableStateFlow(identity))

        val (commit1Result, commit1State) = commitAddPeer(routingId)
        val commit1 = dana.outbound.buildCommitEvent(
            routingId,
            commit1Result.framedCommitBytes,
            commit1Result.preCommitExporterSecret,
        ).signedEvent
        dana.manager.installState(routingId, commit1State)

        val now = TimeUtils.now()
        val wrap = MarmotDirectMessage.wrap(
            signer = dana.signer,
            recipientPublicKey = userHex,
            kind = ChatMessageEvent.KIND,
            createdAt = now,
            tags = emptyArray(),
            content = "survives failed reindex",
        )
        val dmEvent = dana.outbound.buildAppEvent(
            routingId,
            MarmotDirectMessage.envelope(dana.hex, userHex, wrap, now),
        ).signedEvent

        // Deliver DM out of order first, then fail remote NIP-46 decryption when commit1 unlocks MLS outer layer.
        signer.forbidCalls = false
        signer.failDecrypt = true
        remoteRepo.saveNostrEvent(asNostrEvent(dmEvent), "wss://relay.example", listOf("wss://relay.example"), 0, publicUser)
        remoteRepo.saveNostrEvent(asNostrEvent(commit1), "wss://relay.example", listOf("wss://relay.example"), 0, publicUser)

        assertEquals(1, db.nostrDao().deferredRemoteDirectMessages(routingId).size)
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, transcript(routingId).single { it.marmotGroupEventId == dmEvent.id }.messageType)

        // Advance another epoch and run reindex while signer is still offline:
        // Error/Duplicate replay of the outer event must NOT delete the deferred DM marker.
        val (commit2Result, commit2State) = commitAddPeer(routingId)
        val commit2 = dana.outbound.buildCommitEvent(
            routingId,
            commit2Result.framedCommitBytes,
            commit2Result.preCommitExporterSecret,
        ).signedEvent
        dana.manager.installState(routingId, commit2State)
        remoteRepo.saveNostrEvent(asNostrEvent(commit2), "wss://relay.example", listOf("wss://relay.example"), 0, publicUser)
        db.nostrDao().reindexMarmotGroupEvents(routingId, publicUser, hostSeed, signer)

        assertEquals(1, db.nostrDao().deferredRemoteDirectMessages(routingId).size)
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, transcript(routingId).single { it.marmotGroupEventId == dmEvent.id }.messageType)

        // Once signer recovers, reindex decrypts the deferred DM cleanly.
        signer.failDecrypt = false
        val recoveryReport = db.nostrDao().reindexMarmotGroupEvents(routingId, publicUser, hostSeed, signer)
        assertEquals(0, recoveryReport.failed)
        val recovered = transcript(routingId).single { it.marmotGroupEventId == dmEvent.id }
        assertEquals(ChatMessage.TYPE_DIRECT_MESSAGE, recovered.messageType)
        assertEquals("survives failed reindex", recovered.content)
    }

    @Test
    fun `first-ingestion protocol dispatch failure persists event and marker durably and recovers on sweep`() = runBlocking {
        val routingId = setupRoom(governed = false)
        var shouldThrow = true
        db.nostrDao().beforeProtocolDispatchForTest = { event ->
            if (shouldThrow && event.kind == FrostSigningEvents.SIGNATURE) {
                throw IllegalStateException("simulated transient handler error")
            }
        }

        val frostSig = buildFrostSignatureGroupEvent(routingId, createdAt = 1_700_000_050)
        nostrRepository.saveNostrEvent(asNostrEvent(frostSig), "wss://relay.example", listOf("wss://relay.example"), 0, user)

        // Transaction committed durably: event, inner event, and unresolved marker are all present.
        assertNotNull(db.nostrEventDao().getNostrEventById(frostSig.id))
        assertEquals(1, db.marmotInnerEventDao().getByChatRoomAndKinds(routingId, listOf(FrostSigningEvents.SIGNATURE)).size)
        val firstMarker = transcript(routingId).single { it.marmotGroupEventId == frostSig.id }
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, firstMarker.messageType)
        assertNotNull(firstMarker.marmotInnerEventId)

        // Reindex while handler still fails must keep it failed (not recovered) and retain the marker.
        val failedReport = db.nostrDao().reindexMarmotGroupEvents(routingId, user)
        assertEquals(0, failedReport.recovered)
        assertEquals(1, failedReport.failed)
        assertEquals(
            ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
            transcript(routingId).single { it.marmotGroupEventId == frostSig.id }.messageType,
        )

        // Once transient failure clears, reindex retries the stored inner event and clears the marker.
        shouldThrow = false
        val recoveredReport = db.nostrDao().reindexMarmotGroupEvents(routingId, user)
        assertEquals(1, recoveredReport.recovered)
        assertEquals(0, recoveredReport.failed)
        assertTrue(transcript(routingId).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
    }

    @Test
    fun `stored protocol marker replay rejects mismatched bindings or tampered hash and waits for host seed`(): Unit = runBlocking {
        val routingId = setupRoom(governed = false)
        val joinedAt = db.chatRoomDao().findChatRoomById(routingId)!!.chatRoom.joinedGroupAt!!
        val createdAt = joinedAt.epochSeconds + 10
        var dispatched = 0
        db.nostrDao().beforeProtocolDispatchForTest = { dispatched++ }

        suspend fun seedBoundProtocolMarker(
            groupId: HexKey,
            innerId: HexKey,
            innerPubKey: HexKey,
            innerRoomId: String,
            markerRoomId: String = routingId,
            markerSender: HexKey = dana.hex,
            kind: Int = FrostSigningEvents.SIGNATURE,
            tags: Array<Array<String>> = arrayOf(arrayOf("session", "a".repeat(64)), arrayOf("e", "b".repeat(64))),
        ) {
            db.nostrEventDao().upsert(
                NostrEvent(
                    id = groupId,
                    pubKey = dana.hex,
                    kind = GroupEvent.KIND,
                    tags = arrayOf(arrayOf("h", routingId)),
                    content = "opaque-outer",
                    sig = "0".repeat(128),
                    createdAt = Instant.fromEpochSeconds(createdAt),
                ),
            )
            db.marmotGroupEventDao().upsert(
                MarmotGroupEvent(
                    id = groupId,
                    userPublicKey = userHex,
                    publicKey = dana.hex,
                    chatRoomId = markerRoomId,
                    signature = "0".repeat(128),
                    encryptedContent = "opaque-outer",
                    createdAt = Instant.fromEpochSeconds(createdAt),
                    expiresAt = null,
                ),
            )
            db.marmotInnerEventDao().upsert(
                MarmotInnerEvent(
                    id = innerId,
                    publicKey = innerPubKey,
                    chatRoomId = innerRoomId,
                    kind = kind,
                    tags = tags,
                    content = "",
                    marmotGroupEventId = groupId,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                ),
            )
            db.chatMessageDao().upsert(
                ChatMessage(
                    content = "Undecryptable Message",
                    messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                    chatRoomId = markerRoomId,
                    senderPublicKey = markerSender,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = groupId,
                    marmotInnerEventId = innerId,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                ),
            )
        }

        val badSenderGroup = "31".repeat(32)
        val badSenderTags = arrayOf(arrayOf("session", "c".repeat(64)), arrayOf("e", "d".repeat(64)))
        val badSenderInner = EventHasher.hashId(dana.hex, createdAt, FrostSigningEvents.SIGNATURE, badSenderTags, "")
        seedBoundProtocolMarker(
            groupId = badSenderGroup,
            innerId = badSenderInner,
            innerPubKey = dana.hex,
            innerRoomId = routingId,
            markerSender = userHex,
            tags = badSenderTags,
        )

        val badHashGroup = "32".repeat(32)
        seedBoundProtocolMarker(
            groupId = badHashGroup,
            innerId = "ef".repeat(32),
            innerPubKey = dana.hex,
            innerRoomId = routingId,
        )

        val crossGroupOuter = "33".repeat(32)
        val otherOuter = "34".repeat(32)
        val crossTags = arrayOf(arrayOf("session", "e".repeat(64)), arrayOf("e", "f".repeat(64)))
        val crossInner = EventHasher.hashId(dana.hex, createdAt, FrostSigningEvents.SIGNATURE, crossTags, "")
        seedBoundProtocolMarker(
            groupId = otherOuter,
            innerId = crossInner,
            innerPubKey = dana.hex,
            innerRoomId = routingId,
        )
        // Point crossGroupOuter's marker at otherOuter's inner event (group mismatch).
        db.nostrEventDao().upsert(
            NostrEvent(
                id = crossGroupOuter,
                pubKey = dana.hex,
                kind = GroupEvent.KIND,
                tags = arrayOf(arrayOf("h", routingId)),
                content = "opaque-outer",
                sig = "0".repeat(128),
                createdAt = Instant.fromEpochSeconds(createdAt),
            ),
        )
        db.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = crossGroupOuter,
                userPublicKey = userHex,
                publicKey = dana.hex,
                chatRoomId = routingId,
                signature = "0".repeat(128),
                encryptedContent = "opaque-outer",
                createdAt = Instant.fromEpochSeconds(createdAt),
                expiresAt = null,
            ),
        )
        db.chatMessageDao().upsert(
            ChatMessage(
                content = "Undecryptable Message",
                messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                chatRoomId = routingId,
                senderPublicKey = dana.hex,
                isUserMessage = false,
                giftWrapPayloadId = null,
                marmotGroupEventId = crossGroupOuter,
                marmotInnerEventId = crossInner,
                createdAt = Instant.fromEpochSeconds(createdAt),
            ),
        )

        // DKG ritual marker: must NOT be cleared when effectiveHostSeed == null (remote signer without host seed).
        val dkgTags = DkgRitualEvents.assembleTags(sessionId = "5e55".repeat(16))
        val dkgPayload = MarmotAppEvent.build(
            pubKey = dana.hex,
            kind = DkgRitualEvents.PROPOSAL,
            content = "{}",
            createdAt = createdAt + 1,
            tags = dkgTags,
        ).encodeToPayload()
        val dkgOuter = dana.outbound.buildGroupEventFromBytes(routingId, dkgPayload).signedEvent
        var throwOnce = true
        db.nostrDao().beforeProtocolDispatchForTest = { event ->
            if (event.kind == DkgRitualEvents.PROPOSAL && throwOnce) {
                throw IllegalStateException("simulated transient DKG handler failure")
            }
            dispatched++
        }
        nostrRepository.saveNostrEvent(asNostrEvent(dkgOuter), "wss://relay.example", listOf("wss://relay.example"), 0, user)
        assertNotNull(db.chatMessageDao().getChatMessagesByMarmotGroupEventId(dkgOuter.id))

        throwOnce = false
        dispatched = 0
        val signer = RecordingRemoteSigner(NostrSignerInternal(user))
        // Replay with publicUser + signer + hostKeySeed = null: none of the 4 bound/hash/DKG markers may dispatch or clear.
        db.nostrDao().reindexMarmotGroupEvents(routingId, publicUser, hostKeySeed = null, signer = signer)
        assertEquals(0, dispatched)
        assertNotNull(db.chatMessageDao().getChatMessagesByMarmotGroupEventId(badSenderGroup))
        assertNotNull(db.chatMessageDao().getChatMessagesByMarmotGroupEventId(badHashGroup))
        assertNotNull(db.chatMessageDao().getChatMessagesByMarmotGroupEventId(crossGroupOuter))
        assertNotNull(db.chatMessageDao().getChatMessagesByMarmotGroupEventId(dkgOuter.id))

        // Replay with real hostKeySeed clears the DKG marker cleanly, while mismatched/tampered markers stay blocked.
        db.nostrDao().reindexMarmotGroupEvents(routingId, user, hostKeySeed = hostSeed)
        assertEquals(1, dispatched)
        assertEquals(null, db.chatMessageDao().getChatMessagesByMarmotGroupEventId(dkgOuter.id))
        assertNotNull(db.chatMessageDao().getChatMessagesByMarmotGroupEventId(badSenderGroup))
        assertNotNull(db.chatMessageDao().getChatMessagesByMarmotGroupEventId(badHashGroup))
        assertNotNull(db.chatMessageDao().getChatMessagesByMarmotGroupEventId(crossGroupOuter))
        Unit
    }

    @Test
    fun `governance carrier and own commit recover cleanly when handler throws after epoch advance`() = runBlocking {
        val routingId = dana.createGroup(
            "governed",
            GovernanceMarker.describe(
                MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId),
                minimumAdmins = 1,
            ),
        )
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        dana.inviteApp(db, marmotRepository, user, routingId, roomId = roomId)
        val epoch0 = db.marmotEngine.groupFor(routingId)!!.epoch

        var failAfterDispatch = true
        var threwCount = 0
        db.nostrDao().afterProtocolDispatchForTest = { event ->
            if (failAfterDispatch && (event.kind == GovernanceCarrierEvent.KIND || event.kind == OwnCommitEvent.KIND)) {
                threwCount++
                throw IllegalStateException("post-epoch-advance throw")
            }
        }

        // 1. GovernanceCarrierEvent throws AFTER commit advances epoch0 -> epoch0 + 1;
        // epoch-advance auto-replay reconciles and clears its failure marker immediately.
        val (promoResult, promoState) = commitPromotion(routingId)
        val promoCommit = dana.outbound.buildCommitEvent(
            routingId,
            promoResult.framedCommitBytes,
            promoResult.preCommitExporterSecret,
        ).signedEvent
        val carrier = wrapCarrier(
            routingId,
            statement(promoCommit, GovernanceChange(admins = setOf(dana.hex, userHex)), epoch0, createdAt = 1_700_000_060),
            createdAt = 1_700_000_061,
        )
        dana.manager.installState(routingId, promoState)

        db.nostrDao().storeNostrEventWithOutcome(
            nostrEvent = asNostrEvent(carrier),
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = user,
            preOpened = null,
            hostKeySeed = null,
            signer = null,
        )
        db.flushPendingStateEpochCommit()
        db.flushPendingWalScrubIfNeeded()
        assertEquals(epoch0 + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(1, threwCount)
        assertTrue(transcript(roomId).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // 2. OwnCommitEvent (Dana's self-update at epoch0 + 1) throws AFTER advancing to epoch0 + 2
        // and self-recovers cleanly as well.
        val selfUpdate = dana.manager.stageCommit(routingId)
        val ownCommitEvent = dana.outbound.buildCommitEvent(
            routingId,
            selfUpdate.result.framedCommitBytes,
            selfUpdate.result.preCommitExporterSecret,
        ).signedEvent
        val ownEnvelopePayload = MarmotAppEvent.build(
            pubKey = dana.hex,
            kind = OwnCommitEvent.KIND,
            content = ownCommitEvent.toJson(),
            createdAt = 1_700_000_062,
            tags = OwnCommitEvent.assembleTags(roomId, epoch0 + 1),
        ).encodeToPayload()
        val ownCarrier = dana.outbound.buildGroupEventFromBytes(routingId, ownEnvelopePayload).signedEvent
        dana.manager.installState(routingId, selfUpdate.pendingState)

        db.nostrDao().storeNostrEventWithOutcome(
            nostrEvent = asNostrEvent(ownCarrier),
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = user,
            preOpened = null,
            hostKeySeed = null,
            signer = null,
        )
        db.flushPendingStateEpochCommit()
        db.flushPendingWalScrubIfNeeded()
        assertEquals(epoch0 + 2, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(2, threwCount)
        assertTrue(transcript(roomId).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // 3. Model deferred failure markers surviving an interrupted pass for both envelopes
        // and verify manual reindexMarmotGroupEvents recovers and clears both with failed == 0.
        failAfterDispatch = false
        val storedEnvelopes = db.marmotInnerEventDao().getByChatRoomAndKinds(
            roomId,
            listOf(GovernanceCarrierEvent.KIND, OwnCommitEvent.KIND),
        )
        val carrierInner = storedEnvelopes.single { it.marmotGroupEventId == carrier.id }
        val ownInner = storedEnvelopes.single { it.marmotGroupEventId == ownCarrier.id }
        listOf(carrierInner, ownInner).forEach { innerRow ->
            db.chatMessageDao().upsert(
                ChatMessage(
                    content = "Undecryptable Message",
                    messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                    chatRoomId = roomId,
                    senderPublicKey = innerRow.publicKey,
                    isUserMessage = false,
                    giftWrapPayloadId = null,
                    marmotGroupEventId = innerRow.marmotGroupEventId,
                    marmotInnerEventId = innerRow.id,
                    createdAt = innerRow.createdAt,
                ),
            )
        }

        val report = db.nostrDao().reindexMarmotGroupEvents(roomId, user)
        assertEquals(0, report.failed)
        assertEquals(0, report.unresolved)
        assertTrue(transcript(roomId).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
    }

    @Test
    fun `own commit persists PUBLISHED even if post-unlock replay fails and drains on reopenInbox`() = runBlocking {
        val signedInRepo = DatabaseNostrRepository(db, scope, MutableStateFlow(localSigningIdentity()))
        val routingId = setupRoom(governed = false)
        val (promoteResult, promoteState) = commitPromotion(routingId)
        dana.manager.installState(routingId, promoteState)
        MarmotStandIn.storeInApp(
            db,
            user,
            dana.outbound.buildCommitEvent(routingId, promoteResult.framedCommitBytes, promoteResult.preCommitExporterSecret).signedEvent,
        )

        val peer = KeyPair()
        val peerHex = peer.pubKey.toHexKey()
        MarmotStandIn.seedProfile(db, peerHex, "Peer")
        val peerPkg = CurrentProfileGroupFactory.createKeyPackage(NostrSignerInternal(peer)).keyPackage
        chatRepository.inviteMember(
            db.chatRoomDao().findChatRoomById(routingId)!!,
            peerHex,
            MarmotKeyPackage(
                id = peerHex,
                publicKey = peerHex,
                tlsEncodedMarmotKeyPackage = peerPkg.toTlsBytes(),
                profile = MarmotProfile.CURRENT.wireName,
            ),
        )
        val ourCommitNostr = db.nostrEventDao().getMLSGroupEvents(since = Instant.fromEpochSeconds(0), limit = 20)
            .filter { it.kind == GroupEvent.KIND }
            .last { db.marmotCommitResultDao().getMarmotCommitRequestById(it.id) != null }
        dana.inbound.processGroupEvent(ourCommitNostr.toGroupEvent(userHex)!!)

        val frostSig = buildFrostSignatureGroupEvent(routingId, createdAt = 1_700_000_070)
        signedInRepo.saveNostrEvent(asNostrEvent(frostSig), "wss://relay.example", listOf("wss://relay.example"), 0, user)
        assertEquals(1, transcript(routingId).count { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // Force outer autoReplayUnresolvedMarmotGroupEvents to throw during post-unlock replay:
        // broadcast row must STILL become PUBLISHED (never left in processing).
        var failOuterReplay = true
        db.nostrDao().beforeAutoReplaySweepForTest = { targetRoomId ->
            if (failOuterReplay && targetRoomId == routingId) {
                throw IllegalStateException("transient outer auto-replay error")
            }
        }
        val req = db.broadcastNostrEventRequestDao().getFirstBroadcastNostrEventRequestByNostrEventId(ourCommitNostr.id)!!
        signedInRepo.broadcastProcessed(req, BroadcastStatus.PUBLISHED)

        assertEquals(
            BroadcastStatus.PUBLISHED,
            db.broadcastNostrEventRequestDao().getBroadcastNostrEventRequestById(req.id)?.status,
        )
        assertEquals(1, transcript(routingId).count { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })

        // Once fault clears, startup reopenInbox drains the remaining protocol marker.
        failOuterReplay = false
        signedInRepo.reopenInbox(user)
        assertTrue(transcript(routingId).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
    }

    @Test
    fun `same-commit remove-and-readd throwing during processGroupMembershipChanges recovers joinedEpoch and invalidates promotion consent`(): Unit = runBlocking {
        val routingId = dana.createGroup(
            "governed",
            GovernanceMarker.describe(
                MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId),
                minimumAdmins = 1,
            ),
        )
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        dana.inviteApp(db, marmotRepository, user, routingId, roomId = roomId)

        // Promote userHex so it may author promotion offers, then add Erin.
        val epoch0 = db.marmotEngine.groupFor(routingId)!!.epoch
        val (promoResult, promoState) = commitPromotion(routingId)
        val promoCommit = dana.outbound.buildCommitEvent(
            routingId,
            promoResult.framedCommitBytes,
            promoResult.preCommitExporterSecret,
        ).signedEvent
        MarmotStandIn.storeInApp(
            db,
            user,
            wrapCarrier(
                routingId,
                statement(promoCommit, GovernanceChange(admins = setOf(dana.hex, userHex)), epoch0, createdAt = 1_700_000_080),
                createdAt = 1_700_000_081,
            ),
        )
        dana.manager.installState(routingId, promoState)

        val erin = MarmotStandIn()
        MarmotStandIn.seedProfile(db, erin.hex, "Erin")
        val erinBundle = erin.makeBundle()
        val addEpoch = db.marmotEngine.groupFor(routingId)!!.epoch
        val preparedAdd = GovernanceManager.prepare(dana.manager.getGroup(routingId)!!, routingId) { copy ->
            copy.proposeAdd(erinBundle.keyPackage.toTlsBytes())
        }
        MarmotStandIn.storeInApp(
            db,
            user,
            wrapCarrier(
                routingId,
                statement(preparedAdd.commitEvent, preparedAdd.change, addEpoch, createdAt = 1_700_000_082),
                createdAt = 1_700_000_083,
            ),
        )
        dana.manager.installState(routingId, preparedAdd.staged.pendingState)

        val erinBeforeEpoch = db.marmotEngine.groupFor(routingId)!!.epoch
        val erinJoinedBefore = db.chatRoomDao().findChatRoomById(roomId)!!.localParticipants
            .single { it.participant.participantPublicKey == erin.hex }.participant.joinedEpoch!!
        val initialIncarnation = assertNotNull(
            PromotionManager.memberIncarnation(db.marmotEngine.groupFor(routingId)!!, erin.hex, erinJoinedBefore),
        )
        val offerId = "c0".repeat(32)
        val offer = MarmotInnerEvent(
            id = offerId,
            publicKey = userHex,
            kind = PromotionEvents.OFFER,
            createdAt = Instant.fromEpochSeconds(1_700_000_084),
            tags = PromotionEvents.offerTags(
                roomId,
                erin.hex,
                memberIncarnation = initialIncarnation,
                offerEpoch = erinBeforeEpoch,
            ),
            content = "",
            chatRoomId = roomId,
        )
        db.marmotInnerEventDao().upsert(offer)
        val erinHost = "02" + KeyPair().pubKey.toHexKey()
        val accept = MarmotInnerEvent(
            id = "c1".repeat(32),
            publicKey = erin.hex,
            kind = PromotionEvents.ACCEPT,
            createdAt = Instant.fromEpochSeconds(1_700_000_084),
            tags = PromotionEvents.acceptTags(
                roomId,
                offerId,
                erinHost,
                memberIncarnation = initialIncarnation,
                offerEpoch = erinBeforeEpoch,
            ),
            content = "",
            chatRoomId = roomId,
        )
        db.marmotInnerEventDao().upsert(accept)
        assertEquals(1, PromotionManager.acceptedOffers(db, userHex).size)

        // Stage same-commit Remove(Erin) + Add(Erin) using a fresh KeyPackage.
        val erinLeaf = dana.manager.getGroup(routingId)!!.members().first { (_, leaf) ->
            (leaf.credential as Credential.Basic).identity.toHexKey() == erin.hex
        }.first
        val erinReaddBundle = erin.makeBundle()
        val readdPrepared = GovernanceManager.prepare(dana.manager.getGroup(routingId)!!, routingId) { copy ->
            copy.proposeRemove(erinLeaf)
            copy.proposeAdd(erinReaddBundle.keyPackage.toTlsBytes())
        }
        val readdCarrier = wrapCarrier(
            routingId,
            statement(readdPrepared.commitEvent, readdPrepared.change, erinBeforeEpoch, createdAt = 1_700_000_085),
            createdAt = 1_700_000_086,
        )
        dana.manager.installState(routingId, readdPrepared.staged.pendingState)

        // Throw inside MarmotInboundManager.processGroupMembershipChanges before joinedEpoch/consent updates run.
        var failMembership = true
        MarmotInboundManager.beforeMembershipChangesForTest = { targetRoomId ->
            if (failMembership && targetRoomId == roomId) {
                throw IllegalStateException("simulated mid-membership throw")
            }
        }
        db.nostrDao().storeNostrEventWithOutcome(
            nostrEvent = asNostrEvent(readdCarrier),
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = user,
            preOpened = null,
            hostKeySeed = null,
            signer = null,
        )
        db.flushPendingStateEpochCommit()
        db.flushPendingWalScrubIfNeeded()

        // Epoch advanced, marker persisted, and Erin's joinedEpoch/promotion consent stayed stale while fault active.
        assertEquals(erinBeforeEpoch + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, transcript(roomId).single { it.marmotGroupEventId == readdCarrier.id }.messageType)
        val erinJoinedWhileFailed = db.chatRoomDao().findChatRoomById(roomId)!!.localParticipants
            .single { it.participant.participantPublicKey == erin.hex }.participant.joinedEpoch
        assertEquals(erinJoinedBefore, erinJoinedWhileFailed)
        assertNotNull(db.marmotInnerEventDao().getById(offer.id))
        assertNotNull(db.marmotInnerEventDao().getById(accept.id))

        // Clear fault and recover: historical governance context reconstructs commitMembershipDelta,
        // updates Erin's joinedEpoch to the new epoch, invalidates stale OFFER/ACCEPT consent, and clears marker.
        failMembership = false
        val report = db.nostrDao().reindexMarmotGroupEvents(roomId, user)
        assertEquals(0, report.failed)
        assertEquals(0, report.unresolved)
        assertTrue(transcript(roomId).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(transcript(roomId).none { it.messageType == ChatMessage.TYPE_CHANGE_NOT_APPLIED })
        val erinJoinedAfter = db.chatRoomDao().findChatRoomById(roomId)!!.localParticipants
            .single { it.participant.participantPublicKey == erin.hex }.participant.joinedEpoch
        assertEquals(erinBeforeEpoch + 1, erinJoinedAfter)
        assertEquals(null, db.marmotInnerEventDao().getById(offer.id))
        assertEquals(null, db.marmotInnerEventDao().getById(accept.id))
        assertTrue(PromotionManager.acceptedOffers(db, userHex).isEmpty())
    }

    @Test
    fun `remove-local commit throwing during processGroupMembershipChanges recovers via reopenInbox`(): Unit = runBlocking {
        val signedInRepo = DatabaseNostrRepository(db, scope, MutableStateFlow(localSigningIdentity()))
        val routingA = dana.createGroup(
            "governed-remove",
            GovernanceMarker.describe(
                MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId),
                minimumAdmins = 1,
            ),
        )
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        dana.inviteApp(db, marmotRepository, user, routingA, roomId = roomId)
        val epochA = db.marmotEngine.groupFor(routingA)!!.epoch
        val userLeafA = dana.manager.getGroup(routingA)!!.members().first { (_, leaf) ->
            (leaf.credential as Credential.Basic).identity.toHexKey() == userHex
        }.first
        val removeLocal = GovernanceManager.prepare(dana.manager.getGroup(routingA)!!, routingA) { copy ->
            copy.proposeRemove(userLeafA)
        }
        val removeCarrier = wrapCarrier(
            routingA,
            statement(removeLocal.commitEvent, removeLocal.change, epochA, createdAt = 1_700_000_090),
            createdAt = 1_700_000_091,
        )
        dana.manager.installState(routingA, removeLocal.staged.pendingState)

        var failRoomId: String? = roomId
        MarmotInboundManager.beforeMembershipChangesForTest = { targetRoomId ->
            if (failRoomId == targetRoomId) {
                throw IllegalStateException("simulated throw during remove-local membership")
            }
        }
        db.nostrDao().storeNostrEventWithOutcome(
            nostrEvent = asNostrEvent(removeCarrier),
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = user,
            preOpened = null,
            hostKeySeed = null,
            signer = null,
        )
        db.flushPendingStateEpochCommit()
        db.flushPendingWalScrubIfNeeded()

        assertFalse(db.marmotEngine.groupFor(routingA)!!.isLocalMember())
        assertEquals(null, db.chatRoomDao().findChatRoomById(roomId)!!.chatRoom.leftGroupAt)
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, transcript(roomId).single { it.marmotGroupEventId == removeCarrier.id }.messageType)

        failRoomId = null
        signedInRepo.reopenInbox(user)
        assertNotNull(db.chatRoomDao().findChatRoomById(roomId)!!.chatRoom.leftGroupAt)
        assertTrue(transcript(roomId).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
    }

    @Test
    fun `disband commit throwing during processGroupMembershipChanges recovers via reopenInbox`(): Unit = runBlocking {
        val signedInRepo = DatabaseNostrRepository(db, scope, MutableStateFlow(localSigningIdentity()))
        val roomKeyB = KeyPair()
        val roomIdB = roomKeyB.pubKey.toHexKey()
        val routingB = dana.createGroup(
            "governed-disband",
            GovernanceMarker.describe(
                MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomIdB),
                minimumAdmins = 1,
            ),
        )
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        dana.inviteApp(db, marmotRepository, user, routingB, roomId = roomIdB)
        val enableEpoch = db.marmotEngine.groupFor(routingB)!!.epoch
        val enablePrepared = GovernanceManager.prepare(dana.manager.getGroup(routingB)!!, routingB, GovernanceManager.enablingDisbanding)
        val enableCarrier = wrapCarrier(
            routingB,
            statement(enablePrepared.commitEvent, enablePrepared.change, enableEpoch, createdAt = 1_700_000_092, targetRoomKey = roomKeyB),
            createdAt = 1_700_000_093,
            targetRoomId = roomIdB,
        )
        MarmotStandIn.storeInApp(db, user, enableCarrier)
        dana.manager.installState(routingB, enablePrepared.staged.pendingState)

        val disbandEpoch = db.marmotEngine.groupFor(routingB)!!.epoch
        val disbandPrepared = GovernanceManager.prepare(dana.manager.getGroup(routingB)!!, routingB, GovernanceManager.disbanding)
        val disbandCarrier = wrapCarrier(
            routingB,
            statement(disbandPrepared.commitEvent, disbandPrepared.change, disbandEpoch, createdAt = 1_700_000_094, targetRoomKey = roomKeyB),
            createdAt = 1_700_000_095,
            targetRoomId = roomIdB,
        )
        dana.manager.installState(routingB, disbandPrepared.staged.pendingState)

        var failRoomId: String? = roomIdB
        MarmotInboundManager.beforeMembershipChangesForTest = { targetRoomId ->
            if (failRoomId == targetRoomId) {
                throw IllegalStateException("simulated throw during disband membership")
            }
        }
        db.nostrDao().storeNostrEventWithOutcome(
            nostrEvent = asNostrEvent(disbandCarrier),
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = user,
            preOpened = null,
            hostKeySeed = null,
            signer = null,
        )
        db.flushPendingStateEpochCommit()
        db.flushPendingWalScrubIfNeeded()

        assertTrue(db.marmotEngine.groupFor(routingB)!!.currentGroupState().isDisbanded)
        assertEquals(null, db.chatRoomDao().findChatRoomById(roomIdB)!!.chatRoom.leftGroupAt)
        assertEquals(ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER, transcript(roomIdB).single { it.marmotGroupEventId == disbandCarrier.id }.messageType)

        failRoomId = null
        assertFalse(db.marmotEngine.inbound.convergenceStatus(routingB).allowsOutboundWork)
        db.marmotEngine.inbound.resolveConvergence(routingB)
        assertTrue(db.marmotEngine.inbound.convergenceStatus(routingB).allowsOutboundWork)
        signedInRepo.reopenInbox(user)
        assertNotNull(db.chatRoomDao().findChatRoomById(roomIdB)!!.chatRoom.leftGroupAt)
        assertTrue(transcript(roomIdB).any { it.messageType == ChatMessage.TYPE_GROUP_DISBANDED })
        assertTrue(transcript(roomIdB).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(transcript(roomIdB).none { it.messageType == ChatMessage.TYPE_CHANGE_NOT_APPLIED })
    }

    @Test
    fun `current-epoch stored governance envelope throwing after forward admission preserves marker and recovers on retry`(): Unit = runBlocking {
        val signedInRepo = DatabaseNostrRepository(db, scope, MutableStateFlow(localSigningIdentity()))
        val routingId = dana.createGroup(
            "governed-forward-replay",
            GovernanceMarker.describe(
                MarmotRoomIdentity.describe(SharedKeyDerivation.describe("Admins."), roomId),
                minimumAdmins = 1,
            ),
        )
        MarmotStandIn.seedProfile(db, userHex, "us")
        MarmotStandIn.seedProfile(db, dana.hex, "Dana")
        dana.inviteApp(db, marmotRepository, user, routingId, roomId = roomId)

        val epoch0 = db.marmotEngine.groupFor(routingId)!!.epoch
        val frank = MarmotStandIn()
        MarmotStandIn.seedProfile(db, frank.hex, "Frank")
        val frankBundle = frank.makeBundle()
        val addPrepared = GovernanceManager.prepare(dana.manager.getGroup(routingId)!!, routingId) { copy ->
            copy.proposeAdd(frankBundle.keyPackage.toTlsBytes())
        }
        val carrier = wrapCarrier(
            routingId,
            statement(addPrepared.commitEvent, addPrepared.change, epoch0, createdAt = 1_700_000_096),
            createdAt = 1_700_000_097,
        )
        dana.manager.installState(routingId, addPrepared.staged.pendingState)

        // 1. Fail on initial delivery before admitEnvelopedCommit runs so the carrier stays
        // undecrypted/unapplied at epoch0 with an unresolved marker bound to the inner envelope.
        var failBeforeDispatch = true
        db.nostrDao().beforeProtocolDispatchForTest = { innerEvent ->
            if (failBeforeDispatch && innerEvent.kind == GovernanceCarrierEvent.KIND) {
                throw IllegalStateException("simulated pre-dispatch fault")
            }
        }
        db.nostrDao().storeNostrEventWithOutcome(
            nostrEvent = asNostrEvent(carrier),
            relayURL = "wss://relay.example",
            synchronizationRelayURLs = listOf("wss://relay.example"),
            level = 0,
            activeKeyPair = user,
            preOpened = null,
            hostKeySeed = null,
            signer = null,
        )
        db.flushPendingStateEpochCommit()
        db.flushPendingWalScrubIfNeeded()

        assertEquals(epoch0, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(
            ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
            transcript(roomId).single { it.marmotGroupEventId == carrier.id }.messageType,
        )
        assertTrue(db.chatRoomDao().findChatRoomById(roomId)!!.localParticipants.none { it.participant.participantPublicKey == frank.hex })

        // 2. Forward replay admits the commit and advances epoch, then throws during membership follow-through.
        // The failure marker MUST be preserved (not cleared by epoch advance) so the next pass recovers.
        failBeforeDispatch = false
        db.nostrDao().beforeProtocolDispatchForTest = null
        var failMembership = true
        MarmotInboundManager.beforeMembershipChangesForTest = { targetRoomId ->
            if (failMembership && targetRoomId == roomId) {
                throw IllegalStateException("simulated forward-admission membership throw")
            }
        }
        signedInRepo.reopenInbox(user)

        assertEquals(epoch0 + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(
            ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
            transcript(roomId).single { it.marmotGroupEventId == carrier.id }.messageType,
        )
        assertTrue(db.chatRoomDao().findChatRoomById(roomId)!!.localParticipants.none { it.participant.participantPublicKey == frank.hex })
        assertEquals(null, db.chatMessageDao().getChatMessagesByMarmotGroupEventId(addPrepared.commitEvent.id))

        // 3. Clear the membership fault: historical recovery completes Frank's participant row,
        // records processedCommit, clears the marker, and leaves manual reindex clean.
        failMembership = false
        signedInRepo.reopenInbox(user)
        val report = db.nostrDao().reindexMarmotGroupEvents(roomId, user)

        val frankParticipant = db.chatRoomDao().findChatRoomById(roomId)!!.localParticipants
            .single { it.participant.participantPublicKey == frank.hex }.participant
        assertEquals(epoch0 + 1, frankParticipant.joinedEpoch)
        assertEquals("processedCommit", db.chatMessageDao().getChatMessagesByMarmotGroupEventId(addPrepared.commitEvent.id)?.messageType)
        assertTrue(transcript(roomId).none { it.messageType == ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER })
        assertTrue(transcript(roomId).none { it.messageType == ChatMessage.TYPE_CHANGE_NOT_APPLIED })
        assertEquals(0, report.failed)
        assertEquals(0, report.unresolved)
    }

    @Test
    fun `durable replay rotation persists across database restart even after a completed backlog scan`() = runBlocking {
        val dbDir = temporaryFolder.newFolder()
        val dbFile = File(dbDir, "auto-replay-restart.db")
        val secretKeySource = DatabaseSecretKeySource.PlatformKeyStore(dbDir.absolutePath.toPath())
        JvmKeyStore.unlock("auto-replay-restart".toCharArray(), dbDir)
        val fileDb1 = getRoomDatabase(
            builder = Room.databaseBuilder<GizaDatabase>(name = dbFile.absolutePath),
            secretKeySource = secretKeySource,
        )
        var fileDb2: GizaDatabase? = null
        try {
            MarmotStandIn.seedProfile(fileDb1, userHex, "us")
            MarmotStandIn.seedProfile(fileDb1, dana.hex, "Dana")
            val routingId = dana.createGroup("ungoverned-restart")
            dana.inviteApp(fileDb1, DatabaseMarmotRepository(fileDb1, scope, keyPackageClientName = mobi.giza.compose.TestHost.keyPackageClientName), user, routingId, roomId = routingId)
            val initialEpoch = fileDb1.marmotEngine.groupFor(routingId)!!.epoch
            val replayBase = fileDb1.chatRoomDao().findChatRoomById(routingId)!!.chatRoom.joinedGroupAt!!.epochSeconds + 10

            val (c1, p1) = commitAddPeer(routingId)
            val commit1 = dana.outbound.buildCommitEvent(routingId, c1.framedCommitBytes, c1.preCommitExporterSecret).signedEvent
            dana.manager.installState(routingId, p1)

            val (c2, p2) = commitAddPeer(routingId)
            val commit2 = dana.outbound.buildCommitEvent(routingId, c2.framedCommitBytes, c2.preCommitExporterSecret).signedEvent
            dana.manager.installState(routingId, p2)

            val recoverable = buildChatGroupEvent(routingId, "survives restart backlog", createdAt = replayBase)
            MarmotStandIn.storeInApp(fileDb1, user, recoverable)
            repeat(101) { index ->
                val id = ("e" + index.toString(16).padStart(4, '0')).padEnd(64, '0')
                val createdAt = Instant.fromEpochSeconds(replayBase + 100L + index)
                fileDb1.nostrEventDao().upsert(
                    NostrEvent(
                        id = id,
                        pubKey = dana.hex,
                        kind = GroupEvent.KIND,
                        tags = arrayOf(arrayOf("h", routingId)),
                        content = "not-valid-ciphertext-$index",
                        sig = "0".repeat(128),
                        createdAt = createdAt,
                    )
                )
                fileDb1.marmotGroupEventDao().upsert(
                    MarmotGroupEvent(
                        id = id,
                        userPublicKey = userHex,
                        publicKey = dana.hex,
                        chatRoomId = routingId,
                        signature = "0".repeat(128),
                        encryptedContent = "not-valid-ciphertext-$index",
                        createdAt = createdAt,
                        expiresAt = null,
                    )
                )
                fileDb1.chatMessageDao().upsert(
                    ChatMessage(
                        content = "Undecryptable Message",
                        messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                        chatRoomId = routingId,
                        senderPublicKey = dana.hex,
                        isUserMessage = false,
                        giftWrapPayloadId = null,
                        marmotGroupEventId = id,
                        marmotInnerEventId = null,
                        createdAt = createdAt,
                    )
                )
            }

            val pagesBeforeRestart = mutableListOf<List<HexKey>>()
            fileDb1.nostrDao().autoReplayCandidatesForTest = { pagesBeforeRestart.add(it) }
            // Sweep 1 (newest 100 noise rows) + Sweep 2 (completes scan over all 102 rows before commit2 unlocks).
            MarmotStandIn.storeInApp(fileDb1, user, commit1)
            assertEquals(initialEpoch + 1, fileDb1.marmotEngine.groupFor(routingId)!!.epoch)
            fileDb1.nostrDao().autoReplayUnresolvedMarmotGroupEvents(routingId, user)
            assertEquals(2, pagesBeforeRestart.size)
            assertTrue(pagesBeforeRestart.all { it.size <= 100 })
            assertEquals(102, pagesBeforeRestart.flatten().toSet().size)
            fileDb1.flushPendingStateEpochCommit()
            fileDb1.flushPendingWalScrubIfNeeded()
            fileDb1.close()

            // Reopen fresh DB instance with zero process-local cursor state, advance epoch, and recover.
            val opened = getRoomDatabase(
                builder = Room.databaseBuilder<GizaDatabase>(name = dbFile.absolutePath),
                secretKeySource = secretKeySource,
            )
            fileDb2 = opened
            val pagesAfterRestart = mutableListOf<List<HexKey>>()
            opened.nostrDao().autoReplayCandidatesForTest = { pagesAfterRestart.add(it) }
            MarmotStandIn.storeInApp(opened, user, commit2)
            assertEquals(initialEpoch + 2, opened.marmotEngine.groupFor(routingId)!!.epoch)
            if (opened.chatMessageDao().getChatMessagesByMarmotGroupEventId(recoverable.id)?.messageType != ChatMessage.TYPE_MESSAGE) {
                opened.nostrDao().autoReplayUnresolvedMarmotGroupEvents(routingId, user)
            }

            assertTrue(pagesAfterRestart.isNotEmpty())
            assertTrue(pagesAfterRestart.all { it.size <= 100 })
            val recovered = opened.chatMessageDao().getChatMessagesByMarmotGroupEventId(recoverable.id)
            assertNotNull(recovered)
            assertEquals(ChatMessage.TYPE_MESSAGE, recovered.messageType)
            assertEquals("survives restart backlog", recovered.content)
        } finally {
            fileDb2?.close()
            runCatching { fileDb1.close() }
            JvmKeyStore.lock()
        }
    }

    @Test
    fun `sustained floods of over 100 new untried arrivals per sweep cannot starve an older untried recoverable event`() = runBlocking {
        val routingId = setupRoom(governed = false)
        val initialEpoch = db.marmotEngine.groupFor(routingId)!!.epoch
        val replayBase = db.chatRoomDao().findChatRoomById(routingId)!!.chatRoom.joinedGroupAt!!.epochSeconds + 10

        val (c1, p1) = commitAddPeer(routingId)
        val commit1 = dana.outbound.buildCommitEvent(routingId, c1.framedCommitBytes, c1.preCommitExporterSecret).signedEvent
        dana.manager.installState(routingId, p1)

        val (c2, p2) = commitAddPeer(routingId)
        val commit2 = dana.outbound.buildCommitEvent(routingId, c2.framedCommitBytes, c2.preCommitExporterSecret).signedEvent
        dana.manager.installState(routingId, p2)

        suspend fun seedNoise(prefix: String, count: Int, baseCreatedAt: Long) {
            repeat(count) { index ->
                val id = (prefix + index.toString(16).padStart(4, '0')).padEnd(64, '0')
                val createdAt = Instant.fromEpochSeconds(baseCreatedAt + index)
                db.nostrEventDao().upsert(
                    NostrEvent(
                        id = id,
                        pubKey = dana.hex,
                        kind = GroupEvent.KIND,
                        tags = arrayOf(arrayOf("h", routingId)),
                        content = "flood-$prefix-$index",
                        sig = "0".repeat(128),
                        createdAt = createdAt,
                    )
                )
                db.marmotGroupEventDao().upsert(
                    MarmotGroupEvent(
                        id = id,
                        userPublicKey = userHex,
                        publicKey = dana.hex,
                        chatRoomId = routingId,
                        signature = "0".repeat(128),
                        encryptedContent = "flood-$prefix-$index",
                        createdAt = createdAt,
                        expiresAt = null,
                    )
                )
                db.chatMessageDao().upsert(
                    ChatMessage(
                        content = "Undecryptable Message",
                        messageType = ChatMessage.TYPE_UNDECRYPTABLE_OUTER_LAYER,
                        chatRoomId = routingId,
                        senderPublicKey = dana.hex,
                        isUserMessage = false,
                        giftWrapPayloadId = null,
                        marmotGroupEventId = id,
                        marmotInnerEventId = null,
                        createdAt = createdAt,
                    )
                )
            }
        }

        // Seed 30 older noise rows, then recoverable (row #31), then 110 newer noise rows.
        seedNoise("a", 30, replayBase)
        val recoverable = buildChatGroupEvent(routingId, "older untried under >100 arrival flood", createdAt = replayBase + 50L)
        MarmotStandIn.storeInApp(db, user, recoverable)
        seedNoise("b", 110, replayBase + 100L)

        val candidatePages = mutableListOf<List<HexKey>>()
        db.nostrDao().autoReplayCandidatesForTest = { candidatePages.add(it) }

        MarmotStandIn.storeInApp(db, user, commit1)
        assertEquals(initialEpoch + 1, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(1, candidatePages.size)
        assertEquals(100, candidatePages[0].size)
        assertFalse(recoverable.id in candidatePages[0])

        // Flood another 110 even newer untried arrivals before the next sweep + epoch advance.
        seedNoise("c", 110, replayBase + 500L)
        MarmotStandIn.storeInApp(db, user, commit2)
        assertEquals(initialEpoch + 2, db.marmotEngine.groupFor(routingId)!!.epoch)
        assertEquals(2, candidatePages.size)
        assertEquals(100, candidatePages[1].size)
        assertTrue(recoverable.id in candidatePages[1], "oldest-untried FIFO slice must reach row #31 despite >100 new arrivals")
        assertTrue(
            transcript(routingId).any {
                it.marmotGroupEventId == recoverable.id &&
                    it.messageType == ChatMessage.TYPE_MESSAGE &&
                    it.content == "older untried under >100 arrival flood"
            }
        )
    }
}
