package mobi.giza.compose.database.crypto

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.dao.ChatRoomDao
import mobi.giza.compose.database.dao.ConfederationCeremonyDao
import mobi.giza.compose.database.dao.DkgSessionDao
import mobi.giza.compose.database.dao.FrostSigningSessionDao
import mobi.giza.compose.database.dao.GovernanceProposalDao
import mobi.giza.compose.database.dao.GroupDmDao
import mobi.giza.compose.database.dao.InboxKeyDao
import mobi.giza.compose.database.dao.KeyShareDao
import mobi.giza.compose.database.dao.MarmotCommitResultDao
import mobi.giza.compose.database.dao.MarmotKeyPackageBundleDao
import mobi.giza.compose.database.dao.MarmotConvergenceWindowDao
import mobi.giza.compose.database.dao.MarmotPublishObligationDao
import mobi.giza.compose.database.dao.MarmotRetainedEpochSecretDao
import mobi.giza.compose.database.dao.MarmotSenderRatchetDao
import mobi.giza.compose.database.dao.ShareRefreshDao
import mobi.giza.compose.database.dao.ShareRepairDao
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.FrostSigningItem
import mobi.giza.compose.database.model.FrostSigningSessionLedger
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GroupConversationKey
import mobi.giza.compose.database.model.GroupDmMessage
import mobi.giza.compose.database.model.GroupDmOutbound
import mobi.giza.compose.database.model.GroupDmWrap
import mobi.giza.compose.database.model.GroupEcdhPartial
import mobi.giza.compose.database.model.GroupEcdhRound
import mobi.giza.compose.database.model.InboxKey
import mobi.giza.compose.database.model.InboxKeyCeremony
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.KeyShareMember
import mobi.giza.compose.database.model.MarmotCommitResult
import mobi.giza.compose.database.model.MarmotConvergenceWindow
import mobi.giza.compose.database.model.MarmotKeyPackageBundle
import mobi.giza.compose.database.model.MarmotPublishObligation
import mobi.giza.compose.database.model.MarmotRetainedEpochSecret
import mobi.giza.compose.database.model.MarmotSenderRatchet
import mobi.giza.compose.database.model.ShareRefreshConfirmation
import mobi.giza.compose.database.model.ShareRefreshMessage
import mobi.giza.compose.database.model.ShareRefreshSession
import mobi.giza.compose.database.model.ShareRepairSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalFrostSigningSession
import mobi.giza.compose.security.DatabaseSecretCipher
import mobi.giza.compose.security.DatabaseStateRollbackException

internal object RowSecretCodec {
    fun encryptChatRoom(cipher: DatabaseSecretCipher, room: ChatRoom): ChatRoom {
        val state = room.mlsGroupState ?: return room
        return room.copy(
            mlsGroupState = cipher.encryptText(state, "ChatRoom", "mlsGroupState", room.id),
        )
    }

    fun decryptChatRoom(cipher: DatabaseSecretCipher, room: ChatRoom): ChatRoom {
        val state = room.mlsGroupState ?: return room
        return room.copy(
            mlsGroupState = cipher.decryptText(state, "ChatRoom", "mlsGroupState", room.id),
        )
    }

    fun decryptLocalChatRoom(cipher: DatabaseSecretCipher, local: LocalChatRoom): LocalChatRoom =
        local.copy(chatRoom = decryptChatRoom(cipher, local.chatRoom))

    fun encryptKeyPackageBundle(cipher: DatabaseSecretCipher, bundle: MarmotKeyPackageBundle): MarmotKeyPackageBundle =
        bundle.copy(
            ncryptsecInitPrivateKey = cipher.encryptText(
                bundle.ncryptsecInitPrivateKey,
                "MarmotKeyPackageBundle",
                "ncryptsecInitPrivateKey",
                bundle.id,
            ),
            ncryptsecEncryptionPrivateKey = cipher.encryptText(
                bundle.ncryptsecEncryptionPrivateKey,
                "MarmotKeyPackageBundle",
                "ncryptsecEncryptionPrivateKey",
                bundle.id,
            ),
            ncryptsecSignaturePrivateKey = cipher.encryptText(
                bundle.ncryptsecSignaturePrivateKey,
                "MarmotKeyPackageBundle",
                "ncryptsecSignaturePrivateKey",
                bundle.id,
            ),
        )

    fun decryptKeyPackageBundle(cipher: DatabaseSecretCipher, bundle: MarmotKeyPackageBundle): MarmotKeyPackageBundle =
        bundle.copy(
            ncryptsecInitPrivateKey = cipher.decryptText(
                bundle.ncryptsecInitPrivateKey,
                "MarmotKeyPackageBundle",
                "ncryptsecInitPrivateKey",
                bundle.id,
            ),
            ncryptsecEncryptionPrivateKey = cipher.decryptText(
                bundle.ncryptsecEncryptionPrivateKey,
                "MarmotKeyPackageBundle",
                "ncryptsecEncryptionPrivateKey",
                bundle.id,
            ),
            ncryptsecSignaturePrivateKey = cipher.decryptText(
                bundle.ncryptsecSignaturePrivateKey,
                "MarmotKeyPackageBundle",
                "ncryptsecSignaturePrivateKey",
                bundle.id,
            ),
        )

    fun encryptRetainedEpochSecret(
        cipher: DatabaseSecretCipher,
        row: MarmotRetainedEpochSecret,
    ): MarmotRetainedEpochSecret {
        val rowKey = "${row.chatRoomId}:${row.epoch}"
        return row.copy(
            senderDataSecret = cipher.encryptBytes(row.senderDataSecret, "MarmotRetainedEpochSecret", "senderDataSecret", rowKey),
            encryptionSecret = cipher.encryptBytes(row.encryptionSecret, "MarmotRetainedEpochSecret", "encryptionSecret", rowKey),
            exporterSecret = cipher.encryptBytes(row.exporterSecret, "MarmotRetainedEpochSecret", "exporterSecret", rowKey),
        )
    }

    fun decryptRetainedEpochSecret(
        cipher: DatabaseSecretCipher,
        row: MarmotRetainedEpochSecret,
    ): MarmotRetainedEpochSecret {
        val rowKey = "${row.chatRoomId}:${row.epoch}"
        return row.copy(
            senderDataSecret = cipher.decryptBytes(row.senderDataSecret, "MarmotRetainedEpochSecret", "senderDataSecret", rowKey),
            encryptionSecret = cipher.decryptBytes(row.encryptionSecret, "MarmotRetainedEpochSecret", "encryptionSecret", rowKey),
            exporterSecret = cipher.decryptBytes(row.exporterSecret, "MarmotRetainedEpochSecret", "exporterSecret", rowKey),
        )
    }

    fun encryptSenderRatchet(cipher: DatabaseSecretCipher, row: MarmotSenderRatchet): MarmotSenderRatchet =
        row.copy(
            record = cipher.encryptBytes(row.record, "MarmotSenderRatchet", "record", row.chatRoomId),
        )

    fun decryptSenderRatchet(cipher: DatabaseSecretCipher, row: MarmotSenderRatchet): MarmotSenderRatchet =
        row.copy(
            record = cipher.decryptBytes(row.record, "MarmotSenderRatchet", "record", row.chatRoomId),
        )

    fun encryptConvergenceWindow(cipher: DatabaseSecretCipher, row: MarmotConvergenceWindow): MarmotConvergenceWindow =
        row.copy(
            record = cipher.encryptBytes(row.record, "MarmotConvergenceWindow", "record", row.chatRoomId),
        )

    fun decryptConvergenceWindow(cipher: DatabaseSecretCipher, row: MarmotConvergenceWindow): MarmotConvergenceWindow =
        row.copy(
            record = cipher.decryptBytes(row.record, "MarmotConvergenceWindow", "record", row.chatRoomId),
        )

    fun encryptDkgSession(cipher: DatabaseSecretCipher, session: DkgSession): DkgSession =
        session.copy(
            round1Random = cipher.encryptText(session.round1Random, "DkgSession", "round1Random", session.id),
            round2AuxRandom = cipher.encryptText(session.round2AuxRandom, "DkgSession", "round2AuxRandom", session.id),
            secretShare = session.secretShare?.let { cipher.encryptText(it, "DkgSession", "secretShare", session.id) },
        )

    fun decryptDkgSession(cipher: DatabaseSecretCipher, session: DkgSession): DkgSession =
        session.copy(
            round1Random = cipher.decryptText(session.round1Random, "DkgSession", "round1Random", session.id),
            round2AuxRandom = cipher.decryptText(session.round2AuxRandom, "DkgSession", "round2AuxRandom", session.id),
            secretShare = session.secretShare?.let { cipher.decryptText(it, "DkgSession", "secretShare", session.id) },
        )

    fun encryptKeyShareGeneration(cipher: DatabaseSecretCipher, row: KeyShareGeneration): KeyShareGeneration {
        val share = row.secretShare ?: return row
        val rowKey = "${row.dkgSessionId}:${row.generation}"
        return row.copy(
            secretShare = cipher.encryptText(share, "KeyShareGeneration", "secretShare", rowKey),
        )
    }

    fun decryptKeyShareGeneration(cipher: DatabaseSecretCipher, row: KeyShareGeneration): KeyShareGeneration {
        val share = row.secretShare ?: return row
        val rowKey = "${row.dkgSessionId}:${row.generation}"
        return row.copy(
            secretShare = cipher.decryptText(share, "KeyShareGeneration", "secretShare", rowKey),
        )
    }

    fun encryptShareRefreshSession(cipher: DatabaseSecretCipher, session: ShareRefreshSession): ShareRefreshSession =
        session.copy(
            round1Random = cipher.encryptText(session.round1Random, "ShareRefreshSession", "round1Random", session.id),
            auxRandom = cipher.encryptText(session.auxRandom, "ShareRefreshSession", "auxRandom", session.id),
        )

    fun decryptShareRefreshSession(cipher: DatabaseSecretCipher, session: ShareRefreshSession): ShareRefreshSession =
        session.copy(
            round1Random = cipher.decryptText(session.round1Random, "ShareRefreshSession", "round1Random", session.id),
            auxRandom = cipher.decryptText(session.auxRandom, "ShareRefreshSession", "auxRandom", session.id),
        )

    fun encryptShareRepairSession(cipher: DatabaseSecretCipher, session: ShareRepairSession): ShareRepairSession =
        session.copy(
            sessionRandom = cipher.encryptText(session.sessionRandom, "ShareRepairSession", "sessionRandom", session.id),
        )

    fun decryptShareRepairSession(cipher: DatabaseSecretCipher, session: ShareRepairSession): ShareRepairSession =
        session.copy(
            sessionRandom = cipher.decryptText(session.sessionRandom, "ShareRepairSession", "sessionRandom", session.id),
        )

    fun encryptInboxKeyCeremony(cipher: DatabaseSecretCipher, ceremony: InboxKeyCeremony): InboxKeyCeremony =
        ceremony.copy(
            round1Random = ceremony.round1Random?.let { cipher.encryptText(it, "InboxKeyCeremony", "round1Random", ceremony.id) },
            round2AuxRandom = ceremony.round2AuxRandom?.let { cipher.encryptText(it, "InboxKeyCeremony", "round2AuxRandom", ceremony.id) },
        )

    fun decryptInboxKeyCeremony(cipher: DatabaseSecretCipher, ceremony: InboxKeyCeremony): InboxKeyCeremony =
        ceremony.copy(
            round1Random = ceremony.round1Random?.let { cipher.decryptText(it, "InboxKeyCeremony", "round1Random", ceremony.id) },
            round2AuxRandom = ceremony.round2AuxRandom?.let { cipher.decryptText(it, "InboxKeyCeremony", "round2AuxRandom", ceremony.id) },
        )

    fun encryptInboxKey(cipher: DatabaseSecretCipher, key: InboxKey): InboxKey {
        val secret = key.secretKey ?: return key
        val rowKey = "${key.chatRoomId}:${key.userPublicKey}:${key.generation}"
        return key.copy(
            secretKey = cipher.encryptText(secret, "InboxKey", "secretKey", rowKey),
        )
    }

    fun decryptInboxKey(cipher: DatabaseSecretCipher, key: InboxKey): InboxKey {
        val secret = key.secretKey ?: return key
        val rowKey = "${key.chatRoomId}:${key.userPublicKey}:${key.generation}"
        return key.copy(
            secretKey = cipher.decryptText(secret, "InboxKey", "secretKey", rowKey),
        )
    }

    fun encryptFrostSigningItem(cipher: DatabaseSecretCipher, item: FrostSigningItem): FrostSigningItem {
        val rowKey = "${item.sessionId}:${item.itemIndex}"
        return item.copy(
            nonceRandom = cipher.encryptText(item.nonceRandom, "FrostSigningItem", "nonceRandom", rowKey),
        )
    }

    fun decryptFrostSigningItem(cipher: DatabaseSecretCipher, item: FrostSigningItem): FrostSigningItem {
        val rowKey = "${item.sessionId}:${item.itemIndex}"
        return item.copy(
            nonceRandom = cipher.decryptText(item.nonceRandom, "FrostSigningItem", "nonceRandom", rowKey),
        )
    }

    fun decryptLocalFrostSigningSession(
        cipher: DatabaseSecretCipher,
        local: LocalFrostSigningSession,
    ): LocalFrostSigningSession =
        local.copy(
            unorderedItems = local.unorderedItems.map { decryptFrostSigningItem(cipher, it) },
        )

    fun encryptGroupDmMessage(cipher: DatabaseSecretCipher, row: GroupDmMessage): GroupDmMessage {
        val rowKey = "${row.chatRoomId}:${row.rumorId}"
        return row.copy(
            rumorJson = cipher.encryptText(row.rumorJson, "GroupDmMessage", "rumorJson", rowKey),
        )
    }

    fun decryptGroupDmMessage(cipher: DatabaseSecretCipher, row: GroupDmMessage): GroupDmMessage {
        val rowKey = "${row.chatRoomId}:${row.rumorId}"
        return row.copy(
            rumorJson = cipher.decryptText(row.rumorJson, "GroupDmMessage", "rumorJson", rowKey),
        )
    }

    fun encryptGroupEcdhPartial(cipher: DatabaseSecretCipher, row: GroupEcdhPartial): GroupEcdhPartial {
        val rowKey = "${row.roundId}:${row.participantId}"
        return row.copy(
            partial = cipher.encryptText(row.partial, "GroupEcdhPartial", "partial", rowKey),
        )
    }

    fun decryptGroupEcdhPartial(cipher: DatabaseSecretCipher, row: GroupEcdhPartial): GroupEcdhPartial {
        val rowKey = "${row.roundId}:${row.participantId}"
        return row.copy(
            partial = cipher.decryptText(row.partial, "GroupEcdhPartial", "partial", rowKey),
        )
    }

    fun encryptGroupConversationKey(cipher: DatabaseSecretCipher, key: GroupConversationKey): GroupConversationKey {
        val rowKey = "${key.chatRoomId}:${key.peer}"
        return key.copy(
            conversationKey = cipher.encryptText(key.conversationKey, "GroupConversationKey", "conversationKey", rowKey),
        )
    }

    fun decryptGroupConversationKey(cipher: DatabaseSecretCipher, key: GroupConversationKey): GroupConversationKey {
        val rowKey = "${key.chatRoomId}:${key.peer}"
        return key.copy(
            conversationKey = cipher.decryptText(key.conversationKey, "GroupConversationKey", "conversationKey", rowKey),
        )
    }

    fun encryptConfederationCeremony(
        cipher: DatabaseSecretCipher,
        ceremony: ConfederationCeremony,
    ): ConfederationCeremony =
        ceremony.copy(
            dealerSeeds = ceremony.dealerSeeds?.let { cipher.encryptText(it, "ConfederationCeremony", "dealerSeeds", ceremony.id) },
            recoveryNonces = ceremony.recoveryNonces?.let { cipher.encryptText(it, "ConfederationCeremony", "recoveryNonces", ceremony.id) },
        )

    fun decryptConfederationCeremony(
        cipher: DatabaseSecretCipher,
        ceremony: ConfederationCeremony,
    ): ConfederationCeremony =
        ceremony.copy(
            dealerSeeds = ceremony.dealerSeeds?.let { cipher.decryptText(it, "ConfederationCeremony", "dealerSeeds", ceremony.id) },
            recoveryNonces = ceremony.recoveryNonces?.let { cipher.decryptText(it, "ConfederationCeremony", "recoveryNonces", ceremony.id) },
        )

    fun encryptGovernanceProposal(
        cipher: DatabaseSecretCipher,
        proposal: GovernanceProposal,
    ): GovernanceProposal =
        proposal.copy(
            priorStateHex = cipher.encryptText(proposal.priorStateHex, "GovernanceProposal", "priorStateHex", proposal.id),
            pendingStateHex = cipher.encryptText(proposal.pendingStateHex, "GovernanceProposal", "pendingStateHex", proposal.id),
        )

    fun decryptGovernanceProposal(
        cipher: DatabaseSecretCipher,
        proposal: GovernanceProposal,
    ): GovernanceProposal =
        proposal.copy(
            priorStateHex = cipher.decryptText(proposal.priorStateHex, "GovernanceProposal", "priorStateHex", proposal.id),
            pendingStateHex = cipher.decryptText(proposal.pendingStateHex, "GovernanceProposal", "pendingStateHex", proposal.id),
        )

    fun encryptPublishObligation(
        cipher: DatabaseSecretCipher,
        obligation: MarmotPublishObligation,
    ): MarmotPublishObligation =
        obligation.copy(
            bytes = cipher.encryptBytes(obligation.bytes, "MarmotPublishObligation", "bytes", obligation.obligationId),
        )

    fun decryptPublishObligation(
        cipher: DatabaseSecretCipher,
        obligation: MarmotPublishObligation,
    ): MarmotPublishObligation =
        obligation.copy(
            bytes = cipher.decryptBytes(obligation.bytes, "MarmotPublishObligation", "bytes", obligation.obligationId),
        )

    fun encryptCommitResult(
        cipher: DatabaseSecretCipher,
        result: MarmotCommitResult,
    ): MarmotCommitResult =
        result.copy(
            framedCommitBytes = cipher.encryptBytes(
                result.framedCommitBytes,
                "MarmotCommitResult",
                "framedCommitBytes",
                result.id,
            ),
            preCommitExporterSecret = cipher.encryptBytes(
                result.preCommitExporterSecret,
                "MarmotCommitResult",
                "preCommitExporterSecret",
                result.id,
            ),
            rejectedObligationBytes = result.rejectedObligationBytes?.let { bytes ->
                cipher.encryptBytes(
                    bytes,
                    "MarmotCommitResult",
                    "rejectedObligationBytes",
                    result.id,
                )
            },
        )

    fun decryptCommitResult(
        cipher: DatabaseSecretCipher,
        result: MarmotCommitResult,
    ): MarmotCommitResult =
        result.copy(
            framedCommitBytes = cipher.decryptBytes(
                result.framedCommitBytes,
                "MarmotCommitResult",
                "framedCommitBytes",
                result.id,
            ),
            preCommitExporterSecret = cipher.decryptBytes(
                result.preCommitExporterSecret,
                "MarmotCommitResult",
                "preCommitExporterSecret",
                result.id,
            ),
            rejectedObligationBytes = result.rejectedObligationBytes?.let { bytes ->
                cipher.decryptBytes(
                    bytes,
                    "MarmotCommitResult",
                    "rejectedObligationBytes",
                    result.id,
                )
            },
        )
}

internal class EncryptedChatRoomDao(
    private val database: GizaDatabase,
    private val delegate: ChatRoomDao,
    private val holder: DatabaseSecretCipherHolder,
) : ChatRoomDao by delegate {
    override suspend fun findChatRoomById(id: String): LocalChatRoom? =
        delegate.findChatRoomById(id)?.let { RowSecretCodec.decryptLocalChatRoom(holder.requireCipher(), it) }

    override suspend fun getChatRoomByIdIncludingDeleted(id: String): ChatRoom? =
        delegate.getChatRoomByIdIncludingDeleted(id)?.let {
            if (it.mlsGroupState != null) RowSecretCodec.decryptChatRoom(holder.requireCipher(), it) else it
        }

    override suspend fun getChatRoomListByUserPublicKey(userPublicKey: String): List<LocalChatRoom> =
        delegate.getChatRoomListByUserPublicKey(userPublicKey).map {
            RowSecretCodec.decryptLocalChatRoom(holder.requireCipher(), it)
        }

    override fun observeChatRoomListByUserPublicKey(userPublicKey: String): Flow<List<LocalChatRoom>> =
        delegate.observeChatRoomListByUserPublicKey(userPublicKey).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptLocalChatRoom(cipher, it) }
        }

    override fun observeByParentChatRoomId(parentChatRoomId: String): Flow<List<LocalChatRoom>> =
        delegate.observeByParentChatRoomId(parentChatRoomId).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptLocalChatRoom(cipher, it) }
        }

    override suspend fun getMlsGroupState(id: String): String? =
        delegate.getMlsGroupState(id)?.let {
            holder.requireCipher().decryptText(it, "ChatRoom", "mlsGroupState", id)
        }

    override suspend fun updateMlsGroupState(id: String, mlsGroupState: String?) {
        val encrypted = mlsGroupState?.let {
            holder.ensureReady(database).encryptText(it, "ChatRoom", "mlsGroupState", id)
        }
        delegate.updateMlsGroupState(id, encrypted)
        if (mlsGroupState == null) {
            database.scrubFreedPages()
        }
    }

    override suspend fun upsert(chatRoom: ChatRoom) {
        // A chat-list summary row written back would replace the room's MLS state with nothing.
        require(chatRoom.mlsGroupState != ChatRoom.MLS_STATE_ELIDED) {
            "A chat-list summary row cannot be saved; read the room by its id and save that"
        }
        val encoded = if (chatRoom.mlsGroupState != null) {
            RowSecretCodec.encryptChatRoom(holder.ensureReady(database), chatRoom)
        } else {
            chatRoom
        }
        delegate.upsert(encoded)
    }

    override suspend fun delete(chatRoom: ChatRoom) {
        holder.ensureReady(database)
        var shouldAdvanceAndScrub = false
        holder.withMonotonicStateAdvance(
            database = database,
            shouldAdvance = { shouldAdvanceAndScrub },
        ) {
            val roomExisted = delegate.exists(chatRoom.id)
            val deletedLedgerRows = database.frostSigningSessionLedgerDao().deleteForChatRoomId(chatRoom.id)
            delegate.delete(chatRoom)
            shouldAdvanceAndScrub = roomExisted || deletedLedgerRows > 0 || chatRoom.mlsGroupState != null
        }
        if (shouldAdvanceAndScrub) {
            database.scrubFreedPages()
        }
    }
}

internal class EncryptedMarmotKeyPackageBundleDao(
    private val database: GizaDatabase,
    private val delegate: MarmotKeyPackageBundleDao,
    private val holder: DatabaseSecretCipherHolder,
) : MarmotKeyPackageBundleDao by delegate {
    override fun observeActiveMarmotKeyPackageBundles(publicKey: String): Flow<List<MarmotKeyPackageBundle>> =
        delegate.observeActiveMarmotKeyPackageBundles(publicKey).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptKeyPackageBundle(cipher, it) }
        }

    override fun observeAllMarmotKeyPackageBundles(publicKey: HexKey): Flow<List<MarmotKeyPackageBundle>> =
        delegate.observeAllMarmotKeyPackageBundles(publicKey).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptKeyPackageBundle(cipher, it) }
        }

    override suspend fun getAllMarmotKeyPackageBundles(publicKey: HexKey): List<MarmotKeyPackageBundle> =
        delegate.getAllMarmotKeyPackageBundles(publicKey).map {
            RowSecretCodec.decryptKeyPackageBundle(holder.requireCipher(), it)
        }

    override suspend fun getMarmotKeyPackageBundleById(id: String): MarmotKeyPackageBundle? =
        delegate.getMarmotKeyPackageBundleById(id)?.let {
            RowSecretCodec.decryptKeyPackageBundle(holder.requireCipher(), it)
        }

    override suspend fun upsert(marmotKeyPackageBundle: MarmotKeyPackageBundle) {
        val cipher = holder.ensureReady(database)
        delegate.upsert(RowSecretCodec.encryptKeyPackageBundle(cipher, marmotKeyPackageBundle))
    }
}

internal class EncryptedMarmotRetainedEpochSecretDao(
    private val database: GizaDatabase,
    private val delegate: MarmotRetainedEpochSecretDao,
    private val holder: DatabaseSecretCipherHolder,
) : MarmotRetainedEpochSecretDao by delegate {
    override suspend fun getMarmotRetainedEpochSecretForChatRoomId(chatRoomId: HexKey): List<MarmotRetainedEpochSecret> =
        delegate.getMarmotRetainedEpochSecretForChatRoomId(chatRoomId).map {
            RowSecretCodec.decryptRetainedEpochSecret(holder.requireCipher(), it)
        }

    override suspend fun getDefenestratableMarmotRetainedEpochSecretForChatRoomId(
        chatRoomId: HexKey,
        epochCutOffPoint: Long,
    ): List<MarmotRetainedEpochSecret> =
        delegate.getDefenestratableMarmotRetainedEpochSecretForChatRoomId(chatRoomId, epochCutOffPoint).map {
            RowSecretCodec.decryptRetainedEpochSecret(holder.requireCipher(), it)
        }

    override suspend fun insert(marmotRetainedEpochSecret: MarmotRetainedEpochSecret) {
        val cipher = holder.ensureReady(database)
        delegate.insert(RowSecretCodec.encryptRetainedEpochSecret(cipher, marmotRetainedEpochSecret))
    }

    override suspend fun defenestrate(marmotRetainedEpochSecrets: List<MarmotRetainedEpochSecret>) {
        if (marmotRetainedEpochSecrets.isEmpty()) return
        delegate.defenestrate(marmotRetainedEpochSecrets)
        database.scrubFreedPages()
    }

    override suspend fun deleteForChatRoomId(chatRoomId: HexKey) {
        delegate.deleteForChatRoomId(chatRoomId)
        database.scrubFreedPages()
    }
}

internal class EncryptedMarmotConvergenceWindowDao(
    private val database: GizaDatabase,
    private val delegate: MarmotConvergenceWindowDao,
    private val holder: DatabaseSecretCipherHolder,
) : MarmotConvergenceWindowDao by delegate {
    override suspend fun forChatRoomId(chatRoomId: HexKey): MarmotConvergenceWindow? =
        delegate.forChatRoomId(chatRoomId)?.let {
            RowSecretCodec.decryptConvergenceWindow(holder.requireCipher(), it)
        }

    override suspend fun upsert(marmotConvergenceWindow: MarmotConvergenceWindow) {
        val cipher = holder.ensureReady(database)
        delegate.upsert(RowSecretCodec.encryptConvergenceWindow(cipher, marmotConvergenceWindow))
    }

    override suspend fun deleteForChatRoomId(chatRoomId: HexKey) {
        delegate.deleteForChatRoomId(chatRoomId)
        database.scrubFreedPages()
    }
}

internal class EncryptedMarmotSenderRatchetDao(
    private val database: GizaDatabase,
    private val delegate: MarmotSenderRatchetDao,
    private val holder: DatabaseSecretCipherHolder,
) : MarmotSenderRatchetDao by delegate {
    override suspend fun forChatRoomId(chatRoomId: HexKey): MarmotSenderRatchet? =
        delegate.forChatRoomId(chatRoomId)?.let {
            RowSecretCodec.decryptSenderRatchet(holder.requireCipher(), it)
        }

    override suspend fun upsert(marmotSenderRatchet: MarmotSenderRatchet) {
        val cipher = holder.ensureReady(database)
        delegate.upsert(RowSecretCodec.encryptSenderRatchet(cipher, marmotSenderRatchet))
    }

    override suspend fun deleteForChatRoomId(chatRoomId: HexKey) {
        delegate.deleteForChatRoomId(chatRoomId)
        database.scrubFreedPages()
    }
}

internal class EncryptedDkgSessionDao(
    private val database: GizaDatabase,
    private val delegate: DkgSessionDao,
    private val holder: DatabaseSecretCipherHolder,
) : DkgSessionDao by delegate {
    override suspend fun getSessionById(sessionId: String, userPublicKey: HexKey): DkgSession? =
        delegate.getSessionById(sessionId, userPublicKey)?.let { RowSecretCodec.decryptDkgSession(holder.requireCipher(), it) }

    override suspend fun completeIfRunning(
        sessionId: String,
        userPublicKey: HexKey,
        thresholdPublicKey: HexKey?,
        secretShare: HexKey?,
        publicShares: String?,
        recoveryData: HexKey?,
        updatedAt: kotlin.time.Instant,
    ): Int = delegate.completeIfRunning(
        sessionId = sessionId,
        userPublicKey = userPublicKey,
        thresholdPublicKey = thresholdPublicKey,
        secretShare = secretShare?.let {
            holder.ensureReady(database).encryptText(it, "DkgSession", "secretShare", sessionId)
        },
        publicShares = publicShares,
        recoveryData = recoveryData,
        updatedAt = updatedAt,
    )

    override fun observeSessionById(sessionId: String, userPublicKey: HexKey): Flow<DkgSession?> =
        delegate.observeSessionById(sessionId, userPublicKey).map { row ->
            row?.let { RowSecretCodec.decryptDkgSession(holder.requireCipher(), it) }
        }

    override fun observeLatestSessionForChatRoom(chatRoomId: String, userPublicKey: HexKey): Flow<DkgSession?> =
        delegate.observeLatestSessionForChatRoom(chatRoomId, userPublicKey).map { row ->
            row?.let { RowSecretCodec.decryptDkgSession(holder.requireCipher(), it) }
        }

    override suspend fun getLatestSessionForChatRoom(chatRoomId: String, userPublicKey: HexKey): DkgSession? =
        delegate.getLatestSessionForChatRoom(chatRoomId, userPublicKey)?.let {
            RowSecretCodec.decryptDkgSession(holder.requireCipher(), it)
        }

    override suspend fun getOwnSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): List<DkgSession> =
        delegate.getOwnSessionsForChatRoom(chatRoomId, userPublicKey).map {
            RowSecretCodec.decryptDkgSession(holder.requireCipher(), it)
        }

    override fun observeOwnSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): Flow<List<DkgSession>> =
        delegate.observeOwnSessionsForChatRoom(chatRoomId, userPublicKey).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptDkgSession(cipher, it) }
        }

    override suspend fun getRunningOwnSessionsFor(chatRoomId: String, userPublicKey: HexKey): List<DkgSession> =
        delegate.getRunningOwnSessionsFor(chatRoomId, userPublicKey).map {
            RowSecretCodec.decryptDkgSession(holder.requireCipher(), it)
        }

    override suspend fun getLatestSessionFor(chatRoomId: String, parentChatRoomId: String?, userPublicKey: HexKey): DkgSession? =
        delegate.getLatestSessionFor(chatRoomId, parentChatRoomId, userPublicKey)?.let {
            RowSecretCodec.decryptDkgSession(holder.requireCipher(), it)
        }

    override suspend fun getLatestSubgroupSessionFor(
        chatRoomId: String,
        parentChatRoomId: String,
        participantPublicKeys: String,
        userPublicKey: HexKey,
    ): DkgSession? =
        delegate.getLatestSubgroupSessionFor(chatRoomId, parentChatRoomId, participantPublicKeys, userPublicKey)?.let {
            RowSecretCodec.decryptDkgSession(holder.requireCipher(), it)
        }

    override fun observeSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): Flow<List<DkgSession>> =
        delegate.observeSessionsForChatRoom(chatRoomId, userPublicKey).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptDkgSession(cipher, it) }
        }

    override suspend fun getKeyHoldingSessions(userPublicKey: HexKey): List<DkgSession> =
        delegate.getKeyHoldingSessions(userPublicKey).map { RowSecretCodec.decryptDkgSession(holder.requireCipher(), it) }

    override suspend fun getCompletedSessionsForUser(userPublicKey: HexKey): List<DkgSession> =
        delegate.getCompletedSessionsForUser(userPublicKey).map {
            RowSecretCodec.decryptDkgSession(holder.requireCipher(), it)
        }

    override suspend fun getByParentChatRoomId(parentChatRoomId: String, userPublicKey: HexKey): List<DkgSession> =
        delegate.getByParentChatRoomId(parentChatRoomId, userPublicKey).map {
            RowSecretCodec.decryptDkgSession(holder.requireCipher(), it)
        }

    override suspend fun getRunningSessionsFor(userPublicKey: HexKey): List<DkgSession> =
        delegate.getRunningSessionsFor(userPublicKey).map {
            RowSecretCodec.decryptDkgSession(holder.requireCipher(), it)
        }

    override suspend fun getUnapprovedRunningSessionsFor(userPublicKey: HexKey): List<DkgSession> =
        delegate.getUnapprovedRunningSessionsFor(userPublicKey).map {
            RowSecretCodec.decryptDkgSession(holder.requireCipher(), it)
        }

    override fun observeCompletedSessionsCoordinatedBy(userPublicKey: HexKey): Flow<List<DkgSession>> =
        delegate.observeCompletedSessionsCoordinatedBy(userPublicKey).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptDkgSession(cipher, it) }
        }

    override suspend fun upsert(dkgSession: DkgSession) {
        val cipher = holder.ensureReady(database)
        delegate.upsert(RowSecretCodec.encryptDkgSession(cipher, dkgSession))
    }
}

internal class EncryptedKeyShareDao(
    private val database: GizaDatabase,
    private val delegate: KeyShareDao,
    private val holder: DatabaseSecretCipherHolder,
) : KeyShareDao by delegate {
    override suspend fun getGeneration(dkgSessionId: String, userPublicKey: HexKey, generation: Int): KeyShareGeneration? =
        delegate.getGeneration(dkgSessionId, userPublicKey, generation)?.let {
            RowSecretCodec.decryptKeyShareGeneration(holder.requireCipher(), it)
        }

    override suspend fun getActive(dkgSessionId: String, userPublicKey: HexKey): KeyShareGeneration? =
        delegate.getActive(dkgSessionId, userPublicKey)?.let {
            RowSecretCodec.decryptKeyShareGeneration(holder.requireCipher(), it)
        }

    override suspend fun getGenerations(dkgSessionId: String, userPublicKey: HexKey): List<KeyShareGeneration> =
        delegate.getGenerations(dkgSessionId, userPublicKey).map {
            RowSecretCodec.decryptKeyShareGeneration(holder.requireCipher(), it)
        }

    override suspend fun upsert(generation: KeyShareGeneration) {
        val encoded = if (generation.secretShare != null) {
            RowSecretCodec.encryptKeyShareGeneration(holder.ensureReady(database), generation)
        } else {
            generation
        }
        delegate.upsert(encoded)
    }
}

internal class EncryptedShareRefreshDao(
    private val database: GizaDatabase,
    private val delegate: ShareRefreshDao,
    private val holder: DatabaseSecretCipherHolder,
) : ShareRefreshDao() {
    override suspend fun getSessionById(id: String, userPublicKey: HexKey): ShareRefreshSession? =
        delegate.getSessionById(id, userPublicKey)?.let {
            RowSecretCodec.decryptShareRefreshSession(holder.requireCipher(), it)
        }

    override fun observeSessionById(id: String, userPublicKey: HexKey): Flow<ShareRefreshSession?> =
        delegate.observeSessionById(id, userPublicKey).map { row ->
            row?.let { RowSecretCodec.decryptShareRefreshSession(holder.requireCipher(), it) }
        }

    override suspend fun getSessionsForKey(dkgSessionId: String, userPublicKey: HexKey): List<ShareRefreshSession> =
        delegate.getSessionsForKey(dkgSessionId, userPublicKey).map {
            RowSecretCodec.decryptShareRefreshSession(holder.requireCipher(), it)
        }

    override suspend fun getRunningSessionsFor(userPublicKey: HexKey): List<ShareRefreshSession> =
        delegate.getRunningSessionsFor(userPublicKey).map {
            RowSecretCodec.decryptShareRefreshSession(holder.requireCipher(), it)
        }

    override fun observeRunningCount(userPublicKey: HexKey): Flow<Int> = delegate.observeRunningCount(userPublicKey)

    override fun observeSessionsForRoom(chatRoomId: String, userPublicKey: HexKey): Flow<List<ShareRefreshSession>> =
        delegate.observeSessionsForRoom(chatRoomId, userPublicKey).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptShareRefreshSession(cipher, it) }
        }

    override suspend fun upsert(session: ShareRefreshSession) {
        val cipher = holder.ensureReady(database)
        delegate.upsert(RowSecretCodec.encryptShareRefreshSession(cipher, session))
    }

    override suspend fun upsert(message: ShareRefreshMessage) = delegate.upsert(message)

    override suspend fun getMessagesForSession(sessionId: String, userPublicKey: HexKey): List<ShareRefreshMessage> =
        delegate.getMessagesForSession(sessionId, userPublicKey)

    override suspend fun getMessagesByKind(sessionId: String, userPublicKey: HexKey, kind: Kind): List<ShareRefreshMessage> =
        delegate.getMessagesByKind(sessionId, userPublicKey, kind)

    override suspend fun getMessage(
        sessionId: String,
        userPublicKey: HexKey,
        kind: Kind,
        participantPublicKey: HexKey,
    ): ShareRefreshMessage? = delegate.getMessage(sessionId, userPublicKey, kind, participantPublicKey)

    override suspend fun insertConfirmation(confirmation: ShareRefreshConfirmation): Unit =
        throw UnsupportedOperationException("Use confirmAndStore")

    override suspend fun getConfirmation(dkgSessionId: String, userPublicKey: HexKey, baseGeneration: Int): ShareRefreshConfirmation? =
        delegate.getConfirmation(dkgSessionId, userPublicKey, baseGeneration)

    override suspend fun upsertGeneration(generation: KeyShareGeneration): Unit =
        throw UnsupportedOperationException("Use confirmAndStore")

    override suspend fun upsertMembers(members: List<KeyShareMember>): Unit =
        throw UnsupportedOperationException("Use confirmAndStore")

    override suspend fun confirmAndStore(
        confirmation: ShareRefreshConfirmation,
        generation: KeyShareGeneration,
        members: List<KeyShareMember>,
    ): String {
        val encodedGeneration = if (generation.secretShare != null) {
            RowSecretCodec.encryptKeyShareGeneration(holder.ensureReady(database), generation)
        } else {
            generation
        }
        return delegate.confirmAndStore(confirmation, encodedGeneration, members)
    }
}

internal class EncryptedShareRepairDao(
    private val database: GizaDatabase,
    private val delegate: ShareRepairDao,
    private val holder: DatabaseSecretCipherHolder,
) : ShareRepairDao by delegate {
    override suspend fun getSessionById(id: String, userPublicKey: HexKey): ShareRepairSession? =
        delegate.getSessionById(id, userPublicKey)?.let {
            RowSecretCodec.decryptShareRepairSession(holder.requireCipher(), it)
        }

    override suspend fun getSessionsForKey(dkgSessionId: String, userPublicKey: HexKey): List<ShareRepairSession> =
        delegate.getSessionsForKey(dkgSessionId, userPublicKey).map {
            RowSecretCodec.decryptShareRepairSession(holder.requireCipher(), it)
        }

    override suspend fun getAwaitingBindingForKey(dkgSessionId: String): List<ShareRepairSession> =
        delegate.getAwaitingBindingForKey(dkgSessionId).map {
            RowSecretCodec.decryptShareRepairSession(holder.requireCipher(), it)
        }

    override suspend fun getRunningSessionsFor(userPublicKey: HexKey): List<ShareRepairSession> =
        delegate.getRunningSessionsFor(userPublicKey).map {
            RowSecretCodec.decryptShareRepairSession(holder.requireCipher(), it)
        }

    override suspend fun upsert(session: ShareRepairSession) {
        val cipher = holder.ensureReady(database)
        delegate.upsert(RowSecretCodec.encryptShareRepairSession(cipher, session))
    }
}

internal class EncryptedInboxKeyDao(
    private val database: GizaDatabase,
    private val delegate: InboxKeyDao,
    private val holder: DatabaseSecretCipherHolder,
) : InboxKeyDao by delegate {
    override suspend fun getCeremony(id: String, userPublicKey: HexKey): InboxKeyCeremony? =
        delegate.getCeremony(id, userPublicKey)?.let { RowSecretCodec.decryptInboxKeyCeremony(holder.requireCipher(), it) }

    override fun observeCeremony(id: String, userPublicKey: HexKey): Flow<InboxKeyCeremony?> =
        delegate.observeCeremony(id, userPublicKey).map { row ->
            row?.let { RowSecretCodec.decryptInboxKeyCeremony(holder.requireCipher(), it) }
        }

    override suspend fun getLatestCeremony(chatRoomId: String, userPublicKey: HexKey): InboxKeyCeremony? =
        delegate.getLatestCeremony(chatRoomId, userPublicKey)?.let {
            RowSecretCodec.decryptInboxKeyCeremony(holder.requireCipher(), it)
        }

    override fun observeLatestCeremony(chatRoomId: String, userPublicKey: HexKey): Flow<InboxKeyCeremony?> =
        delegate.observeLatestCeremony(chatRoomId, userPublicKey).map { row ->
            row?.let { RowSecretCodec.decryptInboxKeyCeremony(holder.requireCipher(), it) }
        }

    override suspend fun getRunningCeremonies(userPublicKey: HexKey): List<InboxKeyCeremony> =
        delegate.getRunningCeremonies(userPublicKey).map {
            RowSecretCodec.decryptInboxKeyCeremony(holder.requireCipher(), it)
        }

    override suspend fun getRunningCeremoniesIn(chatRoomId: String, userPublicKey: HexKey): List<InboxKeyCeremony> =
        delegate.getRunningCeremoniesIn(chatRoomId, userPublicKey).map {
            RowSecretCodec.decryptInboxKeyCeremony(holder.requireCipher(), it)
        }

    override suspend fun getCompletedCeremonies(chatRoomId: String, userPublicKey: HexKey): List<InboxKeyCeremony> =
        delegate.getCompletedCeremonies(chatRoomId, userPublicKey).map {
            RowSecretCodec.decryptInboxKeyCeremony(holder.requireCipher(), it)
        }

    override suspend fun upsertCeremony(ceremony: InboxKeyCeremony) {
        val encoded = if (ceremony.round1Random != null || ceremony.round2AuxRandom != null) {
            RowSecretCodec.encryptInboxKeyCeremony(holder.ensureReady(database), ceremony)
        } else {
            ceremony
        }
        delegate.upsertCeremony(encoded)
    }

    override suspend fun getKeys(chatRoomId: String, userPublicKey: HexKey): List<InboxKey> =
        delegate.getKeys(chatRoomId, userPublicKey).map {
            RowSecretCodec.decryptInboxKey(holder.requireCipher(), it)
        }

    override fun observeKeys(chatRoomId: String, userPublicKey: HexKey): Flow<List<InboxKey>> =
        delegate.observeKeys(chatRoomId, userPublicKey).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptInboxKey(cipher, it) }
        }

    override suspend fun getKey(chatRoomId: String, userPublicKey: HexKey, generation: Int): InboxKey? =
        delegate.getKey(chatRoomId, userPublicKey, generation)?.let {
            RowSecretCodec.decryptInboxKey(holder.requireCipher(), it)
        }

    override suspend fun getHeldKeys(userPublicKey: HexKey): List<InboxKey> =
        delegate.getHeldKeys(userPublicKey).map { RowSecretCodec.decryptInboxKey(holder.requireCipher(), it) }

    override fun observeHeldKeys(userPublicKey: HexKey): Flow<List<InboxKey>> =
        delegate.observeHeldKeys(userPublicKey).map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptInboxKey(cipher, it) }
        }

    override suspend fun findByPublicKey(chatRoomId: String, publicKey: HexKey): InboxKey? =
        delegate.findByPublicKey(chatRoomId, publicKey)?.let {
            RowSecretCodec.decryptInboxKey(holder.requireCipher(), it)
        }

    override suspend fun findHeldByPublicKey(userPublicKey: HexKey, publicKey: HexKey): InboxKey? =
        delegate.findHeldByPublicKey(userPublicKey, publicKey)?.let {
            RowSecretCodec.decryptInboxKey(holder.requireCipher(), it)
        }

    override suspend fun upsertKey(key: InboxKey) {
        val encoded = if (key.secretKey != null) {
            RowSecretCodec.encryptInboxKey(holder.ensureReady(database), key)
        } else {
            key
        }
        delegate.upsertKey(encoded)
    }

    override suspend fun wipeKeys(chatRoomId: String, userPublicKey: HexKey, at: Instant) {
        delegate.wipeKeys(chatRoomId, userPublicKey, at)
        database.scrubFreedPages()
    }
}

internal class EncryptedFrostSigningSessionDao(
    private val database: GizaDatabase,
    private val delegate: FrostSigningSessionDao,
    private val holder: DatabaseSecretCipherHolder,
) : FrostSigningSessionDao by delegate {
    private suspend fun verifySessionAndLedger(
        cipher: DatabaseSecretCipher,
        session: mobi.giza.compose.database.model.FrostSigningSession,
    ): mobi.giza.compose.database.model.FrostSigningSession {
        val decryptedItems = delegate.getItems(session.id, session.userPublicKey).map {
            RowSecretCodec.decryptFrostSigningItem(cipher, it)
        }
        FrostSigningStateAuth.verifyOrThrow(cipher, session, decryptedItems)
        val ledgerMac = database.frostSigningSessionLedgerDao().getMac(session.id, session.userPublicKey)
        if (ledgerMac == null || ledgerMac != session.stateAuthMac) {
            throw DatabaseStateRollbackException(
                "FROST signing session ${session.id} state replay or unauthenticated state mutation detected",
            )
        }
        return session
    }

    private suspend fun ensureNoDeletedOrUnledgeredSessions() {
        if (database.frostSigningSessionLedgerDao().hasSessionSetDivergence()) {
            throw DatabaseStateRollbackException(
                "FROST signing session set diverged from monotonic state ledger (possible session deletion or unauthenticated insert)",
            )
        }
    }

    override suspend fun getSessionById(sessionId: String, userPublicKey: HexKey): mobi.giza.compose.database.model.FrostSigningSession? =
        holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
            val session = delegate.getSessionById(sessionId, userPublicKey)
            if (session == null) {
                if (database.frostSigningSessionLedgerDao().getMac(sessionId, userPublicKey) != null) {
                    throw DatabaseStateRollbackException(
                        "FROST signing session $sessionId missing while present in monotonic state ledger",
                    )
                }
                null
            } else {
                verifySessionAndLedger(cipher, session)
            }
        }

    override suspend fun getSessionIdsForChatRoom(chatRoomId: String, userPublicKey: HexKey): List<String> =
        holder.withAuthenticatedFrostReadSnapshot(database) {
            ensureNoDeletedOrUnledgeredSessions()
            delegate.getSessionIdsForChatRoom(chatRoomId, userPublicKey)
        }

    override suspend fun getCompletedSessionIdsForUser(userPublicKey: HexKey): List<String> =
        holder.withAuthenticatedFrostReadSnapshot(database) {
            ensureNoDeletedOrUnledgeredSessions()
            delegate.getCompletedSessionIdsForUser(userPublicKey)
        }

    override fun observeSessionById(sessionId: String, userPublicKey: HexKey): Flow<mobi.giza.compose.database.model.FrostSigningSession?> =
        delegate.observeSessionById(sessionId, userPublicKey).map {
            // Re-read session, items, ledger, and DatabaseStateEpoch inside ONE pinned MVCC
            // snapshot so concurrent legitimate writes between Room's Flow invalidation query and
            // verification can never trigger a false split-snapshot rollback error.
            holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
                val freshSession = delegate.getSessionById(sessionId, userPublicKey)
                if (freshSession == null) {
                    if (database.frostSigningSessionLedgerDao().getMac(sessionId, userPublicKey) != null) {
                        throw DatabaseStateRollbackException(
                            "FROST signing session $sessionId missing while present in monotonic state ledger",
                        )
                    }
                    null
                } else {
                    verifySessionAndLedger(cipher, freshSession)
                }
            }
        }

    override fun observeSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): Flow<List<LocalFrostSigningSession>> =
        delegate.observeSessionsForChatRoom(chatRoomId, userPublicKey).map {
            // Re-query sessions, items, proposer profiles, ledger, and DatabaseStateEpoch inside
            // ONE pinned MVCC snapshot so Flow collectors never straddle concurrent write commits.
            holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
                val sessions = delegate.getSessionsForChatRoom(chatRoomId, userPublicKey)
                val coordinatorKeys = sessions.map { it.coordinatorPublicKey }.distinct()
                val proposersByKey = if (coordinatorKeys.isEmpty()) {
                    emptyMap()
                } else {
                    coordinatorKeys
                        .chunked(500)
                        .flatMap { chunk -> database.profileDao().getProfileByPublicKeys(chunk) }
                        .associateBy { it.publicKey }
                }
                val verified = sessions.map { session ->
                    val decryptedItems = delegate.getItems(session.id, session.userPublicKey).map { item ->
                        RowSecretCodec.decryptFrostSigningItem(cipher, item)
                    }
                    FrostSigningStateAuth.verifyOrThrow(cipher, session, decryptedItems)
                    val ledgerMac = database.frostSigningSessionLedgerDao().getMac(session.id, session.userPublicKey)
                    if (ledgerMac == null || ledgerMac != session.stateAuthMac) {
                        throw DatabaseStateRollbackException(
                            "FROST signing session ${session.id} state replay detected",
                        )
                    }
                    LocalFrostSigningSession(
                        session = session,
                        unorderedItems = decryptedItems,
                        proposer = proposersByKey[session.coordinatorPublicKey],
                    )
                }
                ensureNoDeletedOrUnledgeredSessions()
                verified
            }
        }

    override suspend fun getLatestSessionForChatRoom(chatRoomId: String, userPublicKey: HexKey): mobi.giza.compose.database.model.FrostSigningSession? =
        holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
            val session = delegate.getLatestSessionForChatRoom(chatRoomId, userPublicKey)
            val verified = session?.let { verifySessionAndLedger(cipher, it) }
            ensureNoDeletedOrUnledgeredSessions()
            verified
        }

    override suspend fun getSessionsForChatRoom(chatRoomId: String, userPublicKey: HexKey): List<mobi.giza.compose.database.model.FrostSigningSession> =
        holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
            val verified = delegate.getSessionsForChatRoom(chatRoomId, userPublicKey).map { verifySessionAndLedger(cipher, it) }
            ensureNoDeletedOrUnledgeredSessions()
            verified
        }

    override suspend fun getOpenUnansweredSessionsFor(userPublicKey: HexKey): List<mobi.giza.compose.database.model.FrostSigningSession> =
        holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
            val verified = delegate.getOpenUnansweredSessionsFor(userPublicKey).map { verifySessionAndLedger(cipher, it) }
            ensureNoDeletedOrUnledgeredSessions()
            verified
        }

    override suspend fun getOpenSessionsForKey(dkgSessionId: String, userPublicKey: HexKey): List<mobi.giza.compose.database.model.FrostSigningSession> =
        holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
            val verified = delegate.getOpenSessionsForKey(dkgSessionId, userPublicKey).map { verifySessionAndLedger(cipher, it) }
            ensureNoDeletedOrUnledgeredSessions()
            verified
        }

    override suspend fun getItems(sessionId: String, userPublicKey: HexKey): List<FrostSigningItem> =
        holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
            val decrypted = delegate.getItems(sessionId, userPublicKey).map { RowSecretCodec.decryptFrostSigningItem(cipher, it) }
            val session = delegate.getSessionById(sessionId, userPublicKey)
            val ledgerMac = database.frostSigningSessionLedgerDao().getMac(sessionId, userPublicKey)
            if (session != null) {
                FrostSigningStateAuth.verifyOrThrow(cipher, session, decrypted)
                if (ledgerMac == null || ledgerMac != session.stateAuthMac) {
                    throw DatabaseStateRollbackException(
                        "FROST signing session $sessionId state replay detected",
                    )
                }
            } else if (ledgerMac != null) {
                throw DatabaseStateRollbackException(
                    "FROST signing session $sessionId missing while present in monotonic state ledger",
                )
            }
            decrypted
        }

    override fun observeItems(sessionId: String, userPublicKey: HexKey): Flow<List<FrostSigningItem>> =
        delegate.observeItems(sessionId, userPublicKey).map {
            holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
                val decrypted = delegate.getItems(sessionId, userPublicKey).map { RowSecretCodec.decryptFrostSigningItem(cipher, it) }
                val session = delegate.getSessionById(sessionId, userPublicKey)
                val ledgerMac = database.frostSigningSessionLedgerDao().getMac(sessionId, userPublicKey)
                if (session != null) {
                    FrostSigningStateAuth.verifyOrThrow(cipher, session, decrypted)
                    if (ledgerMac == null || ledgerMac != session.stateAuthMac) {
                        throw DatabaseStateRollbackException(
                            "FROST signing session $sessionId state replay detected",
                        )
                    }
                } else if (ledgerMac != null) {
                    throw DatabaseStateRollbackException(
                        "FROST signing session $sessionId missing while present in monotonic state ledger",
                    )
                }
                decrypted
            }
        }

    override suspend fun getItem(sessionId: String, userPublicKey: HexKey, itemIndex: Int): FrostSigningItem? =
        holder.withAuthenticatedFrostReadSnapshot(database) { cipher ->
            val item = delegate.getItem(sessionId, userPublicKey, itemIndex)?.let {
                RowSecretCodec.decryptFrostSigningItem(cipher, it)
            }
            val session = delegate.getSessionById(sessionId, userPublicKey)
            val ledgerMac = database.frostSigningSessionLedgerDao().getMac(sessionId, userPublicKey)
            if (session != null) {
                val allItems = delegate.getItems(sessionId, userPublicKey).map { RowSecretCodec.decryptFrostSigningItem(cipher, it) }
                FrostSigningStateAuth.verifyOrThrow(cipher, session, allItems)
                if (ledgerMac == null || ledgerMac != session.stateAuthMac) {
                    throw DatabaseStateRollbackException(
                        "FROST signing session $sessionId state replay detected",
                    )
                }
            } else if (ledgerMac != null) {
                throw DatabaseStateRollbackException(
                    "FROST signing session $sessionId missing while present in monotonic state ledger",
                )
            }
            item
        }

    private suspend fun verifyExistingSessionAndLedgerBeforeWrite(
        cipher: DatabaseSecretCipher,
        sessionId: String,
        userPublicKey: HexKey,
        existingSession: mobi.giza.compose.database.model.FrostSigningSession?,
        existingItems: List<FrostSigningItem>,
    ) {
        val ledgerMac = database.frostSigningSessionLedgerDao().getMac(sessionId, userPublicKey)
        if (existingSession == null) {
            if (ledgerMac != null) {
                throw DatabaseStateRollbackException(
                    "FROST signing session $sessionId missing while present in monotonic state ledger",
                )
            }
            return
        }
        FrostSigningStateAuth.verifyOrThrow(cipher, existingSession, existingItems)
        if (ledgerMac == null || ledgerMac != existingSession.stateAuthMac) {
            throw DatabaseStateRollbackException(
                "FROST signing session $sessionId state replay or unauthenticated state mutation detected",
            )
        }
    }

    private fun requiresEpochRatchetForSessionTransition(
        existing: mobi.giza.compose.database.model.FrostSigningSession?,
        updated: mobi.giza.compose.database.model.FrostSigningSession,
    ): Boolean {
        if (existing == null) {
            return updated.ownPartialSignedAt != null
        }
        if (updated.ownPartialSignedAt != existing.ownPartialSignedAt) return true
        if (updated.signDeclinedAt != existing.signDeclinedAt) return true
        if (updated.stage != existing.stage &&
            (updated.stage == mobi.giza.compose.database.model.types.FrostSigningStage.FAILED ||
                updated.stage == mobi.giza.compose.database.model.types.FrostSigningStage.COMPLETE)
        ) {
            return true
        }
        return false
    }

    private fun requiresEpochRatchetForItemTransitions(
        existingItems: List<FrostSigningItem>,
        updatedItems: List<FrostSigningItem>,
    ): Boolean {
        if (existingItems.isEmpty() || updatedItems.isEmpty()) return false
        val existingByIndex = existingItems.associateBy { it.itemIndex }
        return updatedItems.any { updated ->
            val prev = existingByIndex[updated.itemIndex]
            prev != null && prev.nonceRandom.isNotEmpty() && updated.nonceRandom != prev.nonceRandom
        }
    }

    override suspend fun upsert(frostSigningSession: mobi.giza.compose.database.model.FrostSigningSession) {
        val cipher = holder.ensureReady(database)
        var ratchetEpoch = false
        holder.withMonotonicStateAdvance(database, shouldAdvance = { ratchetEpoch }) {
            val existingItems = delegate.getItems(frostSigningSession.id, frostSigningSession.userPublicKey).map {
                RowSecretCodec.decryptFrostSigningItem(cipher, it)
            }
            val existingSession = delegate.getSessionById(frostSigningSession.id, frostSigningSession.userPublicKey)
            verifyExistingSessionAndLedgerBeforeWrite(
                cipher, frostSigningSession.id, frostSigningSession.userPublicKey, existingSession, existingItems,
            )
            ratchetEpoch = requiresEpochRatchetForSessionTransition(existingSession, frostSigningSession)
            val mac = FrostSigningStateAuth.computeMac(cipher, frostSigningSession, existingItems)
            delegate.upsert(frostSigningSession.copy(stateAuthMac = mac))
            database.frostSigningSessionLedgerDao().upsert(
                FrostSigningSessionLedger(frostSigningSession.id, frostSigningSession.userPublicKey, mac),
            )
        }
    }

    override suspend fun upsert(frostSigningItem: FrostSigningItem) {
        upsertItems(listOf(frostSigningItem))
    }

    override suspend fun upsertItems(items: List<FrostSigningItem>) {
        if (items.isEmpty()) {
            delegate.upsertItems(items)
            return
        }
        val cipher = holder.ensureReady(database)
        var ratchetEpoch = false
        holder.withMonotonicStateAdvance(database, shouldAdvance = { ratchetEpoch }) {
            val bySession = items.groupBy { it.sessionId to it.userPublicKey }
            for ((key, batch) in bySession) {
                val (sessionId, userPublicKey) = key
                val encryptedBatch = batch.map { RowSecretCodec.encryptFrostSigningItem(cipher, it) }
                val parent = delegate.getSessionById(sessionId, userPublicKey)
                if (parent == null) {
                    if (database.frostSigningSessionLedgerDao().getMac(sessionId, userPublicKey) != null) {
                        throw DatabaseStateRollbackException(
                            "FROST signing session $sessionId missing while present in monotonic state ledger",
                        )
                    }
                    delegate.upsertItems(encryptedBatch)
                } else {
                    val existingDecrypted = delegate.getItems(sessionId, userPublicKey).map {
                        RowSecretCodec.decryptFrostSigningItem(cipher, it)
                    }
                    verifyExistingSessionAndLedgerBeforeWrite(cipher, sessionId, userPublicKey, parent, existingDecrypted)
                    if (requiresEpochRatchetForItemTransitions(existingDecrypted, batch)) {
                        ratchetEpoch = true
                    }
                    val mergedByIndex = LinkedHashMap<Int, FrostSigningItem>()
                    for (dec in existingDecrypted) {
                        mergedByIndex[dec.itemIndex] = dec
                    }
                    for (updated in batch) {
                        mergedByIndex[updated.itemIndex] = updated
                    }
                    val mac = FrostSigningStateAuth.computeMac(cipher, parent, mergedByIndex.values.toList())
                    delegate.upsertSessionAndItems(parent.copy(stateAuthMac = mac), encryptedBatch)
                    database.frostSigningSessionLedgerDao().upsert(FrostSigningSessionLedger(sessionId, userPublicKey, mac))
                }
            }
        }
    }

    override suspend fun upsertSessionAndItems(
        session: mobi.giza.compose.database.model.FrostSigningSession,
        items: List<FrostSigningItem>,
    ) {
        val cipher = holder.ensureReady(database)
        var ratchetEpoch = false
        holder.withMonotonicStateAdvance(database, shouldAdvance = { ratchetEpoch }) {
            val existingDecrypted = delegate.getItems(session.id, session.userPublicKey).map {
                RowSecretCodec.decryptFrostSigningItem(cipher, it)
            }
            val existingSession = delegate.getSessionById(session.id, session.userPublicKey)
            verifyExistingSessionAndLedgerBeforeWrite(cipher, session.id, session.userPublicKey, existingSession, existingDecrypted)
            ratchetEpoch = requiresEpochRatchetForSessionTransition(existingSession, session) ||
                requiresEpochRatchetForItemTransitions(existingDecrypted, items)
            val mergedByIndex = LinkedHashMap<Int, FrostSigningItem>()
            for (dec in existingDecrypted) {
                mergedByIndex[dec.itemIndex] = dec
            }
            for (updated in items) {
                mergedByIndex[updated.itemIndex] = updated
            }
            val mac = FrostSigningStateAuth.computeMac(cipher, session, mergedByIndex.values.toList())
            val encryptedItems = items.map { RowSecretCodec.encryptFrostSigningItem(cipher, it) }
            delegate.upsertSessionAndItems(session.copy(stateAuthMac = mac), encryptedItems)
            database.frostSigningSessionLedgerDao().upsert(FrostSigningSessionLedger(session.id, session.userPublicKey, mac))
        }
    }

    override suspend fun recordOwnPartialAndWipeSessionNonces(
        session: mobi.giza.compose.database.model.FrostSigningSession,
        wipedItems: List<FrostSigningItem>,
        message: mobi.giza.compose.database.model.FrostSignerMessage,
    ) {
        val cipher = holder.ensureReady(database)
        holder.withMonotonicStateAdvance(database) {
            val existingDecrypted = delegate.getItems(session.id, session.userPublicKey).map {
                RowSecretCodec.decryptFrostSigningItem(cipher, it)
            }
            val existingSession = delegate.getSessionById(session.id, session.userPublicKey)
            verifyExistingSessionAndLedgerBeforeWrite(cipher, session.id, session.userPublicKey, existingSession, existingDecrypted)
            val mac = FrostSigningStateAuth.computeMac(cipher, session, wipedItems)
            val encryptedItems = wipedItems.map { RowSecretCodec.encryptFrostSigningItem(cipher, it) }
            delegate.recordOwnPartialAndWipeSessionNonces(
                session = session.copy(stateAuthMac = mac),
                wipedItems = encryptedItems,
                message = message,
            )
            database.frostSigningSessionLedgerDao().upsert(FrostSigningSessionLedger(session.id, session.userPublicKey, mac))
        }
    }
}

internal class EncryptedGroupDmDao(
    private val database: GizaDatabase,
    private val delegate: GroupDmDao,
    private val holder: DatabaseSecretCipherHolder,
) : GroupDmDao() {
    override suspend fun getRound(id: HexKey): GroupEcdhRound? = delegate.getRound(id)
    override suspend fun getOpenRounds(chatRoomId: HexKey): List<GroupEcdhRound> = delegate.getOpenRounds(chatRoomId)
    override fun observeOpenRounds(chatRoomId: HexKey): Flow<List<GroupEcdhRound>> = delegate.observeOpenRounds(chatRoomId)
    override suspend fun getAllOpenRounds(): List<GroupEcdhRound> = delegate.getAllOpenRounds()
    override suspend fun countWrapRoundsSince(chatRoomId: HexKey, since: Instant): Int =
        delegate.countWrapRoundsSince(chatRoomId, since)
    override suspend fun insertRound(round: GroupEcdhRound): Long = delegate.insertRound(round)
    override suspend fun upsertRound(round: GroupEcdhRound) = delegate.upsertRound(round)
    override suspend fun getPartials(roundId: HexKey): List<GroupEcdhPartial> =
        delegate.getPartials(roundId).map { RowSecretCodec.decryptGroupEcdhPartial(holder.requireCipher(), it) }
    override fun observeOpenPartials(chatRoomId: HexKey): Flow<List<GroupEcdhPartial>> =
        delegate.observeOpenPartials(chatRoomId).map { rows ->
            rows.map { RowSecretCodec.decryptGroupEcdhPartial(holder.requireCipher(), it) }
        }
    override suspend fun insertPartial(partial: GroupEcdhPartial): Long {
        val cipher = holder.ensureReady(database)
        return delegate.insertPartial(RowSecretCodec.encryptGroupEcdhPartial(cipher, partial))
    }
    override suspend fun upsertPartial(partial: GroupEcdhPartial) {
        val cipher = holder.ensureReady(database)
        delegate.upsertPartial(RowSecretCodec.encryptGroupEcdhPartial(cipher, partial))
    }

    override suspend fun getConversationKey(chatRoomId: HexKey, peer: HexKey): GroupConversationKey? =
        delegate.getConversationKey(chatRoomId, peer)?.let {
            RowSecretCodec.decryptGroupConversationKey(holder.requireCipher(), it)
        }

    override suspend fun getConversationKeys(chatRoomId: HexKey): List<GroupConversationKey> =
        delegate.getConversationKeys(chatRoomId).map {
            RowSecretCodec.decryptGroupConversationKey(holder.requireCipher(), it)
        }

    override suspend fun insertConversationKey(key: GroupConversationKey): Long {
        val cipher = holder.ensureReady(database)
        return delegate.insertConversationKey(RowSecretCodec.encryptGroupConversationKey(cipher, key))
    }

    override suspend fun getWrap(id: HexKey): GroupDmWrap? = delegate.getWrap(id)
    override suspend fun getWrapsInState(chatRoomId: HexKey, state: String): List<GroupDmWrap> =
        delegate.getWrapsInState(chatRoomId, state)
    override fun observePendingWraps(chatRoomId: HexKey): Flow<List<GroupDmWrap>> =
        delegate.observePendingWraps(chatRoomId)
    override fun observeNewestWrapTimes(): Flow<Instant?> = delegate.observeNewestWrapTimes()
    override suspend fun newestWrapCreatedAt(chatRoomId: HexKey): Instant? = delegate.newestWrapCreatedAt(chatRoomId)
    override suspend fun insertWrap(wrap: GroupDmWrap): Long = delegate.insertWrap(wrap)
    override suspend fun insertWrapIfQueueHasRoom(wrap: GroupDmWrap, maxQueued: Int): Long =
        delegate.insertWrapIfQueueHasRoom(wrap, maxQueued)
    override suspend fun upsertWrap(wrap: GroupDmWrap) = delegate.upsertWrap(wrap)
    override suspend fun getMessage(chatRoomId: HexKey, rumorId: HexKey): GroupDmMessage? =
        delegate.getMessage(chatRoomId, rumorId)?.let { RowSecretCodec.decryptGroupDmMessage(holder.requireCipher(), it) }
    override suspend fun getMessageBySigningSession(signingSessionId: String): GroupDmMessage? =
        delegate.getMessageBySigningSession(signingSessionId)?.let {
            RowSecretCodec.decryptGroupDmMessage(holder.requireCipher(), it)
        }
    override fun observeMessages(chatRoomId: HexKey): Flow<List<GroupDmMessage>> =
        delegate.observeMessages(chatRoomId).map { rows ->
            rows.map { RowSecretCodec.decryptGroupDmMessage(holder.requireCipher(), it) }
        }
    override fun observeConversation(chatRoomId: HexKey, conversationId: HexKey): Flow<List<GroupDmMessage>> =
        delegate.observeConversation(chatRoomId, conversationId).map { rows ->
            rows.map { RowSecretCodec.decryptGroupDmMessage(holder.requireCipher(), it) }
        }
    override suspend fun getMessages(chatRoomId: HexKey): List<GroupDmMessage> =
        delegate.getMessages(chatRoomId).map { RowSecretCodec.decryptGroupDmMessage(holder.requireCipher(), it) }
    override fun observeUnreadCount(chatRoomId: HexKey): Flow<Int> = delegate.observeUnreadCount(chatRoomId)
    override suspend fun countUnread(chatRoomId: HexKey): Int = delegate.countUnread(chatRoomId)
    override suspend fun markRead(chatRoomId: HexKey, conversationId: HexKey, at: Instant) =
        delegate.markRead(chatRoomId, conversationId, at)
    override suspend fun insertMessage(message: GroupDmMessage): Long {
        val cipher = holder.ensureReady(database)
        return delegate.insertMessage(RowSecretCodec.encryptGroupDmMessage(cipher, message))
    }
    override suspend fun getOwed(): List<GroupDmOutbound> = delegate.getOwed()
    override fun observeOwed(): Flow<List<GroupDmOutbound>> = delegate.observeOwed()
    override suspend fun markPublished(signingSessionId: String, sealId: HexKey, at: Instant) =
        delegate.markPublished(signingSessionId, sealId, at)
    override suspend fun markAttempt(signingSessionId: String, sealId: HexKey, next: Instant) =
        delegate.markAttempt(signingSessionId, sealId, next)
    override suspend fun setOutboundWrapIfActive(signingSessionId: String, sealId: HexKey, wrapJson: String): Int =
        delegate.setOutboundWrapIfActive(signingSessionId, sealId, wrapJson)
    override suspend fun resetOutboundRetryIfActive(signingSessionId: String, sealId: HexKey): Int =
        delegate.resetOutboundRetryIfActive(signingSessionId, sealId)
    override suspend fun getOutbound(signingSessionId: String): List<GroupDmOutbound> =
        delegate.getOutbound(signingSessionId)
    override fun observeOutbound(chatRoomId: HexKey): Flow<List<GroupDmOutbound>> =
        delegate.observeOutbound(chatRoomId)
    override suspend fun insertOutbound(outbound: GroupDmOutbound): Long = delegate.insertOutbound(outbound)
    override suspend fun upsertOutbound(outbound: GroupDmOutbound) = delegate.upsertOutbound(outbound)
    override suspend fun deleteConversationKeys(chatRoomId: HexKey) {
        delegate.deleteConversationKeys(chatRoomId)
        database.scrubFreedPages()
    }
    override suspend fun deleteMessages(chatRoomId: HexKey) = delegate.deleteMessages(chatRoomId)
    override suspend fun deleteWraps(chatRoomId: HexKey) = delegate.deleteWraps(chatRoomId)
    override suspend fun deleteRounds(chatRoomId: HexKey) = delegate.deleteRounds(chatRoomId)
    override suspend fun deleteOutbound(chatRoomId: HexKey) = delegate.deleteOutbound(chatRoomId)
    override suspend fun wipeRoom(chatRoomId: HexKey) {
        delegate.wipeRoom(chatRoomId)
        database.scrubFreedPages()
    }
}

internal class EncryptedConfederationCeremonyDao(
    private val database: GizaDatabase,
    private val delegate: ConfederationCeremonyDao,
    private val holder: DatabaseSecretCipherHolder,
) : ConfederationCeremonyDao by delegate {
    override suspend fun getCeremony(id: String): ConfederationCeremony? =
        delegate.getCeremony(id)?.let { RowSecretCodec.decryptConfederationCeremony(holder.requireCipher(), it) }

    override fun observeCeremony(id: String): Flow<ConfederationCeremony?> =
        delegate.observeCeremony(id).map { row ->
            row?.let { RowSecretCodec.decryptConfederationCeremony(holder.requireCipher(), it) }
        }

    override suspend fun getLatestForProposal(proposalId: HexKey): ConfederationCeremony? =
        delegate.getLatestForProposal(proposalId)?.let {
            RowSecretCodec.decryptConfederationCeremony(holder.requireCipher(), it)
        }

    override fun observeLatestForProposal(proposalId: HexKey): Flow<ConfederationCeremony?> =
        delegate.observeLatestForProposal(proposalId).map { row ->
            row?.let { RowSecretCodec.decryptConfederationCeremony(holder.requireCipher(), it) }
        }

    override suspend fun getRunning(userPublicKey: HexKey): List<ConfederationCeremony> =
        delegate.getRunning(userPublicKey).map {
            RowSecretCodec.decryptConfederationCeremony(holder.requireCipher(), it)
        }

    override suspend fun upsert(ceremony: ConfederationCeremony) {
        val encoded = if (ceremony.dealerSeeds != null || ceremony.recoveryNonces != null) {
            RowSecretCodec.encryptConfederationCeremony(holder.ensureReady(database), ceremony)
        } else {
            ceremony
        }
        delegate.upsert(encoded)
    }
}

internal class EncryptedGovernanceProposalDao(
    private val database: GizaDatabase,
    private val delegate: GovernanceProposalDao,
    private val holder: DatabaseSecretCipherHolder,
) : GovernanceProposalDao by delegate {
    override suspend fun getById(id: String): GovernanceProposal? =
        delegate.getById(id)?.let { RowSecretCodec.decryptGovernanceProposal(holder.requireCipher(), it) }

    override suspend fun getBySession(sessionId: String): List<GovernanceProposal> =
        delegate.getBySession(sessionId).map {
            RowSecretCodec.decryptGovernanceProposal(holder.requireCipher(), it)
        }

    override suspend fun getForRoom(chatRoomId: String): List<GovernanceProposal> =
        delegate.getForRoom(chatRoomId).map {
            RowSecretCodec.decryptGovernanceProposal(holder.requireCipher(), it)
        }

    override suspend fun upsert(proposal: GovernanceProposal) {
        val cipher = holder.ensureReady(database)
        delegate.upsert(RowSecretCodec.encryptGovernanceProposal(cipher, proposal))
    }

    override fun observeAll(): Flow<List<GovernanceProposal>> =
        delegate.observeAll().map { list ->
            val cipher = holder.requireCipher()
            list.map { RowSecretCodec.decryptGovernanceProposal(cipher, it) }
        }

    override suspend fun getAll(): List<GovernanceProposal> =
        delegate.getAll().map { RowSecretCodec.decryptGovernanceProposal(holder.requireCipher(), it) }
}

internal class EncryptedMarmotPublishObligationDao(
    private val database: GizaDatabase,
    private val delegate: MarmotPublishObligationDao,
    private val holder: DatabaseSecretCipherHolder,
) : MarmotPublishObligationDao by delegate {
    override suspend fun upsert(obligation: MarmotPublishObligation) {
        val cipher = holder.ensureReady(database)
        delegate.upsert(RowSecretCodec.encryptPublishObligation(cipher, obligation))
    }

    override suspend fun getAll(): List<MarmotPublishObligation> =
        delegate.getAll().map { RowSecretCodec.decryptPublishObligation(holder.requireCipher(), it) }

    override suspend fun delete(obligationId: String): Int {
        val deleted = delegate.delete(obligationId)
        if (deleted > 0) {
            database.scrubFreedPages()
        }
        return deleted
    }
}

internal class EncryptedMarmotCommitResultDao(
    private val database: GizaDatabase,
    private val delegate: MarmotCommitResultDao,
    private val holder: DatabaseSecretCipherHolder,
) : MarmotCommitResultDao by delegate {
    override suspend fun getMarmotCommitRequestById(nostrEventId: HexKey): MarmotCommitResult? =
        delegate.getMarmotCommitRequestById(nostrEventId)?.let {
            RowSecretCodec.decryptCommitResult(holder.requireCipher(), it)
        }

    override suspend fun getByObligationId(obligationId: HexKey): MarmotCommitResult? =
        delegate.getByObligationId(obligationId)?.let {
            RowSecretCodec.decryptCommitResult(holder.requireCipher(), it)
        }

    override suspend fun getAllByObligationId(obligationId: HexKey): List<MarmotCommitResult> {
        val rows = delegate.getAllByObligationId(obligationId)
        if (rows.isEmpty()) return emptyList()
        val cipher = holder.requireCipher()
        return rows.map { RowSecretCodec.decryptCommitResult(cipher, it) }
    }

    override suspend fun clearRejectedObligationBytes(nostrEventId: HexKey, updatedAt: Instant): Int {
        val cleared = delegate.clearRejectedObligationBytes(nostrEventId, updatedAt)
        if (cleared > 0) {
            database.scrubFreedPages()
        }
        return cleared
    }

    override suspend fun markSuperseded(nostrEventId: HexKey, supersededAt: Instant): Int {
        val updated = delegate.markSuperseded(nostrEventId, supersededAt)
        if (updated > 0) {
            database.scrubFreedPages()
        }
        return updated
    }

    override suspend fun upsert(marmotCommitResult: MarmotCommitResult) {
        val cipher = holder.ensureReady(database)
        delegate.upsert(RowSecretCodec.encryptCommitResult(cipher, marmotCommitResult))
    }
}
