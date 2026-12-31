package mobi.giza.compose.database.dao

import mobi.giza.compose.managers.MlsGroupCache
import mobi.giza.compose.database.repository.DeliveryReceiptSettingsStore
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.database.repository.LinkPreviewSettingsStore
import androidx.room3.Dao
import androidx.room3.Transaction
import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import com.vitorpamplona.marmot.appComponents.AppComponentIds
import com.vitorpamplona.marmot.appComponents.DeviceRosterRules
import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2
import com.vitorpamplona.marmot.appComponents.GroupProfileV1
import com.vitorpamplona.marmot.appComponents.GroupLifecycleV1
import com.vitorpamplona.mls.components.ComponentsList
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.MlsGroupManager
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.groups.isLocalAdmin
import com.vitorpamplona.marmot.mip00KeyPackages.KeyPackageUtils
import com.vitorpamplona.marmot.mip01Groups.MarmotGroupData
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.marmot.protocolCore.LocalOutboundGate
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.messages.CommitResult
import com.vitorpamplona.mls.messages.MlsKeyPackage
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.marmot.mip02Welcome.WelcomeEvent
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip40Expiration.expiration
import com.vitorpamplona.quartz.nip59Giftwrap.rumors.RumorAssembler
import com.vitorpamplona.quartz.nip59Giftwrap.wraps.GiftWrapEvent
import com.vitorpamplona.quartz.utils.TimeUtils
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.BroadcastNostrEventRequest
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.ChatMessageBroadcastNostrEventRequestRelation
import mobi.giza.compose.database.model.ChatMessageNostrEventRelation
import mobi.giza.compose.database.model.ChatMessageRecipient
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotGroupEvent
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.MarmotInnerEvent.Companion.disappearingExpiration
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.MarmotRetainedEpochSecret
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.FrostSigningStage
import mobi.giza.compose.exceptions.AccountDeviceLimitException
import mobi.giza.compose.exceptions.AccountDevicesActivationRefusedException
import mobi.giza.compose.exceptions.MarmotCommitPendingException
import mobi.giza.compose.exceptions.MarmotConvergencePendingException
import mobi.giza.compose.exceptions.MarmotKeyPackageProfileException
import mobi.giza.compose.exceptions.MarmotMissingChatGroupException
import mobi.giza.compose.exceptions.NotGroupAdminException
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.extensions.shortened
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.managers.AccountDevicesActivationResult
import mobi.giza.compose.managers.AdminFlags
import mobi.giza.compose.managers.AdminGovernance
import mobi.giza.compose.managers.ShareRefreshManager
import mobi.giza.compose.managers.PromotionManager
import mobi.giza.compose.nostr.media.GroupMediaPolicy
import mobi.giza.compose.nostr.media.AttachmentEpochs
import mobi.giza.compose.nostr.media.MediaLifetimes
import mobi.giza.compose.nostr.media.AttachmentEpochMovedException
import mobi.giza.compose.nostr.media.AttachmentMessageReplacedException
import com.vitorpamplona.marmot.groups.MarmotEpochMovedException
import mobi.giza.compose.managers.GovernanceGate
import mobi.giza.compose.managers.GovernanceManager
import mobi.giza.compose.repository.model.AccountDeviceLeaf
import mobi.giza.compose.managers.MarmotGroupProfileEdit
import mobi.giza.compose.managers.GovernanceMarker
import mobi.giza.compose.managers.ChronicleManager
import mobi.giza.compose.managers.MarmotGroupFactory
import mobi.giza.compose.managers.MarmotInboundManager
import mobi.giza.compose.managers.MarmotInboundManager.EPOCH_RETENTION_WINDOW
import mobi.giza.compose.managers.roomRelays
import mobi.giza.compose.nostr.DeliveryReceipt
import mobi.giza.compose.nostr.DmRelayRouting
import mobi.giza.compose.nostr.MarmotDelivery
import mobi.giza.compose.nostr.MarmotDirectMessage
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent

/** A queued delivery receipt lost its consent or queue row before outbound creation committed. */
internal class DeliveryReceiptSendCancelledException : RuntimeException()

/** A pre-wrapped link-preview DM raced an opt-out and must be rebuilt without its preview. */
internal class LinkPreviewRevokedRetryException(val replacement: MarmotInnerEvent) : RuntimeException()

/** A queued link-preview row was already stripped and sent cleanly. */
internal class LinkPreviewAlreadySentException : RuntimeException()

@Dao
abstract class MarmotOutboundDao(
    private val database: GizaDatabase
) {
    val logger = Logger.withTag(TAG)

    @kotlin.concurrent.Volatile
    internal var beforeMarmotEncryptTxForTest: (suspend () -> Unit)? = null

    /**
     * Creates the MLS group OUTSIDE the SQLite transaction (so a NIP-46 remote signer's
     * kind:450 proof never holds a DB write lock), then persists the room, participants,
     * routing, and founding invite atomically in [persistCreatedMlsDirectMessageChatRoom].
     */
    open suspend fun createMlsDirectMessageChatRoom(
        name: String? = null,
        description: String? = null,
        creator: KeyPair,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage,
        relays: List<String> = Relays.DefaultDMRelayList.map { it.url },
        profile: MarmotProfile = MarmotProfile.DEFAULT_FOR_NEW_ROOMS,
        signer: NostrSigner? = null,
    ): String {
        val userPublicKey = creator.pubKey.toHexKey()
        val nostrGroupId = RandomInstance.bytes(32).toHexKey()
        if (profile == MarmotProfile.CURRENT) {
            database.marmotEngine.ensureRestored()
        }
        val engineManager = database.marmotEngine.manager
        val created = MarmotGroupFactory.create(
            creator = creator,
            roomId = nostrGroupId,
            name = name,
            description = description,
            adminPublicKeys = listOf(userPublicKey),
            relays = relays,
            profile = profile,
            signer = signer,
            supportedComponents = (engineManager?.supportedComponents ?: database.marmotEngine.ordinarySupportedComponents)
                .filterNot { it == AppComponentIds.NOSTR_WELCOME_WRAP_KEY_V1 },
            leafComponents = { key -> engineManager?.deviceGroups?.ownTagComponents(key).orEmpty() },
        )
        return runWithGateRollbackOnFailure {
            persistCreatedMlsDirectMessageChatRoom(
                nostrGroupId = nostrGroupId,
                userPublicKey = userPublicKey,
                created = created,
                name = name,
                description = description,
                peerPublicKey = peerPublicKey,
                peerKeyPackage = peerKeyPackage,
                relays = relays,
            )
        }
    }

    @Transaction
    open suspend fun persistCreatedMlsDirectMessageChatRoom(
        nostrGroupId: HexKey,
        userPublicKey: HexKey,
        created: MarmotGroupFactory.Created,
        name: String?,
        description: String?,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage,
        relays: List<String>,
    ): String {
        val mlsGroup = created.group

        // Save Chat Room
        //
        // Member since the group existed, because this device is what created it:
        // there is no epoch of this group that predates us, and so nothing in it
        // for ChatRoom.predatesMembership to hold back.
        val createdAt = Clock.System.now()
        val chatRoom = ChatRoom(
            id = nostrGroupId,
            userPublicKey = userPublicKey,
            mlsGroupState = mlsGroup.saveState().encodeTls().toHex(),
            subject = name,
            description = description,
            joinedGroupAt = createdAt,
            createdAt = createdAt,
        )
        database.chatRoomDao().upsert(
            chatRoom
        )
        // The address the room's traffic travels under, which on the current
        // profile is not its id. Recorded before the invite, whose commit is the
        // first thing stamped with it.
        database.marmotRoutingDao().upsert(MarmotRouting(routingId = created.routingId, chatRoomId = chatRoom.id))

        // Save Participants...
        database.participantDao().upsert(
            listOf(
                Participant(
                    participantPublicKey = userPublicKey,
                    chatRoomId = chatRoom.id,
                    relayHint = relays.first(),
                    joinedEpoch = mlsGroup.epoch,
                ),
                Participant(
                    participantPublicKey = peerPublicKey,
                    chatRoomId = chatRoom.id,
                    relayHint = relays.first(),
                    joinedEpoch = mlsGroup.epoch + 1L,
                )
            )
        )
        // The creator administers the room from epoch 0, and this device learns that
        // nowhere else. docs/member-admin-promotion.md, Phase 1.
        AdminFlags.reconcile(database, chatRoom.id, mlsGroup)

        // Invite peer. On the current profile the manager owns the group from the row
        // just written, and the invite moves that instance rather than the one the
        // factory handed back.
        val liveGroup = liveGroupFor(LocalChatRoom(chatRoom = chatRoom, routings = listOf(MarmotRouting(created.routingId, chatRoom.id))))
            ?: throw MarmotMissingChatGroupException("The room just made holds no MLS state")
        inviteMember(
            chatRoomId = nostrGroupId,
            mlsGroup = liveGroup,
            userPublicKey = userPublicKey,
            peerPublicKey = peerPublicKey,
            peerKeyPackage = peerKeyPackage,
            relays = relays
        )

        // Update chatRoom -- a legacy room's state from the instance the invite moved;
        // a current-profile room's was persisted by the manager.
        if (created.profile == MarmotProfile.LEGACY) {
            database.chatRoomDao().upsert(
                chatRoom.copy(
                    mlsGroupState = liveGroup.saveState().encodeTls().toHex(),
                )
            )
        }

        return nostrGroupId
    }

    /**
     * The room's live group, by the room's profile.
     *
     * A legacy room's is rebuilt from its row, as it always was, and written back by
     * the caller. A current-profile room's is the one the engine's manager holds --
     * the single writer of that room's state -- and the caller must not write it
     * back: every manager operation persists itself, and a state saved from a
     * second instance would be a stale one. See MarmotEngine.
     */
    private suspend fun dmRelaysForUser(userPublicKey: HexKey): List<NormalizedRelayUrl> {
        val candidates = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(
            publicKey = userPublicKey.lowercase(),
            kind = DmRelayListEvent.KIND,
        )
        return DmRelayRouting.unionWithDefaults(
            DmRelayRouting.extractVerifiedAnnouncedRelays(candidates, userPublicKey)
        )
    }

    private suspend fun deliveryRelaysForRoom(
        localChatRoom: LocalChatRoom,
        mlsGroup: MlsGroup?,
    ): List<NormalizedRelayUrl> =
        DmRelayRouting.unionRoomRelays(
            roomRelays = mlsGroup?.roomRelays().orEmpty(),
            userDmRelays = dmRelaysForUser(localChatRoom.chatRoom.userPublicKey),
        )

    private suspend fun liveGroupFor(localChatRoom: LocalChatRoom): MlsGroup? =
        when (localChatRoom.chatRoom.marmotProfile()) {
            MarmotProfile.LEGACY -> localChatRoom.chatRoom.toMlsGroup()
            MarmotProfile.CURRENT -> database.marmotEngine.groupFor(localChatRoom.routingId)
        }

    private suspend inline fun <T> runWithGateRollbackOnFailure(crossinline block: suspend () -> T): T {
        val engine = database.marmotEngine
        return if (engine.isActive) {
            engine.ensureRestored()
            engine.withStateTransition {
                try {
                    block()
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        runCatching { engine.reconcileGateWithStore() }
                    }
                    throw t
                } finally {
                    withContext(NonCancellable) {
                        database.flushPendingStateEpochCommit()
                        database.flushPendingWalScrubIfNeeded()
                    }
                }
            }
        } else {
            try {
                block()
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    runCatching { engine.reconcileGateWithStore() }
                }
                throw t
            } finally {
                withContext(NonCancellable) {
                    database.flushPendingStateEpochCommit()
                    database.flushPendingWalScrubIfNeeded()
                }
            }
        }
    }

    suspend fun inviteMemberToChatRoom(
        localChatRoom: LocalChatRoom,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage,
    ) = runWithGateRollbackOnFailure {
        inviteMemberToChatRoomTx(localChatRoom, peerPublicKey, peerKeyPackage)
    }

    @Transaction
    open suspend fun inviteMemberToChatRoomTx(
        localChatRoom: LocalChatRoom,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage,
    ) {
        // A room restored from an inbound gift wrap has no persisted MLS state, so there is
        // nothing to add a member to. Say so instead of silently doing nothing and letting the
        // caller report success.
        val mlsGroup = liveGroupFor(localChatRoom)
            ?: throw MarmotMissingChatGroupException(
                "No MLS group state for chat room ${localChatRoom.chatRoom.id}; cannot invite $peerPublicKey"
            )

        val relays = deliveryRelaysForRoom(localChatRoom, mlsGroup).map { it.url }

        // The invitee needs a Participant row before the Welcome is sealed: sealGiftWrapPayload
        // walks the participants of the room to decide who to wrap for, so without this the
        // Welcome produced no gift wraps at all and sat unsealed forever.
        if (localChatRoom.localParticipants.none {
                it.participant.deletedAt == null && it.participant.participantPublicKey.equals(peerPublicKey, ignoreCase = true)
            }
        ) {
            database.participantDao().upsert(
                listOf(
                    Participant(
                        participantPublicKey = peerPublicKey,
                        chatRoomId = localChatRoom.chatRoom.id,
                        relayHint = relays.first(),
                        joinedEpoch = mlsGroup.epoch + 1L,
                    )
                )
            )
        }

        inviteMember(
            chatRoomId = localChatRoom.chatRoom.id,
            mlsGroup = mlsGroup,
            userPublicKey = localChatRoom.chatRoom.userPublicKey,
            peerPublicKey = peerPublicKey,
            peerKeyPackage = peerKeyPackage,
            relays = relays
        )

        // `addMember` advanced the in-memory group to the next epoch. Without persisting it the
        // creator kept encrypting under the old epoch — which the new member cannot decrypt —
        // and the next invite would re-derive from stale state and produce a conflicting commit.
        // A current-profile room's state was persisted by the manager that moved it, and a
        // write from here would be of a stale instance.
        if (localChatRoom.chatRoom.marmotProfile() == MarmotProfile.LEGACY) {
            database.chatRoomDao().upsert(
                localChatRoom.chatRoom.copy(
                    mlsGroupState = mlsGroup.saveState().encodeTls().toHex()
                )
            )
        }
    }

    /**
     * Adds every member in [peers] to a group in a single MLS commit.
     *
     * The shape to use whenever the whole membership is known up front -- creating a
     * room, or opening the admin room after a key ceremony. One commit, one
     * Welcome carrying an EncryptedGroupSecrets per joiner, and crucially **no
     * intermediate epoch for anybody to miss**.
     *
     * Inviting one at a time creates an epoch per member, and each of those commits
     * races the previous member's Welcome. MarmotInboundManager refuses future-epoch
     * messages outright -- no queue, no replay -- so a member who loses that race is
     * silently stuck an epoch behind while the caller sees a successful invite.
     * Batching removes the race rather than narrowing it, because no member ever has
     * to process a commit for an epoch they were not yet in.
     *
     * Only batches when the group is still just its creator, which is exactly the
     * case this exists for. Adding a batch to a group that already has members would
     * take the deferred-welcome path, and MarmotCommitResult records one peer per
     * commit -- so that case falls back to inviting sequentially, which is correct
     * if not ideal. Batching there needs that model to hold a list first; see
     * docs/marmot-membership.md.
     *
     * @return the members that could not be added, in the order given.
     */
    suspend fun addMembersToChatRoom(
        localChatRoom: LocalChatRoom,
        peers: List<Pair<HexKey, MarmotKeyPackage>>
    ): List<HexKey> = runWithGateRollbackOnFailure {
        addMembersToChatRoomTx(localChatRoom, peers)
    }

    @Transaction
    open suspend fun addMembersToChatRoomTx(
        localChatRoom: LocalChatRoom,
        peers: List<Pair<HexKey, MarmotKeyPackage>>
    ): List<HexKey> {
        if (peers.isEmpty()) return emptyList()

        val mlsGroup = liveGroupFor(localChatRoom)
            ?: throw MarmotMissingChatGroupException(
                "No MLS state for chat room ${localChatRoom.chatRoom.id}; cannot add members"
            )

        // A group that already has members cannot take this path -- see the kdoc.
        if (mlsGroup.members().size != 1) {
            val notAdded = mutableListOf<HexKey>()

            peers.forEach { (peerPublicKey, peerKeyPackage) ->
                // Re-read between invites: each advances the epoch and persists new
                // state, so a snapshot from before the previous one would build this
                // commit on state the group has already left.
                val current = database.chatRoomDao().findChatRoomById(localChatRoom.chatRoom.id)
                if (current == null) {
                    notAdded.add(peerPublicKey)
                    return@forEach
                }

                runCatching {
                    inviteMemberToChatRoomTx(current, peerPublicKey, peerKeyPackage)
                }.onFailure {
                    if (it is CancellationException) throw it
                    logger.e("Failed to invite $peerPublicKey to ${localChatRoom.chatRoom.id}", it)
                    notAdded.add(peerPublicKey)
                    announceInviteFailed(
                        chatRoomId = localChatRoom.chatRoom.id,
                        userPublicKey = localChatRoom.chatRoom.userPublicKey,
                        peerPublicKey = peerPublicKey,
                        reason = it.message,
                    )
                }
            }

            return notAdded
        }

        val relays = deliveryRelaysForRoom(localChatRoom, mlsGroup).map { it.url }

        // Participant rows must exist before any Welcome is sealed:
        // sealGiftWrapPayload walks the room's participants to decide who to wrap
        // for, so without these the Welcomes produce no gift wraps and sit unsealed.
        val existingAccounts = localChatRoom.localParticipants
            .filter { it.participant.deletedAt == null }
            .map { it.participant.participantPublicKey.lowercase() }
            .toSet()
        database.participantDao().upsert(
            peers.map { it.first }.distinctBy { it.lowercase() }.filterNot { it.lowercase() in existingAccounts }.map { peerPublicKey ->
                Participant(
                    participantPublicKey = peerPublicKey,
                    chatRoomId = localChatRoom.chatRoom.id,
                    relayHint = relays.first(),
                    joinedEpoch = mlsGroup.epoch + 1L,
                )
            }
        )

        val decodedKeyPackages = peers.map { (peerPublicKey, peerKeyPackage) ->
            val keyPackage = KeyPackageUtils.decodeKeyPackage(peerKeyPackage.tlsEncodedMarmotKeyPackage)

            val credential = keyPackage.leafNode.credential
            require(credential is Credential.Basic) { "KeyPackage must use BasicCredential" }
            require(credential.identity.toHexKey() == peerPublicKey) {
                "KeyPackage credential identity does not match memberPubKey"
            }
            requireLeafFits(mlsGroup, peerPublicKey, keyPackage)
            keyPackage
        }
        requireWithinDeviceLimit(mlsGroup, decodedKeyPackages)

        val commitResult = when (localChatRoom.chatRoom.marmotProfile()) {
            MarmotProfile.CURRENT -> {
                // Staged on a clone and installed at once: the manager retains the
                // epoch it is leaving and persists, so nothing below writes the state
                // for this room. Installing here rather than on a relay's OK is what
                // docs/marmot-v2.md Phase 6 changes.
                val manager = database.marmotEngine.groupManager
                val keyPackagesBytes = peers.map { (_, peerKeyPackage) -> peerKeyPackage.tlsEncodedMarmotKeyPackage }
                val staged = if (mlsGroup.epoch == 0L && mlsGroup.members().size == 1) {
                    val requireAccountDevices = MarmotGroupFactory.foundingRequiresAccountDevices(
                        mlsGroup,
                        decodedKeyPackages,
                        database.marmotEngine.ordinarySupportedComponents,
                    )
                    manager.stageFoundingAdd(
                        nostrGroupId = localChatRoom.routingId,
                        keyPackagesBytes = keyPackagesBytes,
                        requireAccountDevices = requireAccountDevices,
                    )
                } else {
                    manager.stageAddMembers(
                        nostrGroupId = localChatRoom.routingId,
                        keyPackagesBytes = keyPackagesBytes,
                    )
                }
                manager.installState(localChatRoom.routingId, staged.pendingState)
                staged.result
            }

            MarmotProfile.LEGACY -> {
                peers.forEach { (_, peerKeyPackage) ->
                    mlsGroup.proposeAdd(peerKeyPackage.tlsEncodedMarmotKeyPackage)
                }

                val retainedBefore = mlsGroup.retainedSecrets()
                val commitResult = mlsGroup.commit()

                database.marmotRetainedEpochSecretDao().insert(
                    MarmotRetainedEpochSecret(
                        chatRoomId = localChatRoom.chatRoom.id,
                        epoch = retainedBefore.epoch,
                        senderDataSecret = retainedBefore.senderDataSecret,
                        encryptionSecret = retainedBefore.encryptionSecret,
                        leafCount = retainedBefore.leafCount,
                        exporterSecret = retainedBefore.exporterSecret,
                    )
                )

                // `commit` advanced the in-memory group. Persist before delivering, so a
                // crash between the two leaves the group at the epoch the Welcomes describe
                // rather than one behind it.
                database.chatRoomDao().upsert(
                    localChatRoom.chatRoom.copy(
                        mlsGroupState = mlsGroup.saveState().encodeTls().toHex()
                    )
                )

                commitResult
            }
        }

        // One line each, as `inviteMember` writes for the invites it makes -- this
        // path does its own commit and never goes through it. Written before the
        // Welcomes rather than after, so a delivery that fails has an invite to be
        // read against instead of a failure on its own.
        peers.forEach { (peerPublicKey, _) ->
            announceMembership(
                chatRoomId = localChatRoom.chatRoom.id,
                userPublicKey = localChatRoom.chatRoom.userPublicKey,
                messageType = ChatMessage.TYPE_MEMBER_INVITED,
                content = "Invited ${memberName(peerPublicKey)} to the group",
            )
        }

        val welcomeBytes = commitResult.welcomeBytes
        if (welcomeBytes == null) {
            logger.e("Batched commit for ${localChatRoom.chatRoom.id} produced no welcome")
            peers.forEach { (peerPublicKey, _) ->
                announceInviteFailed(
                    chatRoomId = localChatRoom.chatRoom.id,
                    userPublicKey = localChatRoom.chatRoom.userPublicKey,
                    peerPublicKey = peerPublicKey,
                    reason = "the group produced no invitation to send",
                )
            }
            return peers.map { it.first }
        }

        // No commit is broadcast: the group was only its creator, so there is nobody
        // to inform. The same Welcome blob goes to every joiner -- each finds its own
        // EncryptedGroupSecrets entry by key package reference -- but delivery is per
        // peer, because each Welcome event is tagged with that peer's key package.
        val notAdded = mutableListOf<HexKey>()

        peers.forEach { (peerPublicKey, peerKeyPackage) ->
            // `deliveryWelcome` swallows what it catches and reports it as a
            // transcript line instead, so its answer is what says whether this peer
            // was reached -- a runCatching here would see nothing to catch.
            val outcome = deliveryWelcome(
                chatRoomId = localChatRoom.chatRoom.id,
                userPublicKey = localChatRoom.chatRoom.userPublicKey,
                welcomeBytes = welcomeBytes,
                peerKeyPackageEventId = peerKeyPackage.id,
                relays = relays,
                createdAt = Clock.System.now()
            )

            if (outcome == WelcomeDeliveryOutcome.FAILED) {
                logger.e("Failed to deliver the welcome to $peerPublicKey")
                notAdded.add(peerPublicKey)
            }
        }

        return notAdded
    }

    /**
     * One line in the room's transcript, about a membership change.
     *
     * The same shape as `ChronicleManager.announce`, and for the same reason: this
     * is the device saying what it just did, not an event anybody sent. Content is
     * a whole sentence, so nothing prefixes a name to it -- see
     * [ChatMessage.MEMBERSHIP_TYPES].
     */
    private suspend fun announceMembership(
        chatRoomId: HexKey,
        userPublicKey: HexKey,
        messageType: String,
        content: String,
    ) {
        database.chatMessageDao().upsert(
            ChatMessage(
                content = content,
                messageType = messageType,
                chatRoomId = chatRoomId,
                senderPublicKey = userPublicKey,
                isUserMessage = true,
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                createdAt = Clock.System.now(),
            )
        )
    }

    /**
     * What to call an invitee on a membership line.
     *
     * Written into the content rather than resolved at render time, because these
     * lines are about something that happened once and the AUTHORED-set machinery
     * that follows a rename is for lines with an actor. A member being invited has
     * a Profile row by construction -- Participant.participantPublicKey is a
     * foreign key onto it -- so the fallback is for the delivery path, which runs
     * long after the invite and reads its peer back out of a key package.
     */
    private suspend fun memberName(publicKey: HexKey): String =
        database.profileDao().getProfileByPublicKey(publicKey)?.humanReadableNameOrPubkey()
            ?: publicKey.shortened()

    /**
     * The Welcome for an invite made earlier has gone out.
     *
     * Written by the deferred delivery site only -- `DatabaseNostrRepository`, once
     * a relay has acknowledged the commit. An invite into a group that was still
     * just its creator sends its Welcome in the same breath as the invite, so its
     * [ChatMessage.TYPE_MEMBER_INVITED] line already says this and a second one
     * would only be the same second told twice. See [ChatMessage.MEMBERSHIP_TYPES].
     */
    suspend fun announceInviteSent(
        chatRoomId: HexKey,
        userPublicKey: HexKey,
        peerKeyPackageEventId: HexKey,
    ) {
        val peerPublicKey = database.marmotKeyPackageDao()
            .getMarmotKeyPackageById(peerKeyPackageEventId)?.publicKey

        announceMembership(
            chatRoomId = chatRoomId,
            userPublicKey = userPublicKey,
            messageType = ChatMessage.TYPE_MEMBER_INVITE_SENT,
            content = peerPublicKey?.let { "Sent ${memberName(it)} their invitation" }
                ?: "Sent the invitation",
        )
    }

    /**
     * An invite did not make it, and nothing else will say so.
     *
     * The reason is put in the line because it is the only copy the user gets: the
     * screen that asked for the invite is gone by the time the Welcome is
     * delivered, and the failures that happen before it closes take the whole
     * transaction -- and the invite line inside it -- down with them. See
     * `DatabaseChatRepository.inviteMember`.
     */
    suspend fun announceInviteFailed(
        chatRoomId: HexKey,
        userPublicKey: HexKey,
        peerPublicKey: HexKey?,
        reason: String?,
    ) {
        val who = peerPublicKey?.let { "${memberName(it)}'s invitation" } ?: "the invitation"
        val why = reason?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""

        announceMembership(
            chatRoomId = chatRoomId,
            userPublicKey = userPublicKey,
            messageType = ChatMessage.TYPE_MEMBER_INVITE_FAILED,
            content = "Couldn't send $who$why",
        )
    }

    /**
     * A change to the room -- a removal, a disband step -- was refused by every
     * relay it was sent to, and so never happened; the line written when it was
     * asked for would otherwise stand uncorrected.
     */
    suspend fun announceChangeRejected(
        chatRoomId: HexKey,
        userPublicKey: HexKey,
        reason: String?,
    ) {
        val why = reason?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
        announceMembership(
            chatRoomId = chatRoomId,
            userPublicKey = userPublicKey,
            messageType = ChatMessage.TYPE_CHANGE_REJECTED,
            content = "The relays refused the change, so it was not made$why",
        )
    }

    private suspend fun inviteMember(
        chatRoomId: HexKey,
        mlsGroup: MlsGroup,
        userPublicKey: HexKey,
        peerPublicKey: HexKey,
        peerKeyPackage: MarmotKeyPackage,
        relays: List<String> = Relays.DefaultDMRelayList.map { it.url },
    ) {
        logger.d("inviteMember: $peerPublicKey")
        // What the commit's kind:445 is stamped with: the room's address, which on
        // the current profile is not its id. See MarmotRouting.
        val routingId = database.marmotRoutingDao().activeRoutingIdFor(chatRoomId)

        // Read before `addMember` advances the tree. A group holding only its
        // creator has nobody to tell about the commit -- no other member exists, and
        // nobody outside the group can decrypt it -- so broadcasting one is noise,
        // and deferring the welcome until a relay acknowledges that noise is how the
        // first invitee ends up never hearing anything at all.
        //
        // Derived here rather than passed in because no caller is in a better
        // position to know it, and both of the ones that tried got it wrong:
        // inviteMemberToChatRoom hardcoded false, so every group's first invite took
        // the deferred path. `members()` skips empty leaves, so this stays right for
        // a group that has had members removed.
        //
        // True exactly once per group, whatever its final size: see
        // docs/marmot-membership.md.
        val isOneMemberInitialGroupCreation = mlsGroup.members().size == 1

        // Through the sniffing decoder rather than MlsKeyPackage.decodeTls. The
        // ingest stores every KeyPackage bare, so both read the same bytes today;
        // this one also reads a framed row -- the current profile's published
        // shape -- should one ever be stored that way, rather than taking the
        // frame's version and wire-format words for the package's own.
        val keyPackage = KeyPackageUtils.decodeKeyPackage(
            peerKeyPackage.tlsEncodedMarmotKeyPackage
        )

        val credential = keyPackage.leafNode.credential
        require(credential is Credential.Basic) {
            "KeyPackage must use BasicCredential"
        }
        require(credential.identity.toHexKey() == peerPublicKey) {
            "KeyPackage credential identity does not match memberPubKey"
        }

        // The library refuses this too, at addMember, naming extension and proposal
        // numbers. Refused here first with a reason the member can act on: in a
        // current-profile room a leaf from an older build is the one failure that
        // is theirs to fix.
        requireLeafFits(mlsGroup, peerPublicKey, keyPackage)
        requireWithinDeviceLimit(mlsGroup, listOf(keyPackage))

        // Say so now, not when the Welcome eventually goes out. On the deferred path
        // that is a relay round trip away and may never happen at all, and until this
        // line existed the room showed nothing whatsoever in the meantime -- an invite
        // that was queued, one that failed to reach the wire and one that was never
        // made all looked identical from the transcript. Inside the caller's
        // transaction, so an invite that does not survive `addMember` leaves no claim
        // that it did.
        announceMembership(
            chatRoomId = chatRoomId,
            userPublicKey = userPublicKey,
            messageType = ChatMessage.TYPE_MEMBER_INVITED,
            content = "Invited ${memberName(peerPublicKey)} to the group",
        )

        if (mlsGroup.currentGroupState().isCurrentProfile) {
            // Staged on a clone by the manager, which persists nothing yet. The
            // founding Add -- a group that is only its creator -- is installed at
            // once, which is the one exception publish-before-apply allows: there
            // is no peer a failure to publish could fork. Every later commit is
            // recorded as an obligation, durable before anything is broadcast, and
            // installed only when a relay accepts it: MarmotEngine.confirmPublished,
            // from the relay's OK. See docs/marmot-v2.md, Phase 6.
            val engine = database.marmotEngine
            if (!isOneMemberInitialGroupCreation && !engine.canPrepareLocalCommit(routingId)) {
                throw MarmotCommitPendingException(
                    "An earlier change to this room is still waiting for a relay to accept it; try again in a moment"
                )
            }
            // A governed room: proposed and signed by the group; the Welcome goes out
            // once a relay accepts the carried commit, as it does for a bare one.
            // docs/member-admin-promotion.md, Phase 5.
            if (!isOneMemberInitialGroupCreation && GovernanceGate.isGoverned(mlsGroup)) {
                val room = database.chatRoomDao().findChatRoomById(chatRoomId)
                    ?: throw MarmotMissingChatGroupException("No room $chatRoomId")
                GovernanceManager.propose(
                    database, room, userPublicKey, peerKeyPackageEventId = peerKeyPackage.id,
                    propose = GovernanceManager.addition(peerKeyPackage.tlsEncodedMarmotKeyPackage),
                )
                return
            }
            engine.awaitSettled(routingId)
            if (isOneMemberInitialGroupCreation) {
                val (result, _) = engine.prepareGatedCommit(
                    routingId = routingId,
                    relays = relays,
                    installImmediately = true,
                ) { manager, id ->
                    val live = manager.getGroup(id) ?: mlsGroup
                    if (live.epoch == 0L) {
                        manager.stageFoundingAdd(
                            nostrGroupId = id,
                            keyPackagesBytes = listOf(peerKeyPackage.tlsEncodedMarmotKeyPackage),
                            requireAccountDevices = MarmotGroupFactory.foundingRequiresAccountDevices(
                                live,
                                listOf(keyPackage),
                                engine.ordinarySupportedComponents,
                            ),
                        )
                    } else {
                        manager.stageAddMember(id, peerKeyPackage.tlsEncodedMarmotKeyPackage)
                    }
                }
                result.welcomeBytes?.let { welcomeBytes ->
                    deliveryWelcome(
                        chatRoomId = chatRoomId,
                        userPublicKey = userPublicKey,
                        welcomeBytes = welcomeBytes,
                        peerKeyPackageEventId = peerKeyPackage.id,
                        relays = relays,
                        createdAt = Clock.System.now()
                    )
                }
            } else {
                engine.prepareGatedCommit(
                    routingId = routingId,
                    relays = relays,
                    installImmediately = false,
                    persistInTransaction = { commitResult, preparedObligationId ->
                        publishCommit(
                            chatRoomId = chatRoomId,
                            routingId = routingId,
                            userPublicKey = userPublicKey,
                            commitResult = commitResult,
                            peerKeyPackageEventId = peerKeyPackage.id,
                            obligationId = preparedObligationId,
                            relays = relays,
                        )
                    },
                ) { manager, id ->
                    manager.stageAddMember(id, peerKeyPackage.tlsEncodedMarmotKeyPackage)
                }
            }
            return
        }

        val retainedBefore = mlsGroup.retainedSecrets()
        val commitResult = mlsGroup.addMember(
            peerKeyPackage.tlsEncodedMarmotKeyPackage
        )

        database.marmotRetainedEpochSecretDao().insert(
            MarmotRetainedEpochSecret(
                chatRoomId = chatRoomId,
                epoch = retainedBefore.epoch,
                senderDataSecret = retainedBefore.senderDataSecret,
                encryptionSecret = retainedBefore.encryptionSecret,
                leafCount = retainedBefore.leafCount,
                exporterSecret = retainedBefore.exporterSecret,
            )
        )

        // Trim retained epochs out of the retention window...
        val defenestratableMarmotRetainedEpochSecrets = database.marmotRetainedEpochSecretDao()
            .getDefenestratableMarmotRetainedEpochSecretForChatRoomId(
                chatRoomId = chatRoomId,
                epochCutOffPoint = retainedBefore.epoch - EPOCH_RETENTION_WINDOW.toLong()
            )
        logger.d("Defenestratable Retained Epochs: ${defenestratableMarmotRetainedEpochSecrets.map { it.epoch }}")
        database.marmotRetainedEpochSecretDao().defenestrate(
            defenestratableMarmotRetainedEpochSecrets
        )

        if (isOneMemberInitialGroupCreation) {
            // Send welcome event to participant
            commitResult.welcomeBytes?.let { welcomeBytes ->
                deliveryWelcome(
                    chatRoomId = chatRoomId,
                    userPublicKey = userPublicKey,
                    welcomeBytes = welcomeBytes,
                    peerKeyPackageEventId = peerKeyPackage.id,
                    relays = relays,
                    createdAt = Clock.System.now()
                )
            }
        } else {
            publishCommit(
                chatRoomId = chatRoomId,
                routingId = routingId,
                userPublicKey = userPublicKey,
                commitResult = commitResult,
                peerKeyPackageEventId = peerKeyPackage.id,
                obligationId = null,
                relays = relays,
            )
        }
    }

    /**
     * Puts a commit this device made on the wire: the kind:445, its rows, the
     * [MarmotCommitResult] a relay's OK is keyed on, and the broadcast requests.
     *
     * [obligationId] is the publish obligation the commit is the outbound half of
     * (null for a legacy room's, which is already applied), and
     * [peerKeyPackageEventId] the invitee's package, or [MarmotCommitResult.NO_INVITEE]
     * for a commit that invites nobody. Outer-encrypted with the pre-commit exporter
     * secret in [commitResult], the key the members still at that epoch hold.
     */
    private suspend fun publishCommit(
        chatRoomId: HexKey,
        routingId: HexKey,
        userPublicKey: HexKey,
        commitResult: CommitResult,
        peerKeyPackageEventId: HexKey,
        obligationId: HexKey?,
        relays: List<String>,
    ): GroupEvent {
        val encryptedContent = GroupEventEncryption.encrypt(
            commitResult.framedCommitBytes,
            commitResult.preCommitExporterSecret,
        )

        val template = GroupEvent.build(
            encryptedContentBase64 = encryptedContent,
            nostrGroupId = routingId
        )

        val ephemeralSigner = NostrSignerInternal(KeyPair())
        val commitEvent: GroupEvent = ephemeralSigner.sign(template)

        database.nostrEventDao().upsert(
            NostrEvent(
                id = commitEvent.id,
                createdAt = Instant.fromEpochSeconds(commitEvent.createdAt),
                content = commitEvent.content,
                sig = commitEvent.sig,
                tags = commitEvent.tags,
                kind = commitEvent.kind,
                pubKey = commitEvent.pubKey
            )
        )

        database.marmotGroupEventDao().upsert(
            MarmotGroupEvent(
                id = commitEvent.id,
                createdAt = Instant.fromEpochSeconds(commitEvent.createdAt),
                encryptedContent = commitEvent.encryptedContent(),
                publicKey = commitEvent.pubKey,
                userPublicKey = userPublicKey,
                expiresAt = commitEvent.expiration()?.let { Instant.fromEpochSeconds(it) },
                chatRoomId = chatRoomId,
                signature = commitEvent.sig
            )
        )

        // Save commitResult... in case we need to broadcast welcomeEvent after relay acknowledgement...
        database.marmotCommitResultDao().upsert(
            MarmotCommitResult.from(
                commitEventId = commitEvent.id,
                commitResult = commitResult,
                chatRoomId = chatRoomId,
                userPublicKey = userPublicKey,
                peerKeyPackageEventId = peerKeyPackageEventId,
                isOneMemberInitialGroupCreation = false,
                createdAt = Instant.fromEpochSeconds(commitEvent.createdAt),
                obligationId = obligationId,
            )
        )

        // Broadcast commitment so other members get it...
        database.broadcastNostrEventRequestDao().insert(
            relays.map {
                BroadcastNostrEventRequest(
                    nostrEventId = commitEvent.id,
                    relayURL = it
                )
            }
        )

        return commitEvent
    }

    /**
     * A commit into an established current-profile room, prepared on a clone,
     * recorded as an obligation and put on the wire; applied when a relay accepts
     * it. The shape every governance change below shares. See docs/marmot-v2.md,
     * Phase 6.
     *
     * @param stage the change, prepared by the manager on a clone.
     */
    private suspend fun publishGatedCommit(
        localChatRoom: LocalChatRoom,
        relays: List<String>? = null,
        onConfirmed: (suspend () -> Unit)? = null,
        stage: suspend (MlsGroupManager, HexKey) -> MlsGroupManager.StagedCommit,
    ): GroupEvent {
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val liveGroup = engine.groupFor(routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        if (!engine.canPrepareLocalCommit(routingId)) {
            throw MarmotCommitPendingException(
                "An earlier change to this room is still waiting for a relay to accept it; try again in a moment"
            )
        }
        val targetRelays = relays ?: deliveryRelaysForRoom(localChatRoom, liveGroup).map { it.url }
        engine.awaitSettled(routingId)
        var published: GroupEvent? = null
        engine.prepareGatedCommit(
            routingId = routingId,
            relays = targetRelays,
            onConfirmed = onConfirmed,
            persistInTransaction = { commitResult, preparedObligationId ->
                published = publishCommit(
                    chatRoomId = localChatRoom.chatRoom.id,
                    routingId = routingId,
                    userPublicKey = localChatRoom.chatRoom.userPublicKey,
                    commitResult = commitResult,
                    peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
                    obligationId = preparedObligationId,
                    relays = targetRelays,
                )
            },
            stage = stage,
        )
        return checkNotNull(published) { "Gated commit transaction completed without publishing event" }
    }

    /**
     * Commits whatever proposals are staged in a current-profile room -- a member's
     * `SelfRemove`, typically -- if this device is an admin and one is pending. An
     * admin's device does this on receipt, as the library expects, so a leaver is
     * out of the tree without anyone pressing anything. Nothing to do otherwise.
     */
    open suspend fun commitStagedProposals(localChatRoom: LocalChatRoom) {
        if (localChatRoom.chatRoom.marmotProfile() != MarmotProfile.CURRENT) return
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val group = engine.groupFor(routingId) ?: return
        if (!group.isLocalAdmin() || !engine.groupManager.hasPendingProposals(routingId)) return
        if (!engine.canPrepareLocalCommit(routingId)) return

        // In a governed room a member's leave is committed inside this account's own
        // envelope, not bare (docs/member-admin-promotion.md, D6).
        if (GovernanceGate.isGoverned(group)) {
            GovernanceManager.publishOwnCommit(database, localChatRoom)
            return
        }

        publishGatedCommit(localChatRoom) { manager, id -> manager.stageCommit(id) }
    }

    /**
     * Removes [memberPublicKey] from a current-profile room, as an admin.
     *
     * Nothing is captioned here: the member's row goes, and the line saying they
     * left is written, when the commit is applied -- on this device from the OK, on
     * every other from the commit -- so every device says the same thing at the
     * same point. The library's admin-depletion guard refuses a commit that would
     * leave no admin in the tree.
     *
     * An admin is taken off the admin list first, by a commit of its own, and
     * removed once that one is confirmed. A bare `Remove` left their key on the
     * list, so inviting them back made them an admin again with nobody having
     * said so -- and `AdminPolicyV1` says a commit removing an account's last leaf
     * must drop its key. Two commits until the library can stage both proposals
     * in one (docs/member-admin-promotion.md, Phase 0, step 5); if the second is
     * lost to a restart, the member is left demoted, and removing them again is
     * one commit.
     */
    suspend fun removeMember(localChatRoom: LocalChatRoom, memberPublicKey: HexKey) =
        runWithGateRollbackOnFailure { removeMemberTx(localChatRoom, memberPublicKey) }

    @Transaction
    open suspend fun removeMemberTx(localChatRoom: LocalChatRoom, memberPublicKey: HexKey) {
        require(localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT) { "Only a current-profile room can remove a member" }
        val engine = database.marmotEngine
        val group = engine.groupFor(localChatRoom.routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        val leafIndices = group.members()
            .filter { (_, leaf) -> (leaf.credential as? Credential.Basic)?.identity?.toHexKey() == memberPublicKey }
            .map { it.first }
        if (leafIndices.isEmpty()) throw IllegalArgumentException("$memberPublicKey is not in the group")

        // A robust group keeps at least two admins, and never fewer than its
        // quorum: they are its share holders. docs/member-admin-promotion.md, R3.
        val floor = AdminGovernance.adminFloor(database, localChatRoom.chatRoom.id, group, localChatRoom.chatRoom.userPublicKey)
        if (!AdminGovernance.keepsFloor(group, memberPublicKey, floor)) {
            throw IllegalStateException("A group with a shared key needs at least $floor admins, so ${memberName(memberPublicKey)} can't be removed")
        }

        // A governed room: one change, proposed and signed by the group -- the
        // removal and, for an admin, their admin entry in the same commit, which a
        // copy of the group can build where the manager cannot.
        // docs/member-admin-promotion.md, Phase 5.
        if (GovernanceGate.isGoverned(group)) {
            val admins = group.currentAdminIdentities()
            GovernanceManager.propose(
                database, localChatRoom, localChatRoom.chatRoom.userPublicKey,
                thenRotateWithout = memberPublicKey.takeIf { holdsLiveShare(localChatRoom, it) },
                propose = GovernanceManager.removal(leafIndices, memberPublicKey, admins),
            )
            return
        }

        if (memberPublicKey in group.currentAdminIdentities()) {
            publishAdmins(
                localChatRoom = localChatRoom,
                onConfirmed = {
                    database.chatRoomDao().findChatRoomById(localChatRoom.chatRoom.id)
                        ?.let { removeMember(it, memberPublicKey) }
                },
            ) { admins -> admins - memberPublicKey }
            return
        }

        publishGatedCommit(localChatRoom) { manager, id -> manager.stageRemoveMembers(id, leafIndices) }
    }

    /**
     * Makes [memberPublicKey] an admin of a room this device administers, by one
     * commit through the publish gate. Nothing happens for someone who already is.
     *
     * Refused in a keyed room, whose admins change only with the group's signature
     * and a share of its key (docs/member-admin-promotion.md, R1 and R2), and for
     * someone who is not in the tree: an admin with no leaf is not valid state.
     * The line saying so is written when the commit is applied, on every device.
     * docs/member-admin-promotion.md, Phase 6.
     */
    suspend fun promote(localChatRoom: LocalChatRoom, memberPublicKey: HexKey, nostrPrivateKey: ByteArray? = null) =
        runWithGateRollbackOnFailure { promoteTx(localChatRoom, memberPublicKey, nostrPrivateKey) }

    @Transaction
    open suspend fun promoteTx(localChatRoom: LocalChatRoom, memberPublicKey: HexKey, nostrPrivateKey: ByteArray? = null) {
        promoteWithFollowUp(localChatRoom, memberPublicKey, nostrPrivateKey, onConfirmed = null)
    }

    private suspend fun promoteWithFollowUp(
        localChatRoom: LocalChatRoom,
        memberPublicKey: HexKey,
        nostrPrivateKey: ByteArray? = null,
        onConfirmed: (suspend () -> Unit)?,
    ) {
        val group = governedGroup(localChatRoom)
        if (memberPublicKey in group.currentAdminIdentities()) return
        // A keyed room: an offer the member accepts, then the group signs the change
        // and the key state that gives them a share (docs/member-admin-promotion.md,
        // Phase 8).
        if (AdminGovernance.isKeyedRoom(group)) {
            check(AdminGovernance.keyedChangesAllowed(group)) { KEYED_ROOM_REFUSAL }
            PromotionManager.offer(database, localChatRoom, localChatRoom.chatRoom.userPublicKey, memberPublicKey, nostrPrivateKey)
            return
        }
        if (memberPublicKey !in AdminGovernance.members(group)) {
            throw IllegalArgumentException("${memberName(memberPublicKey)} is not in the group any more")
        }

        publishAdmins(localChatRoom, onConfirmed = onConfirmed) { admins -> admins + memberPublicKey }
    }

    /**
     * Makes [adminPublicKey] stop being an admin of a room this device administers,
     * by one commit through the publish gate. Nothing happens for someone who is not
     * one. [adminPublicKey] may be this device's own account, which is stepping down.
     *
     * Refused in a keyed room, as [promote] is, and where it would leave no admin
     * among the members -- the commit every peer refuses as admin depletion, said
     * here in words that name the fix. docs/member-admin-promotion.md, Phase 6.
     */
    suspend fun demote(localChatRoom: LocalChatRoom, adminPublicKey: HexKey) =
        runWithGateRollbackOnFailure { demoteTx(localChatRoom, adminPublicKey) }

    @Transaction
    open suspend fun demoteTx(localChatRoom: LocalChatRoom, adminPublicKey: HexKey) {
        demoteWithFollowUp(localChatRoom, adminPublicKey, onConfirmed = null)
    }

    private suspend fun demoteWithFollowUp(
        localChatRoom: LocalChatRoom,
        adminPublicKey: HexKey,
        onConfirmed: (suspend () -> Unit)?,
    ) {
        val group = governedGroup(localChatRoom)
        if (adminPublicKey !in group.currentAdminIdentities()) return

        // A keyed room: proposed for the group's signature, and their share rotated
        // away once it lands (docs/member-admin-promotion.md, Phase 9).
        if (AdminGovernance.isKeyedRoom(group)) {
            check(AdminGovernance.keyedChangesAllowed(group)) { KEYED_ROOM_REFUSAL }
            val floor = AdminGovernance.adminFloor(database, localChatRoom.chatRoom.id, group, localChatRoom.chatRoom.userPublicKey)
            if (!AdminGovernance.keepsFloor(group, adminPublicKey, floor)) {
                throw IllegalStateException("A group with a shared key needs at least $floor admins. Make someone else an admin first")
            }
            // Your own: asked of another admin, whose device proposes it and then
            // rotates your share away -- a rotation's proposer has to keep a share.
            if (adminPublicKey == localChatRoom.chatRoom.userPublicKey) {
                PromotionManager.requestStepDown(database, localChatRoom, adminPublicKey)
                return
            }
            val admins = group.currentAdminIdentities()
            GovernanceManager.propose(
                database, localChatRoom, localChatRoom.chatRoom.userPublicKey,
                thenRotateWithout = adminPublicKey.takeIf { holdsLiveShare(localChatRoom, it) },
            ) { copy ->
                copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(admins - adminPublicKey).encode())
            }
            return
        }
        if (!AdminGovernance.canDemote(group, localChatRoom.chatRoom.userPublicKey, adminPublicKey)) {
            throw IllegalStateException(
                if (adminPublicKey == localChatRoom.chatRoom.userPublicKey) "You're the only admin. Make someone else an admin first"
                else "${memberName(adminPublicKey)} is the only admin. Make someone else an admin first"
            )
        }

        publishAdmins(localChatRoom, onConfirmed = onConfirmed) { admins -> admins - adminPublicKey }
    }

    /**
     * Leaves a convenient room this device administers, which an admin cannot do
     * directly: the library refuses an admin's SelfRemove. Steps down first and
     * leaves once that commit is accepted -- and, for the only admin, makes [heir]
     * an admin before that, so the room is never left with nobody to govern it.
     *
     * The chain is held in memory per obligation ([MarmotEngine.registerFollowUp]). A restart
     * part way through leaves this device a member that has not left, possibly no
     * longer an admin, and **Leave group** finishes it. See
     * docs/member-admin-promotion.md, Phase 10.
     */
    suspend fun stepDownAndLeave(localChatRoom: LocalChatRoom, heir: HexKey?) =
        runWithGateRollbackOnFailure { stepDownAndLeaveTx(localChatRoom, heir) }

    @Transaction
    open suspend fun stepDownAndLeaveTx(localChatRoom: LocalChatRoom, heir: HexKey?) {
        val me = localChatRoom.chatRoom.userPublicKey
        val roomId = localChatRoom.chatRoom.id
        val group = database.marmotEngine.groupFor(localChatRoom.routingId)
            ?: throw MarmotMissingChatGroupException("No live group for $roomId")
        suspend fun fresh() = database.chatRoomDao().findChatRoomById(roomId)
        val leaveOnceAccepted: suspend () -> Unit = { fresh()?.let { leave(it) } }
        val admins = group.currentAdminIdentities()

        when {
            // Nothing to step down from: leave as any member does.
            me !in admins -> leave(localChatRoom)

            heir == null || heir in admins ->
                demoteWithFollowUp(localChatRoom, me, onConfirmed = leaveOnceAccepted)

            else -> promoteWithFollowUp(localChatRoom, heir, onConfirmed = {
                fresh()?.let { room -> demoteWithFollowUp(room, me, onConfirmed = leaveOnceAccepted) }
            })
        }
    }

    /** Whether [memberPublicKey] holds a live share of the room's key. */
    private suspend fun holdsLiveShare(localChatRoom: LocalChatRoom, memberPublicKey: HexKey): Boolean =
        runCatching { ShareRefreshManager.liveIdOf(database, localChatRoom, localChatRoom.chatRoom.userPublicKey, memberPublicKey) != null }.getOrDefault(false)

    /** The room's live group, when this device may change who administers it. */
    private suspend fun governedGroup(localChatRoom: LocalChatRoom): MlsGroup {
        require(localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT) { "Only a current-profile room has admins to change" }
        val group = database.marmotEngine.groupFor(localChatRoom.routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        check(group.isLocalAdmin()) { "Only an admin can change who the admins are" }
        return group
    }

    /**
     * Commits the room's admin list as [change] makes it from the list the group
     * holds at the moment the commit is staged -- after any convergence pass has
     * settled -- rather than from one read before the wait.
     */
    private suspend fun publishAdmins(
        localChatRoom: LocalChatRoom,
        onConfirmed: (suspend () -> Unit)? = null,
        change: (Set<HexKey>) -> Set<HexKey>,
    ) {
        publishGatedCommit(localChatRoom, onConfirmed = onConfirmed) { manager, id ->
            val live = manager.getGroup(id) ?: throw MarmotMissingChatGroupException("No live group for $id")
            manager.stageAppDataUpdate(id, AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(change(live.currentAdminIdentities())).encode())
        }
    }

    /**
     * In a room that requires `0x800d`, or whose founding Add will, refuses an Add that would
     * leave an account with more leaves than `max_leaves_per_account`: every member would reject
     * the commit's resulting state, so it is refused here, before anything is staged, with the
     * account named.
     */
    private fun requireWithinDeviceLimit(mlsGroup: MlsGroup, keyPackages: List<MlsKeyPackage>) {
        val requires = AccountDevicesV1.isRequired(mlsGroup.extensions) ||
            MarmotGroupFactory.foundingRequiresAccountDevices(mlsGroup, keyPackages, database.marmotEngine.ordinarySupportedComponents)
        if (!requires) return
        MarmotGroupFactory.accountOverDeviceLimit(mlsGroup, keyPackages)?.let { (account, leaves) ->
            throw AccountDeviceLimitException(account, leaves, AccountDevicesV1.MAX_LEAVES_PER_ACCOUNT)
        }
    }

    /**
     * The other leaves of this device's own account in [localChatRoom]: the devices
     * [removeOwnAccountDevices] can remove. Empty for a room this device is not in.
     */
    suspend fun ownAccountLeaves(localChatRoom: LocalChatRoom): List<AccountDeviceLeaf> {
        val group = database.marmotEngine.groupFor(localChatRoom.routingId) ?: return emptyList()
        val me = localChatRoom.chatRoom.userPublicKey
        return group.members()
            .filter { (_, leaf) -> AccountDevicesV1.accountOf(leaf).equals(me, ignoreCase = true) }
            .map { (index, leaf) ->
                AccountDeviceLeaf(
                    leafIndex = index,
                    signatureKey = leaf.signatureKey.toHexKey(),
                    isThisDevice = index == group.leafIndex,
                )
            }
    }

    /**
     * Removes other devices of this account from [localChatRoom] without admin authority: one
     * same-account Commit (app-components/account-devices-v1.md, "Same-account operations"). It
     * carries this user's decision to remove those devices, which is what the component's sender
     * rules ask of a same-account Remove.
     *
     * Refused, before anything is staged, unless the room requires `0x800d` and every leaf named
     * is a current leaf of this account other than this device's own. Leaving is how this device
     * removes itself. A governed room takes the commit in an `OwnCommitEvent`, as its exempt
     * device changes are admitted ([GovernanceGate.isAccountInternalDeviceChange]).
     */
    suspend fun removeOwnAccountDevices(localChatRoom: LocalChatRoom, leafIndices: Collection<Int>) {
        require(localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT) {
            "Only a current-profile room can hold several devices of one account"
        }
        require(localChatRoom.chatRoom.leftGroupAt == null) { "You have left this group" }
        val engine = database.marmotEngine
        val group = engine.groupFor(localChatRoom.routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        require(!group.currentGroupState().isDisbanded) { "This group has been disbanded" }
        val targets = leafIndices.distinct().sorted()
        require(targets.isNotEmpty()) { "Name at least one device to remove" }
        check(AccountDevicesV1.isRequired(group.view().extensions)) {
            "This group doesn't support several devices per account, so only an admin can remove one of your devices"
        }
        val me = localChatRoom.chatRoom.userPublicKey
        val view = group.view()
        targets.forEach { index ->
            require(index != group.leafIndex) { "Leave the group to remove this device" }
            require(view.memberIdentityHex(index).equals(me, ignoreCase = true)) {
                "Leaf $index is not one of your devices"
            }
        }

        if (GovernanceGate.isGoverned(group)) {
            GovernanceManager.prepareAccountInternalDeviceCommit(
                database = database,
                localChatRoom = localChatRoom,
                relays = deliveryRelaysForRoom(localChatRoom, group).map { it.url },
            ) { clone -> targets.forEach(clone::proposeRemove) }
                ?: throw MarmotCommitPendingException(
                    "An earlier change to this room is still waiting for a relay to accept it; try again in a moment"
                )
            return
        }
        runWithGateRollbackOnFailure { removeOwnAccountDevicesTx(localChatRoom, targets) }
    }

    @Transaction
    open suspend fun removeOwnAccountDevicesTx(localChatRoom: LocalChatRoom, leafIndices: List<Int>) {
        publishGatedCommit(localChatRoom) { manager, id -> manager.stageRemoveOwnAccountDevices(id, leafIndices) }
    }

    private suspend fun requireLeafFits(
        mlsGroup: MlsGroup,
        peerPublicKey: HexKey,
        keyPackage: MlsKeyPackage,
    ) {
        if (!MarmotGroupFactory.leafFits(mlsGroup, keyPackage)) {
            throw MarmotKeyPackageProfileException(
                "${memberName(peerPublicKey)}'s key package is from an older Marmot profile or missing required features; ask them to update"
            )
        }
    }

    /**
     * Stages an exempt self-update commit adding any missing [MarmotEngine.ordinarySupportedComponents]
     * (such as `0x800d` `AccountDevicesV1`) to this account's own MLS leaf in [localChatRoom].
     *
     * Governed rooms wrap the commit in an [OwnCommitEvent] (`kind:30371`), validate exempt
     * invariants locally before staging, and are admitted by peers via [GovernanceGate.admit];
     * ungoverned rooms stage a standard gated commit. Returns true when a commit obligation was
     * durably staged for broadcast.
     */
    internal suspend fun refreshOwnLeafCapabilities(
        localChatRoom: LocalChatRoom,
        relays: List<String>,
    ): Boolean {
        if (relays.isEmpty()) return false
        if (localChatRoom.chatRoom.leftGroupAt != null || localChatRoom.chatRoom.deletedAt != null) return false
        if (localChatRoom.chatRoom.marmotProfile() != MarmotProfile.CURRENT) return false
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        engine.ensureRestored()
        val group = engine.groupFor(routingId) ?: return false
        val isMember = group.members().any {
            it.first == group.leafIndex &&
                group.memberIdentityHex(it.first)?.equals(localChatRoom.chatRoom.userPublicKey, ignoreCase = true) == true
        }
        if (!isMember) return false
        val state = group.currentGroupState()
        if (!state.isCurrentProfile || state.isDisbanded) return false
        if (DeviceRosterRules.rosterOf(group.view().extensions) != null) return false
        if (engine.groupManager.ownLeafMissingComponents(routingId).isEmpty()) return false
        if (!engine.canPrepareLocalCommit(routingId)) return false
        if (!engine.inbound.convergenceStatus(routingId).allowsOutboundWork) return false

        if (GovernanceGate.isGoverned(group)) {
            return GovernanceManager.prepareExemptLeafRefreshCommit(
                database = database,
                localChatRoom = localChatRoom,
                relays = relays,
            ) != null
        }

        return try {
            var staged = false
            engine.prepareGatedCommit(
                routingId = routingId,
                relays = relays,
                persistInTransaction = { commitResult, preparedObligationId ->
                    publishCommit(
                        chatRoomId = localChatRoom.chatRoom.id,
                        routingId = routingId,
                        userPublicKey = localChatRoom.chatRoom.userPublicKey,
                        commitResult = commitResult,
                        peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
                        obligationId = preparedObligationId,
                        relays = relays,
                    )
                    staged = true
                },
            ) { mgr, id ->
                mgr.stageLeafRefresh(id)
            }
            staged
        } catch (_: MarmotCommitPendingException) {
            false
        } catch (_: MarmotConvergencePendingException) {
            false
        } catch (_: MarmotMissingChatGroupException) {
            false
        } catch (e: IllegalStateException) {
            if (e.message?.contains("Live group state changed") == true) {
                false
            } else {
                logger.w("Skipping leaf capability refresh for ${localChatRoom.chatRoom.id.take(8)}…: ${e.message}")
                false
            }
        }
    }

    /**
     * Makes an eligible existing current-profile room require `marmot.group.account-devices.v1`
     * (`0x800d`). For governed rooms this opens a governance signing proposal; otherwise it
     * publishes the gated commit directly.
     */
    suspend fun activateAccountDevices(localChatRoom: LocalChatRoom): AccountDevicesActivationResult =
        runWithGateRollbackOnFailure { activateAccountDevicesTx(localChatRoom) }

    @Transaction
    open suspend fun activateAccountDevicesTx(localChatRoom: LocalChatRoom): AccountDevicesActivationResult {
        require(localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT) {
            "Only a current-profile room can enable multi-device support"
        }
        require(localChatRoom.chatRoom.leftGroupAt == null) { "You have left this group" }
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val group = engine.groupFor(routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        require(!group.currentGroupState().isDisbanded) { "This group has been disbanded" }
        if (!group.isLocalAdmin()) throw NotGroupAdminException("Only an admin can enable multi-device support")
        MarmotGroupFactory.accountDevicesActivationBlocker(group)?.let { throw AccountDevicesActivationRefusedException(it) }

        if (GovernanceGate.isGoverned(group)) {
            val pendingActivation = database.governanceProposalDao().getForRoom(localChatRoom.chatRoom.id).any { proposal ->
                if (proposal.epoch != group.epoch || proposal.stage != GovernanceProposalStage.SIGNING) {
                    return@any false
                }
                val session = database.frostSigningSessionDao().getSessionById(proposal.frostSigningSessionId, localChatRoom.chatRoom.userPublicKey)
                if (session?.stage == FrostSigningStage.FAILED) {
                    return@any false
                }
                val isActivationStatement = database.frostSigningSessionDao().getItems(proposal.frostSigningSessionId, localChatRoom.chatRoom.userPublicKey).any { item ->
                    val parsed = Event.fromJsonOrNull(item.unsignedEventJson)?.let { GovernanceStatementEvent.parse(it) }
                    parsed != null &&
                        parsed.change.adds.isEmpty() &&
                        parsed.change.removes.isEmpty() &&
                        parsed.change.admins == null &&
                        parsed.change.components.keys == setOf(ComponentsList.APP_COMPONENTS_ID)
                }
                if (!isActivationStatement) return@any false
                val pendingGroup = runCatching {
                    MlsGroup.restore(
                        MlsGroupState.decodeTls(proposal.pendingStateHex.hexToByteArray()),
                        MarmotGroupPolicy,
                    )
                }.getOrNull() ?: return@any false
                AccountDevicesV1.isRequired(pendingGroup.extensions)
            }
            check(!pendingActivation) {
                "A multi-device support proposal is already waiting for the group to sign"
            }
            GovernanceManager.propose(
                database = database,
                localChatRoom = localChatRoom,
                userPublicKey = localChatRoom.chatRoom.userPublicKey,
                sweepPool = false,
                propose = GovernanceManager.enablingAccountDevices,
            )
            return AccountDevicesActivationResult.PROPOSED_FOR_QUORUM
        }

        if (!engine.canPrepareLocalCommit(routingId)) {
            throw MarmotCommitPendingException(
                "An earlier change to this room is still waiting for a relay to accept it; try again in a moment"
            )
        }
        publishGatedCommit(localChatRoom) { manager, id ->
            manager.stageRequireAccountDevices(id)
        }
        return AccountDevicesActivationResult.ACTIVATED
    }

    /**
     * Turns "Allow peer-to-peer files" on or off for a current-profile room this device
     * administers: `webtorrent-v1` added to or taken off the group's media policy (`0x800b`),
     * everything else on it kept. docs/p2p-media-webtorrent.md, D6 and Phase 7.
     *
     * The setting is signed group state, so the change is a commit. In a governed room it is
     * proposed for the group's signature, as every change to such a room is, and lands when
     * the quorum signs; anywhere else it goes through the publish gate as an admin's commit.
     * Nothing happens when the group already says [allowed]. The policy is read again from
     * the state the commit is built on, so a change that landed in between is kept.
     */
    suspend fun setPeerToPeerFiles(localChatRoom: LocalChatRoom, allowed: Boolean) =
        runWithGateRollbackOnFailure { setPeerToPeerFilesTx(localChatRoom, allowed) }

    @Transaction
    open suspend fun setPeerToPeerFilesTx(localChatRoom: LocalChatRoom, allowed: Boolean) {
        require(localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT) { "Only a current-profile room has a media policy" }
        val group = database.marmotEngine.groupFor(localChatRoom.routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        check(group.isLocalAdmin()) { "Only an admin can change whether this group allows peer-to-peer files" }
        if (GroupMediaPolicy.allowsPeerToPeerFiles(group.currentGroupState().encryptedMedia) == allowed) return

        if (GovernanceGate.isGoverned(group)) {
            // One change to the setting waits for the group's signature at a time: a second
            // tap would start a second signing session for the same epoch, and only one of
            // them could ever land.
            check(!mediaChangeAwaitsSignature(localChatRoom, group)) {
                "A change to peer-to-peer files is already waiting for the group's signature"
            }
            GovernanceManager.propose(
                database, localChatRoom, localChatRoom.chatRoom.userPublicKey,
                propose = GovernanceManager.peerToPeerFiles(allowed),
            )
            return
        }

        publishGatedCommit(localChatRoom) { manager, id ->
            val live = manager.getGroup(id) ?: throw MarmotMissingChatGroupException("No live group for $id")
            val policy = checkNotNull(GroupMediaPolicy.change(live.currentGroupState().encryptedMedia, allowed)) {
                "The group already says this"
            }
            manager.stageAppDataUpdate(id, EncryptedMediaPolicyV2.COMPONENT_ID, policy)
        }
    }

    /**
     * Renames [localChatRoom], changes its description, or both, as an admin: one commit
     * carrying an `app_data_update` of the group profile (`marmot.group.profile.v1`, `0x8001`),
     * which is how the current profile changes one GroupContext component without rewriting the
     * rest, and how MDK renames a group.
     *
     * [name] and [description] are what a person reads, and null keeps what the group says. The
     * description's addressing lines -- the `Room id:` every joiner keys the room on, a keyed
     * room's `Shared key path:` -- are carried over ([MarmotGroupProfileEdit]); a rename never
     * drops them. Nothing happens when the profile already says it.
     *
     * Like [setPeerToPeerFiles]: refused for a member who is not an admin, the same refusal as
     * every admin-gated change; proposed for the group's signature in a governed room; anywhere
     * else through the publish gate, so a second change before the first is accepted throws
     * [MarmotCommitPendingException]. The profile is read again from the state the commit is
     * built on, so a change to it that landed in between is kept. Every device, this one
     * included, follows the new profile onto the room when the commit is applied
     * ([MarmotInboundManager.processGroupMembershipChanges]).
     */
    suspend fun renameGroup(localChatRoom: LocalChatRoom, name: String?, description: String?) =
        runWithGateRollbackOnFailure { renameGroupTx(localChatRoom, name, description) }

    @Transaction
    open suspend fun renameGroupTx(localChatRoom: LocalChatRoom, name: String?, description: String?) {
        require(localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT) { "Only a current-profile room can be renamed" }
        val group = database.marmotEngine.groupFor(localChatRoom.routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        check(group.isLocalAdmin()) { "Only an admin can rename this group" }
        val current = group.currentGroupState().profile
        if (MarmotGroupProfileEdit.edit(current, name, description) == current) return

        if (GovernanceGate.isGoverned(group)) {
            GovernanceManager.propose(database, localChatRoom, localChatRoom.chatRoom.userPublicKey) { copy ->
                val profile = MarmotGroupProfileEdit.edit(copy.currentGroupState().profile, name, description)
                copy.proposeAppDataUpdate(GroupProfileV1.COMPONENT_ID, profile.encode())
            }
            return
        }

        publishGatedCommit(localChatRoom) { manager, id ->
            val live = manager.getGroup(id) ?: throw MarmotMissingChatGroupException("No live group for $id")
            val profile = MarmotGroupProfileEdit.edit(live.currentGroupState().profile, name, description)
            manager.stageAppDataUpdate(id, GroupProfileV1.COMPONENT_ID, profile.encode())
        }
    }

    /**
     * Whether a change to [localChatRoom]'s media policy, proposed at [group]'s epoch, is still
     * waiting for the group's signature: a proposal whose pending state sets the media component
     * to other than it now says, and whose signing session is still going.
     *
     * A proposal whose session failed, or is gone, will never be signed, so it waits for nothing.
     * It is marked stale here, and the person can propose again.
     */
    internal suspend fun mediaChangeAwaitsSignature(localChatRoom: LocalChatRoom, group: MlsGroup): Boolean {
        val now = group.currentGroupState().encryptedMedia?.encode()
        return database.governanceProposalDao().getForRoom(localChatRoom.chatRoom.id)
            .filter { it.stage == GovernanceProposalStage.SIGNING && it.epoch == group.epoch }
            .filter { proposal ->
                val session = database.frostSigningSessionDao().getSessionById(proposal.frostSigningSessionId, localChatRoom.chatRoom.userPublicKey)
                val signing = session != null && session.stage != FrostSigningStage.FAILED
                if (!signing) database.governanceProposalDao().markStaleIfSigning(proposal.id, Clock.System.now())
                signing
            }
            .any { proposal ->
                val pending = runCatching {
                    MlsGroup.restore(
                        MlsGroupState.decodeTls(proposal.pendingStateHex.hexToByteArray()),
                        com.vitorpamplona.marmot.groups.MarmotGroupPolicy,
                    ).currentGroupState().encryptedMedia?.encode()
                }.getOrNull()
                pending != null && !pending.contentEquals(now)
            }
    }

    /**
     * Disbands a current-profile room, as an admin.
     *
     * Two commits when the group predates the lifecycle component -- one that
     * enables disbanding, then the disband itself -- and one otherwise. The gate is
     * raised first and is durable: a disband that is only in memory is lost by the
     * crash between raising it and publishing the commit. The second step, where
     * there is one, is taken by [continueDisband] when the first is accepted.
     */
    suspend fun disband(localChatRoom: LocalChatRoom) =
        runWithGateRollbackOnFailure { disbandTx(localChatRoom) }

    @Transaction
    open suspend fun disbandTx(localChatRoom: LocalChatRoom) {
        require(localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT) { "Only a current-profile room can be disbanded" }
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val group = engine.groupFor(routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        require(group.isLocalAdmin()) { "Only an admin can disband the group" }

        // A governed room ends only with the group's signature. One that has not yet
        // agreed it can be disbanded agrees to that first, as its own signed change.
        if (GovernanceGate.isGoverned(group)) {
            val me = localChatRoom.chatRoom.userPublicKey
            if (group.currentGroupState().requires(AppComponentIds.GROUP_LIFECYCLE_V1)) {
                GovernanceManager.propose(database, localChatRoom, me, propose = GovernanceManager.disbanding)
                return
            }
            GovernanceManager.propose(database, localChatRoom, me, propose = GovernanceManager.enablingDisbanding)
            throw IllegalStateException("The group first has to agree it can be disbanded, and that has been proposed. Disband again once the group has signed it")
        }

        if (!engine.canPrepareLocalCommit(routingId)) {
            throw MarmotCommitPendingException(
                "An earlier change to this room is still waiting for a relay to accept it; try again in a moment"
            )
        }

        engine.gate.raiseGate(routingId, LocalOutboundGate.DISBANDING)
        continueDisband(localChatRoom)
    }

    /**
     * The next disband commit for a room under the `DISBANDING` gate, or nothing
     * when the group is disbanded already or a commit is still in flight.
     */
    open suspend fun continueDisband(localChatRoom: LocalChatRoom) {
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val group = engine.groupFor(routingId) ?: return
        if (engine.outboundGate(routingId) != LocalOutboundGate.DISBANDING) return
        if (group.currentGroupState().isDisbanded) return
        // The gate this device raised is the one it is acting under, so it is the
        // one exception to "no commit while gated".
        if (!engine.canPrepareLocalCommit(routingId, ignoringGate = LocalOutboundGate.DISBANDING)) return

        val lifecycleRequired = group.currentGroupState().requires(AppComponentIds.GROUP_LIFECYCLE_V1)
        publishGatedCommitIgnoringGate(localChatRoom) { manager, id ->
            if (lifecycleRequired) manager.stageDisband(id) else manager.stageEnableDisbanding(id)
        }
    }

    /** [publishGatedCommit] for the device acting under a gate it raised itself. */
    private suspend fun publishGatedCommitIgnoringGate(
        localChatRoom: LocalChatRoom,
        relays: List<String> = Relays.DefaultDMRelayList.map { it.url },
        stage: suspend (MlsGroupManager, HexKey) -> MlsGroupManager.StagedCommit,
    ): GroupEvent {
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        var published: GroupEvent? = null
        engine.prepareGatedCommit(
            routingId = routingId,
            relays = relays,
            ignoringGate = LocalOutboundGate.DISBANDING,
            persistInTransaction = { commitResult, preparedObligationId ->
                published = publishCommit(
                    chatRoomId = localChatRoom.chatRoom.id,
                    routingId = routingId,
                    userPublicKey = localChatRoom.chatRoom.userPublicKey,
                    commitResult = commitResult,
                    peerKeyPackageEventId = MarmotCommitResult.NO_INVITEE,
                    obligationId = preparedObligationId,
                    relays = relays,
                )
            },
            stage = stage,
        )
        return checkNotNull(published) { "Disband commit transaction completed without publishing event" }
    }

    /**
     * Leaves a current-profile room: a standalone `SelfRemove` proposal on the wire
     * for an admin to commit, the local state dropped, the gate raised, and the
     * room closed on this device.
     *
     * One-way. The proposal is a `PublicMessage` outer-encrypted with the epoch's
     * exporter secret, which the manager hands back with the bytes; it is not a
     * commit, so it waits on no relay -- there is no state of ours it would make
     * canonical. A legacy room has no such proposal to send: its leave is the
     * local flag and the line it always was.
     */
    suspend fun leave(localChatRoom: LocalChatRoom, relays: List<String>? = null) =
        runWithGateRollbackOnFailure { leaveTx(localChatRoom, relays) }

    @Transaction
    open suspend fun leaveTx(localChatRoom: LocalChatRoom, relays: List<String>? = null) {
        require(localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT) { "Only a current-profile room leaves by proposal" }
        val engine = database.marmotEngine
        val routingId = localChatRoom.routingId
        val group = engine.groupFor(routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")

        // The library refuses an admin's SelfRemove -- an admin self-demotes first --
        // and the only admin cannot even do that without leaving the group ungoverned.
        // Said here, before anything is raised or dropped, in words a person can act on.
        if (group.isLocalAdmin()) {
            throw IllegalStateException(
                if (group.currentAdminIdentities().size > 1) "An admin cannot leave; hand over admin first"
                else "The only admin cannot leave; make another member an admin, or disband the group"
            )
        }

        val targetRelays = relays ?: deliveryRelaysForRoom(localChatRoom, group).map { it.url }

        engine.awaitSettled(routingId)
        engine.gate.raiseGate(routingId, LocalOutboundGate.LEAVING)
        val (framedProposal, exporterSecret) = engine.groupManager.leaveGroup(routingId)

        val template = GroupEvent.build(
            encryptedContentBase64 = GroupEventEncryption.encrypt(framedProposal, exporterSecret),
            nostrGroupId = routingId,
        )
        val proposalEvent: GroupEvent = NostrSignerInternal(KeyPair()).sign(template)
        database.nostrEventDao().upsert(
            NostrEvent(
                id = proposalEvent.id,
                createdAt = Instant.fromEpochSeconds(proposalEvent.createdAt),
                content = proposalEvent.content,
                sig = proposalEvent.sig,
                tags = proposalEvent.tags,
                kind = proposalEvent.kind,
                pubKey = proposalEvent.pubKey,
            )
        )
        database.broadcastNostrEventRequestDao().insert(
            targetRelays.map { BroadcastNostrEventRequest(nostrEventId = proposalEvent.id, relayURL = it) }
        )

        announceMembership(
            chatRoomId = localChatRoom.chatRoom.id,
            userPublicKey = localChatRoom.chatRoom.userPublicKey,
            messageType = ChatMessage.TYPE_MEMBER_LEFT,
            content = "You left the group",
        )
        // Re-read rather than copied: `leaveGroup` dropped the room's state through
        // the store, and the row this function was handed still carries it.
        database.chatRoomDao().findChatRoomById(localChatRoom.chatRoom.id)?.let { fresh ->
            database.chatRoomDao().upsert(fresh.chatRoom.copy(leftGroupAt = Clock.System.now()))
            try {
                database.marmotEngine.forgetKnownOrdinaryRoom(fresh.routingId)
            } catch (_: IllegalStateException) {
                // Engine not initialized or database wiped; nothing to unlatch.
            }
        }
    }

    enum class WelcomeDeliveryOutcome {
        /** Newly queued the Welcome `GiftWrapPayload` for delivery. */
        QUEUED,
        /** Deterministic Welcome `GiftWrapPayload` was already queued by an earlier attempt. */
        ALREADY_QUEUED,
        /** Failed to queue the Welcome `GiftWrapPayload`; caller must leave follow-through retryable. */
        FAILED,
    }

    /**
     * Put the invitee's Welcome on the outbound queue.
     *
     * Returns a [WelcomeDeliveryOutcome] distinguishing newly queued, already queued (idempotent
     * retry), and failed delivery so deferred commit follow-through never marks a failed Welcome
     * delivery as completed (M10).
     */
    suspend fun deliveryWelcome(
        chatRoomId: HexKey,
        userPublicKey: HexKey,
        welcomeBytes: ByteArray,
        peerKeyPackageEventId: HexKey,
        relays: List<String>,
        createdAt: Instant
    ): WelcomeDeliveryOutcome {
        try {
            val welcomeBase64 = Base64.encode(
                source = welcomeBytes
            )

            // GiftWrap...
            val welcomeEvent = WelcomeEvent.build(
                welcomeBase64 = welcomeBase64,
                createdAt = createdAt.epochSeconds,
                keyPackageEventId = peerKeyPackageEventId,
                relays = relays.map { NormalizedRelayUrl(it) },
                // The hint a joiner checks against the group's own routing component:
                // the room's address, not its id.
                nostrGroupId = database.marmotRoutingDao().activeRoutingIdFor(chatRoomId),
            )
            // A Welcome travels as a NIP-17 wrap, and expires like one: after at least the
            // ceremony floor, since the invitee may not open the app for days
            // (docs/disappearing-messages.md, D2). Stamped before the id is hashed.
            val welcomeTags = DisappearingSettingsStore(database).stamp(
                chatRoomId, userPublicKey, welcomeEvent.kind, welcomeEvent.createdAt, welcomeEvent.tags,
            )
            // Compute welcomeEventId
            val welcomeEventId = EventHasher.hashId(
                pubKey = userPublicKey,
                kind = welcomeEvent.kind,
                tags = welcomeTags,
                createdAt = welcomeEvent.createdAt,
                content = welcomeEvent.content
            )
            logger.d("Welcome Event Id: $welcomeEventId")

            // Deterministic Welcome payloads may already be queued if a prior publish follow-through
            // succeeded on another relay or crashed before flipping BroadcastNostrEventRequest to
            // PUBLISHED. Treat an existing payload as already delivered so retries never throw a
            // duplicate-key error or emit a false failure announcement.
            if (database.giftWrapPayloadDao().getById(welcomeEventId) != null) {
                logger.d("Welcome payload $welcomeEventId already queued; skipping duplicate insert")
                return WelcomeDeliveryOutcome.ALREADY_QUEUED
            }

            database.giftWrapPayloadDao().insert(
                GiftWrapPayload(
                    id = welcomeEventId,
                    publicKey = userPublicKey,
                    chatRoomId = chatRoomId,
                    kind = welcomeEvent.kind,
                    tags = welcomeTags,
                    content = welcomeEvent.content,
                    createdAt = Instant.fromEpochSeconds(welcomeEvent.createdAt)
                )
            )

            // The invite's own transcript line is not written here. It used to be, and
            // that put nothing in the room for an invite into an established group --
            // where this runs a relay round trip later, if at all, and never at all if
            // the ack does not come. It also hung off the two lookups below, so a
            // missing key package or profile cost the line and not just the name.
            // `inviteMember` writes it when the invite is made instead; what this
            // function still owes the room is the failure below.
            try {
                database.marmotKeyPackageDao().getMarmotKeyPackageById(peerKeyPackageEventId)?.let { marmotKeyPackage ->
                    // Best-effort chronicle push; once GiftWrapPayload is inserted above, the
                    // Welcome is durably queued and a chronicle push hiccup must not report
                    // Welcome delivery as failed.
                    ChronicleManager.sendTo(
                        database = database,
                        chatRoomId = chatRoomId,
                        userPublicKey = userPublicKey,
                        recipient = marmotKeyPackage.publicKey,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (err: Throwable) {
                logger.w("Best-effort chronicle push behind Welcome failed (Welcome remains queued): ${err.message}")
            }

            return WelcomeDeliveryOutcome.QUEUED
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.e("Failed to deliver welcome:", e)

            // The room's only account of this. Its own runCatching because the
            // failure being reported may well be the database, and a throw from
            // here would be one the callers on the immediate path do not expect --
            // taking the invite's transaction down over a line about it.
            runCatching {
                announceInviteFailed(
                    chatRoomId = chatRoomId,
                    userPublicKey = userPublicKey,
                    peerPublicKey = database.marmotKeyPackageDao()
                        .getMarmotKeyPackageById(peerKeyPackageEventId)?.publicKey,
                    reason = e.message,
                )
            }.onFailure { logger.e("Failed to record the undelivered welcome:", it) }

            return WelcomeDeliveryOutcome.FAILED
        }
    }

    open suspend fun encryptAndSendMarmotInnerEvent(
        localChatRoom: LocalChatRoom,
        mlsGroup: MlsGroup,
        marmotInnerEvent: MarmotInnerEvent,
        nostrSignerSync: NostrSignerSync
    ): GroupEvent {
        mobi.giza.compose.extension.HostExtensions.current.refuseLocalOnly(marmotInnerEvent.kind, "a Marmot message")
        return sendWithLinkPreviewRetry(
            marmotInnerEvent,
            NostrSignerInternal(nostrSignerSync.keyPair),
        ) { candidate, preWrapped ->
            encryptAndSendMarmotInnerEvent(
                localChatRoom = localChatRoom,
                mlsGroup = mlsGroup,
                marmotInnerEvent = candidate,
                senderPublicKey = nostrSignerSync.pubKey,
                preWrappedDirectMessage = preWrapped,
            )
        }
    }

    internal suspend fun sendWithLinkPreviewRetry(
        marmotInnerEvent: MarmotInnerEvent,
        signer: NostrSigner,
        sendAttempt: suspend (candidate: MarmotInnerEvent, preWrappedDirectMessage: GiftWrapEvent?) -> GroupEvent,
    ): GroupEvent {
        mobi.giza.compose.extension.HostExtensions.current.refuseLocalOnly(marmotInnerEvent.kind, "a Marmot message")
        var candidate = resolveInnerEventBeforeWrap(marmotInnerEvent, signer.pubKey)
            ?: throw LinkPreviewAlreadySentException()
        for (attempt in 0 until 2) {
            val preWrapped = candidate.directMessageRecipientPublicKey?.let { recipient ->
                MarmotDirectMessage.wrap(
                    signer = signer,
                    recipientPublicKey = recipient,
                    kind = candidate.kind,
                    createdAt = candidate.createdAt.epochSeconds,
                    tags = candidate.tags,
                    content = candidate.content,
                )
            }
            beforeMarmotEncryptTxForTest?.invoke()
            try {
                return sendAttempt(candidate, preWrapped)
            } catch (e: LinkPreviewRevokedRetryException) {
                if (attempt == 1) throw e
                candidate = resolveInnerEventBeforeWrap(e.replacement, signer.pubKey)
                    ?: throw LinkPreviewAlreadySentException()
            }
        }
        error("Unreachable retry exhaustion")
    }

    private suspend fun resolveInnerEventBeforeWrap(
        marmotInnerEvent: MarmotInnerEvent,
        senderPublicKey: HexKey,
    ): MarmotInnerEvent? = database.withWriteTransaction {
        resolveMarmotInnerEventForSendInTx(marmotInnerEvent, senderPublicKey)
    }

    private suspend fun resolveMarmotInnerEventForSendInTx(
        marmotInnerEvent: MarmotInnerEvent,
        senderPublicKey: HexKey,
    ): MarmotInnerEvent? {
        val settingsStore = LinkPreviewSettingsStore(database)
        val dbRow = database.marmotInnerEventDao().getById(marmotInnerEvent.id)
        if (dbRow == null && LinkPreviewSettingsStore.hasPreviewTag(marmotInnerEvent.tags)) {
            val mappedId = settingsStore.lookupStrippedReplacementIdInTx(
                scope = LinkPreviewSettingsStore.SCOPE_MARMOT,
                userPublicKey = marmotInnerEvent.publicKey,
                oldId = marmotInnerEvent.id,
            )
            val strippedRow = mappedId?.let { database.marmotInnerEventDao().getById(it) }
            if (mappedId != null) {
                return if (strippedRow == null || strippedRow.marmotGroupEventId != null || strippedRow.deletedAt != null) {
                    null
                } else {
                    strippedRow
                }
            }
            if (!settingsStore.get(senderPublicKey).generateLinkPreviews) {
                val strippedTags = LinkPreviewSettingsStore.stripPreviewTags(marmotInnerEvent.tags)
                val strippedId = LinkPreviewSettingsStore.strippedRumorId(
                    pubKey = marmotInnerEvent.publicKey,
                    createdAt = marmotInnerEvent.createdAt.epochSeconds,
                    kind = marmotInnerEvent.kind,
                    tags = strippedTags,
                    content = marmotInnerEvent.content,
                )
                return marmotInnerEvent.copy(id = strippedId, tags = strippedTags)
            }
            return marmotInnerEvent
        }
        val current = dbRow ?: marmotInnerEvent
        if (
            dbRow != null &&
            (dbRow.marmotGroupEventId != null || dbRow.deletedAt != null) &&
            LinkPreviewSettingsStore.hasPreviewTag(dbRow.tags)
        ) {
            return null
        }
        if (
            LinkPreviewSettingsStore.hasPreviewTag(current.tags) &&
            !settingsStore.get(senderPublicKey).generateLinkPreviews
        ) {
            if (dbRow != null) {
                val stripped = settingsStore.stripQueuedMarmotInnerEventInTx(dbRow) ?: return null
                return if (stripped.marmotGroupEventId != null || stripped.deletedAt != null) null else stripped
            }
            val strippedTags = LinkPreviewSettingsStore.stripPreviewTags(current.tags)
            val strippedId = LinkPreviewSettingsStore.strippedRumorId(
                pubKey = current.publicKey,
                createdAt = current.createdAt.epochSeconds,
                kind = current.kind,
                tags = strippedTags,
                content = current.content,
            )
            return current.copy(id = strippedId, tags = strippedTags)
        }
        return current
    }

    private suspend fun resolveEffectiveMarmotInnerEventInTx(
        marmotInnerEvent: MarmotInnerEvent,
        senderPublicKey: HexKey,
    ): MarmotInnerEvent {
        val resolved = resolveMarmotInnerEventForSendInTx(marmotInnerEvent, senderPublicKey)
            ?: throw LinkPreviewAlreadySentException()
        if (
            resolved.directMessageRecipientPublicKey != null &&
            (resolved.id != marmotInnerEvent.id ||
                LinkPreviewSettingsStore.hasPreviewTag(marmotInnerEvent.tags) != LinkPreviewSettingsStore.hasPreviewTag(resolved.tags))
        ) {
            throw LinkPreviewRevokedRetryException(resolved)
        }
        return resolved
    }

    open suspend fun encryptAndSendMarmotInnerEvent(
        localChatRoom: LocalChatRoom,
        mlsGroup: MlsGroup,
        marmotInnerEvent: MarmotInnerEvent,
        senderPublicKey: HexKey,
        preWrappedDirectMessage: GiftWrapEvent? = null,
    ): GroupEvent {
        // A host kind that stays on the device is never put in a group message.
        mobi.giza.compose.extension.HostExtensions.current.refuseLocalOnly(marmotInnerEvent.kind, "a Marmot message")
        return runWithGateRollbackOnFailure {
            encryptAndSendMarmotInnerEventTx(
                localChatRoom = localChatRoom,
                mlsGroup = mlsGroup,
                marmotInnerEvent = marmotInnerEvent,
                senderPublicKey = senderPublicKey,
                preWrappedDirectMessage = preWrappedDirectMessage,
            )
        }
    }

    @Transaction
    open suspend fun encryptAndSendMarmotInnerEventTx(
        localChatRoom: LocalChatRoom,
        mlsGroup: MlsGroup,
        marmotInnerEvent: MarmotInnerEvent,
        senderPublicKey: HexKey,
        preWrappedDirectMessage: GiftWrapEvent? = null,
        beforeDeliveryReceiptCreation: suspend () -> Unit = {},
    ): GroupEvent {
        // Guard the transaction entry point itself so direct callers cannot bypass the wrappers.
        mobi.giza.compose.extension.HostExtensions.current.refuseLocalOnly(marmotInnerEvent.kind, "a Marmot message")
        if (marmotInnerEvent.kind == DeliveryReceipt.KIND) {
            // This check shares the write transaction with outbound event creation. An opt-out
            // therefore commits either before this guard (cancel) or after the send (too late to
            // recall), never between a pre-check and event creation. A stale queue emission whose
            // row was already deleted or sent is cancelled too.
            val queued = database.marmotInnerEventDao().getById(marmotInnerEvent.id)
            val enabled = DeliveryReceiptSettingsStore(database).isEnabled(senderPublicKey)
            if (
                !enabled ||
                queued == null ||
                queued.publicKey != senderPublicKey ||
                queued.marmotGroupEventId != null ||
                queued.deletedAt != null
            ) {
                throw DeliveryReceiptSendCancelledException()
            }
            beforeDeliveryReceiptCreation()
        }

        val effectiveInnerEvent = resolveEffectiveMarmotInnerEventInTx(
            marmotInnerEvent = marmotInnerEvent,
            senderPublicKey = senderPublicKey,
        )

        // The room's profile decides the shape of what goes into MLS and which
        // pipeline encrypts it. See docs/marmot-v2.md, Phase 2: it is the feature
        // flag for every wire change an old build cannot read, because a
        // current-profile room admits only leaves that carry an identity proof, and
        // only a build past Phase 3 can make one; and Phase 5: a current-profile
        // room's group is the engine's, not this function's argument.
        val isCurrentProfileRoom = localChatRoom.chatRoom.marmotProfile() == MarmotProfile.CURRENT

        // A message carrying files goes out in the epoch their keys came from, or not at all: its
        // receivers derive the key from the epoch it arrives in (docs/p2p-media-webtorrent.md,
        // Phase 5). Read from the row as it is now, since one this caller read earlier may have
        // been replaced by its files being encrypted again.
        val pinnedEpoch: Long? = if (
            effectiveInnerEvent.directMessageRecipientPublicKey == null &&
            AttachmentEpochs.carriesEncryptedMedia(effectiveInnerEvent.tags)
        ) {
            val stored = database.marmotInnerEventDao().getById(effectiveInnerEvent.id)
            if (stored == null || stored.marmotGroupEventId != null) throw AttachmentMessageReplacedException(effectiveInnerEvent.id)
            database.chatAttachmentDao().getByMessage(effectiveInnerEvent.id).filter { it.isOwn }.firstNotNullOfOrNull { it.epoch }
        } else {
            null
        }

        val plainTextBytes: ByteArray = effectiveInnerEvent.directMessageRecipientPublicKey?.let { recipient ->
            val wrap = requireNotNull(preWrappedDirectMessage) {
                "Direct message ${effectiveInnerEvent.id} must be pre-wrapped before entering the transaction"
            }

            if (isCurrentProfileRoom) {
                // Inside an unsigned envelope authored by the sender, which is what
                // a conformant peer accepts. The bare wrap is signed and names a
                // throwaway key, and fails their author check twice over.
                MarmotDirectMessage.envelope(
                    senderPublicKey = senderPublicKey,
                    recipientPublicKey = recipient,
                    wrap = wrap,
                    createdAt = effectiveInnerEvent.createdAt.epochSeconds,
                ).encodeToPayload()
            } else {
                // The bare wrap, signature and all: the one shape every build in a
                // legacy room reads, through the carve-out in mip03Rejection.
                wrap.toJson().encodeToByteArray()
            }
        } ?: run {
            val rumor = RumorAssembler.assembleRumor<Event>(
                pubKey = senderPublicKey,
                ev = EventTemplate(
                    createdAt = effectiveInnerEvent.createdAt.epochSeconds,
                    content = effectiveInnerEvent.content,
                    tags = effectiveInnerEvent.tags,
                    kind = effectiveInnerEvent.kind
                )
            )

            // The canonical Marmot app event: six members and no `sig`. The rumor
            // serialised as an Event carries `"sig":""`, which a conformant decoder
            // refuses outright -- a payload with a signature would be a standalone
            // relay event, republishable as a signed statement by its author. The
            // id does not move, because NIP-01 never hashed the signature, so every
            // row filed under this event's id stays valid, and every build already
            // in the field reads the shape: Event.fromJsonOrNull defaults a missing
            // signature. This switch alone needs no gating.
            MarmotAppEvent.fromEvent(rumor).encodeToPayload()
        }

        logger.d("plainTextBytes: ${plainTextBytes.size}B")

        val (groupEvent: GroupEvent, sentEpoch: Long?) = if (isCurrentProfileRoom) {
            // The library's outbound processor over the engine's live group: MLS
            // encrypt, the outer layer, the template with its expiration, the
            // ephemeral signer -- and the manager persists the ratchet it advanced,
            // so nothing here writes the room's state. The `mlsGroup` this function
            // was handed is another instance of the same group and is not used to
            // encrypt: two instances of one ratchet is how a message gets a key the
            // other side has already moved past.
            val engine = database.marmotEngine
            val liveGroup = engine.groupFor(localChatRoom.routingId)
                ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
            // Not while a fork is being settled: a message keyed under the branch
            // that loses is one no peer can read. The row stays queued if the
            // pass outlasts the wait.
            engine.awaitSettled(localChatRoom.routingId)
            // The epoch is checked under the lock the manager encrypts and applies commits under,
            // so no commit lands between the check and the encryption.
            val built = try {
                engine.outbound.buildGroupEventFromBytes(localChatRoom.routingId, plainTextBytes, expectedEpoch = pinnedEpoch)
            } catch (e: MarmotEpochMovedException) {
                AttachmentEpochs.report(effectiveInnerEvent.id)
                throw AttachmentEpochMovedException(effectiveInnerEvent.id, e.expected, e.current)
            }
            built.signedEvent to (built.epoch ?: liveGroup.epoch)
        } else {
            // Through the cache the inbound path reads with, not the `mlsGroup` this function was
            // handed (Curare's F3, docs/mls-skipped-keys.md). That one is rebuilt from a row the
            // caller read earlier, so encrypting with it and writing it back both looked to the cache
            // like another writer -- costing the receiver's skipped keys -- and wound the ratchet back
            // to wherever that row was: two sends from one stale room went out at one generation, and
            // the other side could read only the first.
            //
            // The state is read here, inside this transaction, and only the state column is written.
            // The key and the column are the inbound path's (NostrDao.indexLegacyMarmotGroupEvent),
            // which takes the writer connection before the cache's lock as this transaction does -- on
            // a reindex and a publish too, which are not transactions -- so the order is the same
            // every way in. Taking this lock outside the transaction would only turn the cycle round.
            val chatRoomId = localChatRoom.chatRoom.id
            val storedStateHex = database.chatRoomDao().getMlsGroupState(chatRoomId)
            MlsGroupCache.withGroup(
                chatRoomId = chatRoomId,
                storedStateHex = storedStateHex,
                build = { localChatRoom.chatRoom.copy(mlsGroupState = storedStateHex).toMlsGroup() },
                // The ratchet advanced; persist it, or the next message reuses a key.
                save = { stateHex -> database.chatRoomDao().updateMlsGroupState(chatRoomId, stateHex) },
            ) { liveGroup ->
                // This is the group that encrypts, so its epoch is the one the message goes out in.
                if (pinnedEpoch != null && liveGroup.epoch != pinnedEpoch) {
                    AttachmentEpochs.report(effectiveInnerEvent.id)
                    throw AttachmentEpochMovedException(effectiveInnerEvent.id, pinnedEpoch, liveGroup.epoch)
                }

                // Step 1: MLS encrypt
                val mlsCipherText = liveGroup.encrypt(plainTextBytes)
                logger.d("mlsCipherText: ${mlsCipherText.size}B")

                // Step 2: Outer ChaCha20-Poly1305 encryption
                val exportKey = liveGroup.exporterSecret()
                val encryptedContent = GroupEventEncryption.encrypt(
                    mlsMessageBytes = mlsCipherText,
                    groupKey = exportKey
                )

                // Step 3: Build the GroupEvent template (auto-apply NIP-40 expiration
                // if the group has disappearing_message_secs configured per MIP-01/03).
                val createdAt = TimeUtils.now()
                val expirationTime = disappearingExpiration(liveGroup, createdAt)

                // No `encoding` tag. `transports/nostr.md`: a sender MUST NOT add one to any
                // event shape -- a receiver that switched decoders on it could be steered
                // into a different parse of the same bytes -- and the commit template below
                // never carried one either.
                val template = GroupEvent.build(
                    encryptedContentBase64 = encryptedContent,
                    nostrGroupId = localChatRoom.routingId,
                    createdAt = createdAt,
                ) {
                    if (expirationTime != null) expiration(expirationTime)
                }

                // Step 4: Sign with a fresh ephemeral keypair
                val ephemeralSigner = NostrSignerInternal(KeyPair())
                val signed: GroupEvent = ephemeralSigner.sign(template)

                signed to liveGroup.epoch
            } ?: throw MarmotMissingChatGroupException("No usable group state for $chatRoomId")
        }
        logger.d("groupEvent: id=${groupEvent.id.take(8)}… kind=${groupEvent.kind}")

        // A message's files last as long as it does, and it lasts from when it goes out, which a
        // queue or a re-key can make later than it was written (docs/p2p-media-webtorrent.md, D9).
        if (pinnedEpoch != null) {
            val goesAt = groupEvent.expiration()?.let { Instant.fromEpochSeconds(it) }
            database.chatAttachmentDao().getByMessage(effectiveInnerEvent.id).filter { it.isOwn }.forEach { attachment ->
                database.chatAttachmentDao().setMessageExpiry(
                    messageEventId = attachment.messageEventId,
                    position = attachment.position,
                    messageExpiresAt = goesAt,
                    seedingEndsAt = attachment.seedingEndsAt?.let {
                        Instant.fromEpochSeconds(MediaLifetimes.seedingEndsAt(groupEvent.createdAt, goesAt?.epochSeconds))
                    },
                )
            }
        }

        val outerEvent = NostrEvent(
            id = groupEvent.id,
            tags = groupEvent.tags,
            createdAt = Instant.fromEpochSeconds(groupEvent.createdAt),
            content = groupEvent.content,
            sig = groupEvent.sig,
            kind = groupEvent.kind,
            pubKey = groupEvent.pubKey
        )

        val outerGroupEvent = MarmotGroupEvent(
            id = groupEvent.id,
            createdAt = Instant.fromEpochSeconds(groupEvent.createdAt),
            expiresAt = groupEvent.expiration()?.let { Instant.fromEpochSeconds(it) },
            encryptedContent = groupEvent.encryptedContent(),
            chatRoomId = localChatRoom.chatRoom.id,
            userPublicKey = groupEvent.pubKey,
            publicKey = groupEvent.pubKey,
            signature = groupEvent.sig,
        )

        if (effectiveInnerEvent.kind == mobi.giza.compose.nostr.storedsecret.StoredSecretEvents.DEAL) {
            val shouldBroadcast = mobi.giza.compose.managers.StoredSecretManager.fileDealTransport(
                database = database,
                innerEvent = effectiveInnerEvent,
                outerEvent = outerEvent,
                outerGroupEvent = outerGroupEvent,
                outerGroupEventId = groupEvent.id,
            )
            if (!shouldBroadcast) return groupEvent
        } else {
            val deviceStores = database.marmotEngine.deviceStores
            database.withWriteTransaction {
                database.nostrEventDao().upsert(outerEvent)
                database.marmotGroupEventDao().upsert(outerGroupEvent)
                database.marmotInnerEventDao().upsert(
                    effectiveInnerEvent.copy(
                        marmotGroupEventId = groupEvent.id,
                        // A direct message's plaintext is already on its ChatMessage row, which is
                        // the sender's only copy of it. A second one here would be cleartext left
                        // in a table that otherwise holds nothing but wire events.
                        content = if (effectiveInnerEvent.directMessageRecipientPublicKey != null) {
                            ""
                        } else {
                            effectiveInnerEvent.content
                        },
                    ),
                )
                if (
                    deviceStores != null &&
                    effectiveInnerEvent.directMessageRecipientPublicKey == null &&
                    deviceStores.ownerPublicKey.equals(localChatRoom.chatRoom.userPublicKey, ignoreCase = true) &&
                    mobi.giza.compose.managers.DeviceGroupHistoryPolicy.isExportableEventContent(
                        kind = effectiveInnerEvent.kind,
                        tags = effectiveInnerEvent.tags,
                        content = effectiveInnerEvent.content,
                    )
                ) {
                    deviceStores.recordHistoryEventMetaInTx(
                        nostrGroupId = localChatRoom.routingId,
                        eventId = effectiveInnerEvent.id,
                        epoch = sentEpoch,
                        expiresAt = groupEvent.expiration(),
                    )
                }
            }
        }

        // Keyed on the queued row, not on `innerEvent.id`. For a direct message those
        // differ -- the row is the rumor, the wire event is the wrap built around it --
        // and the wrap's id matches no ChatMessage, so this lookup comes back null. That
        // costs only the transcript linkage, not the send.
        val chatMessageOrNull = database.chatMessageDao().getChatMessagesByMarmotInnerEventId(effectiveInnerEvent.id)

        logger.d("chatMessageOrNull: id=${chatMessageOrNull?.id}")

        val activeGroup = if (isCurrentProfileRoom) {
            database.marmotEngine.groupFor(localChatRoom.routingId)
        } else {
            mlsGroup
        }
        val deliveryRelays = deliveryRelaysForRoom(localChatRoom, activeGroup)
        val delivery = MarmotDelivery.plan(
            groupEventId = groupEvent.id,
            relays = deliveryRelays,
            chatMessage = chatMessageOrNull,
        )

        // Sync broadcast to all the required relays. Unconditional, and before any
        // transcript bookkeeping: see MarmotDelivery for what gating it on a chat line
        // cost the signing sessions that have none.
        val broadcastNostrEventRequestIds =
            database.broadcastNostrEventRequestDao().insert(delivery.broadcasts)

        chatMessageOrNull?.let { chatMessage ->
            database.chatMessageNostrEventRelationDao().upsert(
                ChatMessageNostrEventRelation(
                    chatMessageId = chatMessage.id,
                    nostrEventId = groupEvent.id
                )
            )

            database.chatMessageDao().upsert(
                chatMessage.copy(
                    marmotGroupEventId = groupEvent.id
                )
            )

            broadcastNostrEventRequestIds.forEach { broadcastNostrEventRequestId ->
                database.chatMessageBroadcastNostrEventRequestRelationDao().upsert(
                    ChatMessageBroadcastNostrEventRequestRelation(
                        chatMessageId = chatMessage.id,
                        broadcastNostrEventRequestId = broadcastNostrEventRequestId
                    )
                )
            }

            // Who the message was for, read from the epoch it was just encrypted to -- encrypting
            // does not move the epoch -- or the one person a direct message names. Never the
            // sender (docs/delivery-receipts.md, D2 and D3).
            if (chatMessage.isUserMessage) {
                val sender = senderPublicKey.lowercase()
                val recipients = effectiveInnerEvent.directMessageRecipientPublicKey
                    ?.let { listOf(it.lowercase()) }
                    ?: activeGroup?.members().orEmpty().mapNotNull { (_, leafNode) ->
                        (leafNode.credential as? Credential.Basic)?.identity?.toHexKey()?.lowercase()
                    }
                database.chatMessageRecipientDao().insertAll(
                    recipients.distinct().filter { it != sender }.map { recipient ->
                        ChatMessageRecipient(chatMessageId = chatMessage.id, recipientPublicKey = recipient)
                    }
                )
                // Owed to each member over the Bluetooth mesh as well (docs/bluetooth-mesh.md, D6).
                // Only here, where a person wrote something: commits and protocol rounds never are.
                database.meshHandoffDao().insertAll(
                    mobi.giza.compose.mesh.carrier.MeshHandoffPlanner.plan(
                        nostrEventId = groupEvent.id,
                        recipients = recipients,
                        senderPublicKey = sender,
                        chatMessageId = chatMessage.id,
                        isUserMessage = true,
                        tags = groupEvent.tags,
                        nowSeconds = kotlin.time.Clock.System.now().epochSeconds,
                        meshOn = database.meshPreferencesDao().get(sender)?.enabled == true,
                        eventJsonBytes = groupEvent.toJson().encodeToByteArray().size,
                    )
                )
            }
        }

        return groupEvent
    }

    companion object {
        const val TAG = "MarmotOutboundDao"

        /** Why a keyed room's admins cannot be changed by one admin's commit yet. */
        const val KEYED_ROOM_REFUSAL =
            "This group's admins hold shares of its key, so changing them needs the group's signature. That isn't built yet"
    }
}