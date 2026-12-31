package mobi.giza.compose.managers

import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.foundation.appEvents.MarmotAppEvent
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.marmot.mip03GroupMessages.GroupEventEncryption
import com.vitorpamplona.mls.codec.TlsReader
import com.vitorpamplona.mls.codec.TlsWriter
import com.vitorpamplona.mls.DelicateMlsApi
import com.vitorpamplona.mls.crypto.MlsCipherSuite
import com.vitorpamplona.mls.framing.ContentType
import com.vitorpamplona.mls.framing.FramedContent
import com.vitorpamplona.mls.framing.Framing
import com.vitorpamplona.mls.framing.MlsMessage
import com.vitorpamplona.mls.framing.PrivateMessage
import com.vitorpamplona.mls.framing.PrivateMessageCodec
import com.vitorpamplona.mls.framing.PublicMessage
import com.vitorpamplona.mls.framing.SenderType
import com.vitorpamplona.mls.framing.WireFormat
import com.vitorpamplona.mls.group.GroupView
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupPolicy
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.group.PendingProposal
import com.vitorpamplona.mls.messages.Commit
import com.vitorpamplona.mls.messages.Proposal
import com.vitorpamplona.mls.messages.ProposalOrRef
import com.vitorpamplona.mls.schedule.SecretTree
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.marmot.mip03GroupMessages.GroupEvent
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import mobi.giza.compose.extensions.exporterSecret
import mobi.giza.compose.nostr.frost.GovernanceCarrierEvent
import mobi.giza.compose.nostr.frost.GovernanceChange
import mobi.giza.compose.nostr.frost.GovernanceEvents
import mobi.giza.compose.nostr.frost.GovernanceStatementEvent
import mobi.giza.compose.nostr.frost.OwnCommitEvent
import mobi.giza.compose.nostr.frost.RoomSignatureCheck

/**
 * The door every commit into a governed room comes through. docs/member-admin-promotion.md,
 * R2, the headline and Phase 4a.
 *
 * A room is governed when its state says so ([GovernanceMarker]). In one, a commit
 * sent bare is dropped before the engine sees it ([isBareCommit]), and a commit
 * arrives only inside an envelope ([admit]): the group's signature on a statement of
 * what it does, or -- for the commits that need nobody's (D6) -- its committer's own.
 *
 * Every verdict here is a function of the bytes and the group's state, nothing a
 * device happens to have seen, so every device reaches the same one. That is the
 * property the rule cannot do without: a device that applied a commit another
 * refused would be in a different group from then on.
 */
object GovernanceGate {

    /** The floor a governed room's state sets, or null when the room is not governed. */
    fun minimumAdmins(group: MlsGroup): Int? =
        if (KeyedRoomPathParser.isKeyedRoom(group)) GovernanceMarker.minimumAdmins(group.roomDescription()) else null

    fun isGoverned(group: MlsGroup): Boolean = minimumAdmins(group) != null

    /**
     * Whether [event] is a commit sent bare, read without processing it: the outer
     * layer peeled with any of [outerKeys] -- the current epoch's, then the retained
     * ones, because convergence can adopt a commit for an epoch already passed -- and
     * the MLS content type read from the header. An event no key opens is not
     * judged here; the engine cannot apply it either.
     */
    fun isBareCommit(event: GroupEvent, outerKeys: List<ByteArray>): Boolean {
        val mlsBytes = outerKeys.firstNotNullOfOrNull { key ->
            runCatching { GroupEventEncryption.decrypt(event.encryptedContent(), key) }.getOrNull()
        } ?: return false
        return runCatching {
            val message = MlsMessage.decodeTls(TlsReader(mlsBytes))
            when (message.wireFormat) {
                WireFormat.PUBLIC_MESSAGE -> PublicMessage.decodeTls(TlsReader(message.payload)).contentType == ContentType.COMMIT
                WireFormat.PRIVATE_MESSAGE -> PrivateMessage.decodeTls(TlsReader(message.payload)).contentType == ContentType.COMMIT
                else -> false
            }
        }.getOrDefault(false)
    }

    /** What an envelope's commit turned out to be, run on a copy of the group. */
    class Inspection(
        val before: GroupView,
        val proposals: List<PendingProposal>,
        val committer: HexKey?,
        val committerLeafIndex: Int,
        val after: MlsGroup,
    )

    /**
     * Runs [inner]'s commit on a throwaway copy of [group] and says what it did, or
     * null when the copy refuses it. The copy is given a policy that delegates to
     * Marmot's and records what it is shown, which is the commit's real list of
     * proposals and its committer. Only at the group's current epoch: an envelope
     * is good there or nowhere (D5).
     */
    fun inspect(group: MlsGroup, inner: GroupEvent): Inspection? = runCatching {
        val mlsBytes = GroupEventEncryption.decrypt(inner.encryptedContent(), group.exporterSecret())
        val recorder = RecordingPolicy()
        val copy = MlsGroup.restore(group.saveState(), recorder)
        copy.processFramedCommit(mlsBytes)
        val seen = recorder.seen ?: return null
        // Identities from the group as it stood before the commit, which [group]
        // still is: the copy's view can already have a removed leaf blank.
        val before = group.view()
        Inspection(before, seen.second, before.memberIdentityHex(seen.third), seen.third, copy)
    }.getOrNull()

    /**
     * Verifies that [framedCommitBytes] is a structurally valid TLS-encoded MLS Commit message
     * (`PublicMessage` or `PrivateMessage` with `ContentType.COMMIT`), is NEVER a contaminated
     * legacy `preCommitExporterSecret` blob (H5 conditional), and when [priorState] and
     * [pendingState] are supplied cryptographically proves RFC 9420 transcript-hash and
     * confirmation-tag binding for that exact `priorState -> pendingState` transition.
     */
    @OptIn(DelicateMlsApi::class)
    fun isValidFramedCommit(
        priorState: MlsGroupState?,
        framedCommitBytes: ByteArray,
        preCommitExporterSecret: ByteArray = ByteArray(0),
        pendingState: MlsGroupState? = null,
    ): Boolean {
        if (framedCommitBytes.isEmpty()) return false
        if (preCommitExporterSecret.isNotEmpty() && framedCommitBytes.contentEquals(preCommitExporterSecret)) {
            return false
        }
        return runCatching {
            val topReader = TlsReader(framedCommitBytes)
            val message = MlsMessage.decodeTls(topReader)
            if (topReader.hasRemaining) return@runCatching false
            val (framedContent, signature, confirmationTag) = when (message.wireFormat) {
                WireFormat.PUBLIC_MESSAGE -> {
                    val pubReader = TlsReader(message.payload)
                    val pub = PublicMessage.decodeTls(pubReader)
                    if (pubReader.hasRemaining || pub.contentType != ContentType.COMMIT) return@runCatching false
                    val commitReader = TlsReader(pub.content)
                    Commit.decodeTls(commitReader)
                    if (commitReader.hasRemaining) return@runCatching false
                    Triple(
                        FramedContent(
                            groupId = pub.groupId,
                            epoch = pub.epoch,
                            sender = pub.sender,
                            authenticatedData = pub.authenticatedData,
                            contentType = pub.contentType,
                            body = pub.content,
                        ),
                        pub.signature,
                        pub.confirmationTag,
                    )
                }
                WireFormat.PRIVATE_MESSAGE -> {
                    val privReader = TlsReader(message.payload)
                    val priv = PrivateMessage.decodeTls(privReader)
                    if (privReader.hasRemaining || priv.contentType != ContentType.COMMIT) return@runCatching false
                    if (priorState == null) return@runCatching true
                    val beforeGroup = MlsGroup.restore(priorState)
                    val senderData = PrivateMessageCodec.openSenderData(priv, priorState.epochSecrets.senderDataSecret, priorState.suite())
                    val secretTree = SecretTree(priorState.encryptionSecret, beforeGroup.view().leafCount, suite = priorState.suite())
                    val keyNonce = secretTree.handshakeKeyNonceForGeneration(senderData.leafIndex, senderData.generation)
                    val opened = PrivateMessageCodec.openContent(priv, senderData, keyNonce, priorState.suite())
                    opened.content.commit()
                    Triple(opened.content, opened.signature, opened.confirmationTag)
                }
                else -> return@runCatching false
            }
            if (priorState != null) {
                if (!framedContent.groupId.contentEquals(priorState.groupContext.groupId) ||
                    framedContent.epoch != priorState.groupContext.epoch
                ) {
                    return@runCatching false
                }
            }
            if (priorState != null && pendingState != null) {
                if (!pendingState.groupContext.groupId.contentEquals(priorState.groupContext.groupId) ||
                    pendingState.groupContext.epoch != priorState.groupContext.epoch + 1L
                ) {
                    return@runCatching false
                }
                val confirmedInput = Framing.confirmedTranscriptHashInput(
                    message.wireFormat,
                    framedContent,
                    signature,
                )
                val expectedConfirmedHash = priorState.suite().hash(
                    priorState.interimTranscriptHash + confirmedInput,
                )
                if (!expectedConfirmedHash.contentEquals(pendingState.groupContext.confirmedTranscriptHash)) {
                    return@runCatching false
                }
                val tag = confirmationTag ?: return@runCatching false
                val expectedTag = priorState.suite().hkdfExtract(
                    salt = pendingState.epochSecrets.confirmationKey,
                    ikm = pendingState.groupContext.confirmedTranscriptHash,
                )
                if (!tag.contentEquals(expectedTag)) {
                    return@runCatching false
                }
                val interimInput = TlsWriter().apply { putOpaqueVarInt(tag) }.toByteArray()
                val expectedInterimHash = priorState.suite().hash(
                    pendingState.groupContext.confirmedTranscriptHash + interimInput,
                )
                if (!expectedInterimHash.contentEquals(pendingState.interimTranscriptHash)) {
                    return@runCatching false
                }
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Decrypts and cryptographically authenticates [groupEvent] against [priorState] and
     * [preCommitExporterSecret], returning the TLS-encoded MLS Commit bytes whether [groupEvent]
     * is a bare commit (`ContentType.COMMIT`) or a governed envelope carrier
     * ([GovernanceCarrierEvent] / [OwnCommitEvent] carrying an inner signed `GroupEvent` commit).
     * Returns `null` if signatures, MIP-03 sender binding, room matching, or MLS opening fail.
     */
    fun extractAuthenticatedCommitBytes(
        priorState: MlsGroupState,
        groupEvent: GroupEvent,
        preCommitExporterSecret: ByteArray,
        chatRoomId: HexKey? = null,
    ): ByteArray? {
        if (preCommitExporterSecret.isEmpty() || !groupEvent.verify()) return null
        return runCatching {
            val mlsBytes = GroupEventEncryption.decrypt(groupEvent.encryptedContent(), preCommitExporterSecret)
            val topReader = TlsReader(mlsBytes)
            val message = MlsMessage.decodeTls(topReader)
            if (topReader.hasRemaining) return@runCatching null
            when (message.wireFormat) {
                WireFormat.PUBLIC_MESSAGE -> {
                    val pubReader = TlsReader(message.payload)
                    val pub = PublicMessage.decodeTls(pubReader)
                    if (pubReader.hasRemaining || pub.contentType != ContentType.COMMIT) null else mlsBytes
                }
                WireFormat.PRIVATE_MESSAGE -> {
                    val privReader = TlsReader(message.payload)
                    val priv = PrivateMessage.decodeTls(privReader)
                    if (privReader.hasRemaining) return@runCatching null
                    when (priv.contentType) {
                        ContentType.COMMIT -> mlsBytes
                        ContentType.APPLICATION -> {
                            val beforeGroup = MlsGroup.restore(priorState)
                            val senderData = PrivateMessageCodec.openSenderData(priv, priorState.epochSecrets.senderDataSecret, priorState.suite())
                            val secretTree = SecretTree(priorState.encryptionSecret, beforeGroup.view().leafCount, suite = priorState.suite())
                            val keyNonce = secretTree.applicationKeyNonceForGeneration(
                                senderData.leafIndex,
                                senderData.generation,
                            )
                            val opened = PrivateMessageCodec.openContent(priv, senderData, keyNonce, priorState.suite())
                            if (opened.content.contentType != ContentType.APPLICATION) return@runCatching null
                            if (!opened.content.groupId.contentEquals(priorState.groupContext.groupId) ||
                                opened.content.epoch != priorState.groupContext.epoch
                            ) {
                                return@runCatching null
                            }
                            val senderIdentity = beforeGroup.view().memberIdentityHex(senderData.leafIndex)
                                ?: return@runCatching null
                            val innerJson = opened.content.body.decodeToString()
                            val appEvent = MarmotAppEvent.decodeOrNull(innerJson)
                            val innerEvent = if (appEvent != null && appEvent.hasValidId()) {
                                Event(
                                    id = appEvent.id,
                                    pubKey = appEvent.pubKey,
                                    createdAt = appEvent.createdAt,
                                    kind = appEvent.kind,
                                    tags = appEvent.tags,
                                    content = appEvent.content,
                                    sig = "",
                                )
                            } else {
                                Event.fromJson(innerJson).takeIf { it.verify() } ?: return@runCatching null
                            }
                            if (!innerEvent.pubKey.equals(senderIdentity, ignoreCase = true)) {
                                return@runCatching null
                            }
                            val envelope = when (innerEvent.kind) {
                                GovernanceCarrierEvent.KIND ->
                                    GovernanceCarrierEvent.statementOf(innerEvent)?.takeIf { statement ->
                                        val targetRoom = chatRoomId ?: GovernanceEvents.roomOf(statement)
                                        targetRoom != null &&
                                            statement.verify() &&
                                            RoomSignatureCheck.isSignedByRoom(statement, targetRoom)
                                    }
                                OwnCommitEvent.KIND -> innerEvent
                                else -> null
                            } ?: return@runCatching null
                            if (chatRoomId != null &&
                                GovernanceEvents.roomOf(envelope)?.equals(chatRoomId, ignoreCase = true) != true
                            ) {
                                return@runCatching null
                            }
                            if (GovernanceEvents.epochOf(envelope) != priorState.groupContext.epoch) {
                                return@runCatching null
                            }
                            val innerCommit = GovernanceEvents.innerCommitOf(envelope) ?: return@runCatching null
                            GroupEventEncryption.decrypt(innerCommit.encryptedContent(), preCommitExporterSecret)
                        }
                        else -> null
                    }
                }
                else -> null
            }
        }.getOrNull()
    }

    /**
     * Decodes [framedCommitBytes] against [priorState] (supporting both remote inbound commits and
     * locally authored commits where `MlsGroup.processFramedCommit` refuses `ownLeafIndex`) and
     * returns the lowercase hex identities of every member touched by a [Proposal.Remove],
     * [Proposal.SelfRemove], or [Proposal.Add] proposal in that commit.
     *
     * Used to detect atomic same-commit remove+re-add even when the member is re-added at the same
     * leaf index with identical key/leaf bytes (M2).
     */
    fun commitMembershipDelta(priorState: MlsGroupState, framedCommitBytes: ByteArray): Set<HexKey> =
        commitMembershipDeltaOrNull(priorState, framedCommitBytes) ?: emptySet()

    /**
     * Fail-closed variant of [commitMembershipDelta] for security fences:
     * - Returns `emptySet()` ONLY when [framedCommitBytes] decodes cleanly as a non-commit message
     *   (or a commit whose proposals are all resolved and touch no member identities).
     * - Returns `null` when decoding/decryption fails, `wireFormat` is unrecognized, or any
     *   [ProposalOrRef.Reference] cannot be resolved from [priorState.pendingProposals].
     */
    fun commitMembershipDeltaOrNull(priorState: MlsGroupState, framedCommitBytes: ByteArray): Set<HexKey>? = runCatching {
        val beforeGroup = MlsGroup.restore(priorState)
        val beforeView = beforeGroup.view()
        val message = MlsMessage.decodeTls(TlsReader(framedCommitBytes))
        val (commit, senderLeafIndex) = when (message.wireFormat) {
            WireFormat.PUBLIC_MESSAGE -> {
                val pub = PublicMessage.decodeTls(TlsReader(message.payload))
                if (pub.contentType != ContentType.COMMIT) return@runCatching emptySet()
                val sender = pub.sender.leafIndex.takeIf { pub.sender.senderType == SenderType.MEMBER }
                Commit.decodeTls(TlsReader(pub.content)) to sender
            }
            WireFormat.PRIVATE_MESSAGE -> {
                val priv = PrivateMessage.decodeTls(TlsReader(message.payload))
                if (priv.contentType != ContentType.COMMIT) return@runCatching emptySet()
                val senderData = PrivateMessageCodec.openSenderData(priv, priorState.epochSecrets.senderDataSecret, priorState.suite())
                val secretTree = SecretTree(priorState.encryptionSecret, beforeView.leafCount, suite = priorState.suite())
                val keyNonce = secretTree.handshakeKeyNonceForGeneration(senderData.leafIndex, senderData.generation)
                val opened = PrivateMessageCodec.openContent(priv, senderData, keyNonce, priorState.suite())
                val sender = opened.content.sender.leafIndex.takeIf { opened.content.sender.senderType == SenderType.MEMBER }
                opened.content.commit() to sender
            }
            else -> return@runCatching null
        }

        val pendingByRef = priorState.pendingProposals.mapNotNull { pending ->
            pending.proposalRef(priorState.suite())?.toHexKey()?.let { it to pending }
        }.toMap()
        val affected = mutableSetOf<HexKey>()
        for (item in commit.proposals) {
            val (proposal, proposalSenderLeaf) = when (item) {
                is ProposalOrRef.Inline -> item.proposal to senderLeafIndex
                is ProposalOrRef.Reference -> pendingByRef[item.proposalRef.toHexKey()]
                    ?.let { it.proposal to it.senderLeafIndex }
                    ?: return@runCatching null
            }
            when (proposal) {
                is Proposal.Remove -> {
                    beforeView.memberIdentityHex(proposal.removedLeafIndex)?.let { affected += it.lowercase() }
                }
                is Proposal.SelfRemove -> {
                    proposalSenderLeaf?.let { beforeView.memberIdentityHex(it) }?.let { affected += it.lowercase() }
                }
                is Proposal.Add -> {
                    (proposal.keyPackage.leafNode.credential as? Credential.Basic)
                        ?.identity?.toHexKey()?.let { affected += it.lowercase() }
                }
                else -> Unit
            }
        }
        affected
    }.getOrNull()

    /**
     * Convenience overload decrypting [groupEvent] with any outer exporter key in [outerKeys]
     * before extracting [commitMembershipDelta].
     */
    fun commitMembershipDelta(
        priorState: MlsGroupState,
        groupEvent: GroupEvent,
        outerKeys: List<ByteArray>,
    ): Set<HexKey> = commitMembershipDeltaOrNull(priorState, groupEvent, outerKeys) ?: emptySet()

    /**
     * Fail-closed convenience overload decrypting [groupEvent] with any outer exporter key in
     * [outerKeys] before extracting [commitMembershipDeltaOrNull]. Returns `null` if outer
     * decryption fails or the inner commit cannot be fully inspected.
     */
    fun commitMembershipDeltaOrNull(
        priorState: MlsGroupState,
        groupEvent: GroupEvent,
        outerKeys: List<ByteArray>,
    ): Set<HexKey>? {
        val mlsBytes = outerKeys.firstNotNullOfOrNull { key ->
            runCatching { GroupEventEncryption.decrypt(groupEvent.encryptedContent(), key) }.getOrNull()
        } ?: return null
        return commitMembershipDeltaOrNull(priorState, mlsBytes)
    }

    /** Why an envelope was refused, in words for the room. */
    class Refused(val reason: String)

    /**
     * A narrow governed-room exception for Marmot-validated account-internal device changes.
     * Only same-account Adds/Removes are allowed, and only while the account-level
     * member/admin sets and every GroupContext extension remain exactly unchanged. In particular,
     * a last-leaf removal, a whole-account change, another account's proposal, or a marker/admin
     * edit is not a device operation and still requires the room's governance envelope.
     */
    fun isAccountInternalDeviceChange(inspection: Inspection): Boolean =
        isAccountInternalDeviceChange(
            before = inspection.before,
            committerLeafIndex = inspection.committerLeafIndex,
            proposals = inspection.proposals,
            after = inspection.after,
        )

    private fun isAccountInternalDeviceChange(
        before: GroupView,
        committerLeafIndex: Int,
        proposals: List<PendingProposal>,
        after: MlsGroup,
    ): Boolean {
        if (proposals.isEmpty() || !AccountDevicesV1.isRequired(before.extensions)) return false
        if (proposals.any { !AccountDevicesV1.isSameAccountOperation(before, committerLeafIndex, it) }) {
            return false
        }
        val beforeMembers = (0 until before.leafCount)
            .mapNotNull(before::memberIdentityHex)
            .map { it.lowercase() }
            .toSet()
        val afterMembers = after.currentMemberIdentities().map { it.lowercase() }.toSet()
        if (beforeMembers != afterMembers) return false
        val beforeAdmins = MarmotGroupPolicy.adminIdentitiesIn(before.extensions).map { it.lowercase() }.toSet()
        val afterAdmins = MarmotGroupPolicy.adminIdentitiesIn(after.view().extensions).map { it.lowercase() }.toSet()
        if (beforeAdmins != afterAdmins) return false
        return before.extensions == after.view().extensions
    }

    /**
     * Evaluates whether a locally authored or confirmed [framedCommitBytes] transitioning
     * [priorState] -> [pendingState] is an account-internal device change, without invoking
     * `MlsGroup.processFramedCommit` (which refuses commits authored by `ownLeafIndex`).
     */
    fun isAccountInternalDeviceCommit(
        priorState: MlsGroupState,
        framedCommitBytes: ByteArray,
        pendingState: MlsGroupState,
    ): Boolean {
        if (!isValidFramedCommit(priorState = priorState, framedCommitBytes = framedCommitBytes, pendingState = pendingState)) {
            return false
        }
        return runCatching {
            val beforeGroup = MlsGroup.restore(priorState, MarmotGroupPolicy)
            val beforeView = beforeGroup.view()
            if (!AccountDevicesV1.isRequired(beforeView.extensions)) return@runCatching false
            val afterGroup = MlsGroup.restore(pendingState, MarmotGroupPolicy)

            val topReader = TlsReader(framedCommitBytes)
            val message = MlsMessage.decodeTls(topReader)
            if (topReader.hasRemaining) return@runCatching false
            val (commit, senderLeafIndex) = when (message.wireFormat) {
                WireFormat.PUBLIC_MESSAGE -> {
                    val pubReader = TlsReader(message.payload)
                    val pub = PublicMessage.decodeTls(pubReader)
                    if (pubReader.hasRemaining || pub.contentType != ContentType.COMMIT) return@runCatching false
                    if (pub.sender.senderType != SenderType.MEMBER) return@runCatching false
                    Commit.decodeTls(TlsReader(pub.content)) to pub.sender.leafIndex
                }
                WireFormat.PRIVATE_MESSAGE -> {
                    val privReader = TlsReader(message.payload)
                    val priv = PrivateMessage.decodeTls(privReader)
                    if (privReader.hasRemaining || priv.contentType != ContentType.COMMIT) return@runCatching false
                    val senderData = PrivateMessageCodec.openSenderData(priv, priorState.epochSecrets.senderDataSecret, priorState.suite())
                    val secretTree = SecretTree(priorState.encryptionSecret, beforeView.leafCount, suite = priorState.suite())
                    val keyNonce = secretTree.handshakeKeyNonceForGeneration(senderData.leafIndex, senderData.generation)
                    val opened = PrivateMessageCodec.openContent(priv, senderData, keyNonce, priorState.suite())
                    if (opened.content.contentType != ContentType.COMMIT) return@runCatching false
                    if (opened.content.sender.senderType != SenderType.MEMBER) return@runCatching false
                    opened.content.commit() to opened.content.sender.leafIndex
                }
                else -> return@runCatching false
            }

            val pendingByRef = priorState.pendingProposals.mapNotNull { pending ->
                pending.proposalRef(priorState.suite())?.toHexKey()?.let { it to pending }
            }.toMap()
            val proposals = commit.proposals.map { item ->
                when (item) {
                    is ProposalOrRef.Inline -> PendingProposal(item.proposal, senderLeafIndex = senderLeafIndex)
                    is ProposalOrRef.Reference -> pendingByRef[item.proposalRef.toHexKey()]
                        ?: return@runCatching false
                }
            }
            isAccountInternalDeviceChange(
                before = beforeView,
                committerLeafIndex = senderLeafIndex,
                proposals = proposals,
                after = afterGroup,
            )
        }.getOrDefault(false)
    }

    /**
     * Returns true when a non-disbanding commit removes a leaf of an account without removing
     * every pre-commit leaf that account held in [before]. Same-account device rotation
     * (`Remove` of all pre-commit leaves + `Add`) is allowed; partial `Remove(A1)` or
     * `Remove(A1) + Add(A3)` leaving `A2` active is rejected. Disband removes all non-committer
     * leaves by design and is exempt.
     */
    fun hasPartialAccountRemoval(
        before: GroupView,
        proposals: List<PendingProposal>,
        change: GovernanceChange,
        postDisbanded: Boolean,
    ): Boolean {
        if (postDisbanded || change.removes.isEmpty()) return false
        val preLeavesByAccount = mutableMapOf<HexKey, MutableSet<Int>>()
        for (leafIndex in 0 until before.leafCount) {
            val account = before.memberIdentityHex(leafIndex)?.lowercase() ?: continue
            preLeavesByAccount.getOrPut(account) { mutableSetOf() }.add(leafIndex)
        }
        val removedLeaves = buildSet {
            for (pending in proposals) {
                when (val proposal = pending.proposal) {
                    is Proposal.Remove -> add(proposal.removedLeafIndex)
                    is Proposal.SelfRemove -> add(pending.senderLeafIndex)
                    else -> Unit
                }
            }
        }
        return change.removes.any { removedAccount ->
            val leaves = preLeavesByAccount[removedAccount.lowercase()] ?: emptySet()
            !removedLeaves.containsAll(leaves)
        }
    }

    /**
     * The kind:445 [envelope] carries, when [group] -- the room [chatRoomId] -- may
     * apply it; otherwise why not.
     *
     * A statement (30370) has to be the room's own signature, at the group's
     * current epoch, on exactly what the commit does, and the commit has to leave at
     * least the room's floor of admins (R3). An own commit (30371) has to be one of
     * D6's two kinds, sent by the account whose leaf committed it.
     */
    fun admit(group: MlsGroup, chatRoomId: HexKey, envelope: Event): Result<GroupEvent> =
        check(group, chatRoomId, envelope, requireSignature = true)

    /**
     * [admit]'s checks, with the room's signature on a statement optional: a member's
     * device runs them on a statement still being asked for, before it signs
     * (`GovernanceManager.refusalOf`). Everything else is the same, so nobody signs
     * what the door would then refuse.
     */
    fun check(group: MlsGroup, chatRoomId: HexKey, envelope: Event, requireSignature: Boolean): Result<GroupEvent> {
        fun refuse(reason: String) = Result.failure<GroupEvent>(IllegalStateException(reason))

        val inner = GovernanceEvents.innerCommitOf(envelope) ?: return refuse("it carries no commit")
        if (GovernanceEvents.roomOf(envelope)?.equals(chatRoomId, ignoreCase = true) != true) return refuse("it is for another group")
        if (GovernanceEvents.epochOf(envelope) != group.epoch) return refuse("it was signed for another moment in the group's history")
        val inspection = inspect(group, inner) ?: return refuse("its change is not one this group can make")

        when (envelope.kind) {
            GovernanceStatementEvent.KIND -> {
                val change = GovernanceChange.of(inspection.before, inspection.proposals)
                    ?: return refuse("its change cannot be described, so nobody could have approved it")
                val statement = GovernanceStatementEvent.parse(envelope) ?: return refuse("its statement cannot be read")
                if (statement.change != change) return refuse("it does not say what its commit does")
                if (requireSignature && !GovernanceStatementEvent.authorises(envelope, chatRoomId, group.epoch, change)) {
                    return refuse("the group's signature is not on this change")
                }
                if (hasPartialAccountRemoval(inspection.before, inspection.proposals, change, inspection.after.currentGroupState().isDisbanded)) {
                    return refuse("a whole-account removal cannot leave a device behind")
                }
            }
            OwnCommitEvent.KIND -> {
                if (!GovernanceChange.isExempt(inspection.before, inspection.proposals) &&
                    !isAccountInternalDeviceChange(inspection)
                ) {
                    return refuse("only the group can sign a change like this one")
                }
                // Its author is its sender, which MLS has already authenticated: the
                // inbound path holds every application message to its sender's leaf
                // (MIP-03). So the one thing left to ask is that the sender made it.
                if (!envelope.pubKey.equals(inspection.committer, ignoreCase = true)) {
                    return refuse("it was not sent by the member who made it")
                }
            }
            else -> return refuse("it is not a commit envelope")
        }

        // Apply post-commit admin membership and floor invariants to both envelope types.
        // A disband ends the group, so no admin invariants apply to what it leaves.
        if (!inspection.after.currentGroupState().isDisbanded) {
            val postAdmins = inspection.after.currentAdminIdentities().map { it.lowercase() }.toSet()
            val postMembers = inspection.after.currentMemberIdentities().map { it.lowercase() }.toSet()
            if (!postMembers.containsAll(postAdmins)) {
                return refuse("it leaves an admin who is not a member of the group")
            }
            val floor = minimumAdmins(group) ?: 1
            if (postAdmins.size < floor) return refuse("it would leave fewer than $floor admins")
        }
        return Result.success(inner)
    }

    /**
     * Marmot's policy, recording the first commit it is asked about. The copy is
     * thrown away; this is how the app is told what a commit does without the
     * library being changed to say.
     */
    class RecordingPolicy : MlsGroupPolicy by MarmotGroupPolicy {
        var seen: Triple<GroupView, List<PendingProposal>, Int>? = null

        override fun authorizeCommit(group: GroupView, proposals: List<PendingProposal>, committerLeafIndex: Int) {
            MarmotGroupPolicy.authorizeCommit(group, proposals, committerLeafIndex)
            if (seen == null) seen = Triple(group, proposals, committerLeafIndex)
        }
    }
}

/**
 * The group's suite, whose KDF, hash and AEAD every check above has to run: a `0x0020` group's
 * transcript hash is SHA-384 and its messages ChaCha20-Poly1305, and mls-kmp's suite-less
 * overloads are `0x0001`'s whatever the group (docs/post-quantum-ciphersuites.md, Phase 4).
 */
private fun MlsGroupState.suite(): MlsCipherSuite = MlsCipherSuite.forId(groupContext.cipherSuite)

