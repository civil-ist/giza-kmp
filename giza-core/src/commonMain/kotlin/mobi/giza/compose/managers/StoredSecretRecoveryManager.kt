package mobi.giza.compose.managers

import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip44Encryption.Nip44
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.PublicKey
import kotlin.time.Clock
import kotlin.time.Instant
import mobi.giza.compose.nostr.MessageTime
import mobi.giza.compose.cryptography.storedsecret.SecretCapsule
import mobi.giza.compose.cryptography.threshold.Dleq
import mobi.giza.compose.cryptography.threshold.EcdhPartial
import mobi.giza.compose.cryptography.threshold.NpubTweak
import mobi.giza.compose.cryptography.threshold.ThresholdEcdh
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.StoredSecret
import mobi.giza.compose.database.model.StoredSecretRecovery
import mobi.giza.compose.database.model.StoredSecretRecoveryAnswer
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.StoredSecretRecoveryState
import mobi.giza.compose.database.model.types.StoredSecretState
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.storedsecret.StoredSecretEvents
import mobi.giza.compose.nostr.storedsecret.StoredSecretType

/**
 * Opening a stored secret that is not an nsec, for one holder, once `t` holders agree
 * (docs/group-stored-secrets.md, D9).
 *
 * A holder asks, in their own words. Every other holder is asked once; approving sends
 * `Dᵢ = sᵢ·R` with a DLEQ proof that it was made with the share the group knows them by,
 * sealed to the requester's host key. The requester's device checks each proof, combines `t`
 * of them into `Z = k·R`, and opens the capsule. Nobody's share moves: what the requester learns
 * is `Z` for this one `R`, which opens this secret and nothing else.
 *
 * The plaintext is never stored. [open] recomputes it from the partials on file, and [forget]
 * deletes those partials, after which seeing it again takes a new request.
 */
object StoredSecretRecoveryManager {
    private val logger = Logger.withTag("StoredSecretRecoveryManager")

    /** Deterministic crash/race interleaving for JVM tests, immediately before reveal commits. */
    internal var beforeRevealCommitForTest: (suspend () -> Unit)? = null

    /** The longest reason, in characters. */
    const val MAX_REASON_LENGTH = 280

    // ---- asking --------------------------------------------------------------------------------------------------

    suspend fun request(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
        secretId: HexKey,
        reason: String,
    ): StoredSecretRecovery {
        val secret = database.storedSecretDao().getById(secretId) ?: throw IllegalStateException("This device holds no such secret")
        check(secret.chatRoomId == localChatRoom.chatRoom.id) { "Another group holds this secret" }
        check(secret.type == StoredSecretType.OPAQUE) { "A stored nsec signs; it is not opened" }
        check(secret.state == StoredSecretState.HELD) { "The group doesn't hold this secret" }
        val words = reason.trim().take(MAX_REASON_LENGTH)
        val hostPublic = ChillDkgRitualManager.deriveHostPublicKey(nostrPrivateKey).value.toHex()
        val recovery = StoredSecretRecovery(
            id = RandomInstance.bytes(32).toHex(),
            secretId = secretId,
            requesterPublicKey = userPublicKey,
            requesterHostKey = hostPublic,
            reason = words,
        )
        database.storedSecretDao().upsert(recovery)
        StoredSecretManager.broadcast(
            database, localChatRoom, userPublicKey, StoredSecretEvents.RECOVERY_REQUEST, words,
            arrayOf(
                arrayOf(StoredSecretEvents.SECRET_TAG, secretId),
                arrayOf(StoredSecretEvents.REQUEST_TAG, recovery.id),
                arrayOf(StoredSecretEvents.HOST_KEY_TAG, hostPublic),
            ),
        )
        StoredSecretManager.announce(
            database, secret.chatRoomId, ChatMessage.TYPE_STORED_SECRET_RECOVERY_REQUESTED,
            "asked to open “${secret.label}”.", userPublicKey, userPublicKey,
            Clock.System.now(),
        )
        // The requester is a holder, and its own share counts: answered here, never sent.
        database.storedSecretDao().upsert(StoredSecretRecoveryAnswer(recovery.id, userPublicKey, approved = true))
        return recovery
    }

    // ---- answering -----------------------------------------------------------------------------------------------

    /** Sends this holder's partial for [requestId], sealed to the requester. */
    suspend fun approve(database: GizaDatabase, localChatRoom: LocalChatRoom, userPublicKey: HexKey, nostrPrivateKey: ByteArray, requestId: HexKey) {
        val recovery = database.storedSecretDao().getRecovery(requestId) ?: return
        if (recovery.state != StoredSecretRecoveryState.REQUESTED || recovery.requesterPublicKey == userPublicKey) return
        if (answered(database, requestId, userPublicKey)) return
        val secret = heldOpaque(database, recovery.secretId)?.takeIf { it.chatRoomId == localChatRoom.chatRoom.id } ?: return
        val key = database.dkgSessionDao().getSessionById(secret.id, secret.userPublicKey) ?: return
        val shares = ShareGenerations.active(database, key)
        val share = shares.secretShare ?: throw IllegalStateException("This device holds no share of “${secret.label}”")
        val id = shares.signerIds[userPublicKey] ?: throw IllegalStateException("This device is not one of its holders")
        val publicShare = shares.publicShares?.getOrNull(id) ?: return
        val capsule = pointOf(secret.capsule) ?: return

        val partial = EcdhPartial.compute(share, capsule)
        val proof = Dleq.prove(share, publicShare, capsule, partial, context(requestId, shares.generation, id), RandomInstance.bytes(32))
        val payload = "${partial.value.toHex()}:${proof.toHex()}:$id:${shares.generation}"
        val hostSecret = ChillDkgRitualManager.deriveHostSecretKey(nostrPrivateKey)
        val sealed = Nip44.encrypt(payload, hostSecret.value.toByteArray(), xOnly(recovery.requesterHostKey)).encodePayload()

        StoredSecretManager.broadcast(
            database, localChatRoom, userPublicKey, StoredSecretEvents.RECOVERY_PARTIAL, sealed,
            arrayOf(
                arrayOf(StoredSecretEvents.SECRET_TAG, secret.id),
                arrayOf(StoredSecretEvents.REQUEST_TAG, requestId),
                arrayOf(StoredSecretEvents.TO_TAG, recovery.requesterPublicKey),
                arrayOf(StoredSecretEvents.HOST_KEY_TAG, hostSecret.publicKey().value.toHex()),
            ),
        )
        database.storedSecretDao().upsert(StoredSecretRecoveryAnswer(requestId, userPublicKey, approved = true))
    }

    suspend fun decline(database: GizaDatabase, localChatRoom: LocalChatRoom, userPublicKey: HexKey, requestId: HexKey, reason: String = "") {
        val recovery = database.storedSecretDao().getRecovery(requestId) ?: return
        if (recovery.state != StoredSecretRecoveryState.REQUESTED || answered(database, requestId, userPublicKey)) return
        StoredSecretManager.inRoom(database, recovery.secretId, localChatRoom) ?: return
        val words = reason.trim().take(MAX_REASON_LENGTH)
        StoredSecretManager.broadcast(
            database, localChatRoom, userPublicKey, StoredSecretEvents.RECOVERY_DECLINE, words,
            arrayOf(arrayOf(StoredSecretEvents.SECRET_TAG, recovery.secretId), arrayOf(StoredSecretEvents.REQUEST_TAG, requestId)),
        )
        database.storedSecretDao().upsert(StoredSecretRecoveryAnswer(requestId, userPublicKey, approved = false, reason = words.ifEmpty { null }))
        settleDeclines(database, recovery)
    }

    /** Whether this device's owner still owes [requestId] an answer. */
    suspend fun isAwaitingAnswer(database: GizaDatabase, recovery: StoredSecretRecovery, userPublicKey: HexKey): Boolean =
        recovery.state == StoredSecretRecoveryState.REQUESTED &&
            recovery.requesterPublicKey != userPublicKey &&
            !answered(database, recovery.id, userPublicKey)

    // ---- inbound -------------------------------------------------------------------------------------------------

    suspend fun process(database: GizaDatabase, localChatRoom: LocalChatRoom, event: Event, userPublicKey: HexKey, nostrPrivateKey: ByteArray) {
        when (event.kind) {
            StoredSecretEvents.RECOVERY_REQUEST -> acceptRequest(database, localChatRoom, event, userPublicKey)
            StoredSecretEvents.RECOVERY_PARTIAL -> if (requestInRoom(database, event, localChatRoom)) recordPartial(database, event, userPublicKey, nostrPrivateKey)
            StoredSecretEvents.RECOVERY_DECLINE -> if (requestInRoom(database, event, localChatRoom)) recordDecline(database, event)
        }
    }

    /** Whether the request [event] answers is about a secret [localChatRoom] holds. */
    private suspend fun requestInRoom(database: GizaDatabase, event: Event, localChatRoom: LocalChatRoom): Boolean {
        val requestId = StoredSecretEvents.parseRequestId(event.tags) ?: return false
        val recovery = database.storedSecretDao().getRecovery(requestId) ?: return false
        return StoredSecretManager.inRoom(database, recovery.secretId, localChatRoom) != null
    }

    private suspend fun acceptRequest(database: GizaDatabase, localChatRoom: LocalChatRoom, event: Event, userPublicKey: HexKey) {
        val secretId = StoredSecretEvents.parseSecretId(event.tags) ?: return
        val requestId = StoredSecretEvents.parseRequestId(event.tags) ?: return
        if (database.storedSecretDao().getRecovery(requestId) != null) return
        val secret = heldOpaque(database, secretId)?.takeIf { it.chatRoomId == localChatRoom.chatRoom.id } ?: return
        val requesterHost = StoredSecretEvents.value(event.tags, StoredSecretEvents.HOST_KEY_TAG)?.lowercase()?.takeIf { it.length == 66 } ?: return
        // Only a holder may ask, under the host key the deal knew them by.
        val holder = database.storedSecretDao().getHolders(secretId).firstOrNull { it.memberPublicKey == event.pubKey } ?: return
        if (holder.hostPublicKey != requesterHost) {
            logger.w("A request to open ${secretId.take(8)} names another host key than its holder's; ignoring")
            return
        }
        val recovery = StoredSecretRecovery(
            id = requestId,
            secretId = secretId,
            requesterPublicKey = event.pubKey,
            requesterHostKey = requesterHost,
            reason = event.content.take(MAX_REASON_LENGTH),
            createdAt = Instant.fromEpochSeconds(event.createdAt),
        )
        database.storedSecretDao().upsert(recovery)
        database.storedSecretDao().upsert(StoredSecretRecoveryAnswer(requestId, event.pubKey, approved = true, answeredAt = recovery.createdAt))
        StoredSecretManager.announceOnce(
            database, secret.chatRoomId, ChatMessage.TYPE_STORED_SECRET_RECOVERY_REQUESTED,
            "asked to open “${secret.label}”.", event.pubKey, userPublicKey,
            MessageTime.claimed(event.createdAt),
        )
        StoredSecretManager.announceOnce(
            database, secret.chatRoomId, ChatMessage.TYPE_STORED_SECRET_RECOVERY_APPROVAL_NEEDED,
            "A holder asks to open “${secret.label}”. Approve it to send your part.", userPublicKey, userPublicKey,
            Clock.System.now(),
        )
        // Answers that arrived before the request did.
        database.marmotInnerEventDao()
            .getByChatRoomAndKinds(secret.chatRoomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL, StoredSecretEvents.RECOVERY_DECLINE))
            .filter { StoredSecretEvents.parseRequestId(it.tags) == requestId }
            .forEach { stored ->
                val replay = Event(stored.id, stored.publicKey, stored.createdAt.epochSeconds, stored.kind, stored.tags, stored.content, "")
                if (stored.kind == StoredSecretEvents.RECOVERY_DECLINE) recordDecline(database, replay)
                else database.storedSecretDao().upsert(StoredSecretRecoveryAnswer(requestId, stored.publicKey, approved = true, answeredAt = stored.createdAt))
            }
    }

    private suspend fun recordPartial(database: GizaDatabase, event: Event, userPublicKey: HexKey, nostrPrivateKey: ByteArray) {
        val requestId = StoredSecretEvents.parseRequestId(event.tags) ?: return
        val recovery = database.storedSecretDao().getRecovery(requestId) ?: return
        val holders = database.storedSecretDao().getHolders(recovery.secretId)
        if (holders.none { it.memberPublicKey == event.pubKey }) return
        database.storedSecretDao().upsert(StoredSecretRecoveryAnswer(requestId, event.pubKey, approved = true, answeredAt = Instant.fromEpochSeconds(event.createdAt)))
        if (recovery.requesterPublicKey != userPublicKey) return
        // A partial that arrives after the secret was shown is one more than it took; it goes
        // the way the others went, or it and one more late one would open it again.
        if (recovery.state == StoredSecretRecoveryState.CLOSED) return forget(database, requestId, userPublicKey)
        if (recovery.state != StoredSecretRecoveryState.REQUESTED) return
        // The requester: once t partials check out, the secret can be opened.
        if (open(database, requestId, userPublicKey, nostrPrivateKey) != null) {
            val opened = database.storedSecretDao().markRecoveryOpenedIfRequested(
                id = requestId,
                now = Clock.System.now(),
            ) > 0
            if (opened) {
                val secret = database.storedSecretDao().getById(recovery.secretId) ?: return
                StoredSecretManager.announceOnce(
                    database, secret.chatRoomId, ChatMessage.TYPE_STORED_SECRET_RECOVERED,
                    "opened “${secret.label}”.", userPublicKey, userPublicKey,
                    Clock.System.now(),
                )
            }
        }
    }

    private suspend fun recordDecline(database: GizaDatabase, event: Event) {
        val requestId = StoredSecretEvents.parseRequestId(event.tags) ?: return
        val recovery = database.storedSecretDao().getRecovery(requestId) ?: return
        if (database.storedSecretDao().getHolders(recovery.secretId).none { it.memberPublicKey == event.pubKey }) return
        database.storedSecretDao().upsert(
            StoredSecretRecoveryAnswer(requestId, event.pubKey, approved = false, reason = event.content.take(MAX_REASON_LENGTH).ifEmpty { null }, answeredAt = Instant.fromEpochSeconds(event.createdAt))
        )
        settleDeclines(database, recovery)
    }

    /** Once more holders have said no than could still make `t`, the request can never open. */
    private suspend fun settleDeclines(database: GizaDatabase, recovery: StoredSecretRecovery) {
        val current = database.storedSecretDao().getRecovery(recovery.id) ?: return
        if (current.state != StoredSecretRecoveryState.REQUESTED) return
        val secret = database.storedSecretDao().getById(current.secretId) ?: return
        val holders = database.storedSecretDao().getHolders(secret.id).size
        val declines = database.storedSecretDao().getAnswers(current.id).count { !it.approved }
        if (holders - declines < secret.threshold) {
            database.storedSecretDao().markRecoveryDeclinedIfRequested(
                id = current.id,
                now = Clock.System.now(),
            )
        }
    }

    // ---- opening -------------------------------------------------------------------------------------------------

    /**
     * The plaintext of [requestId], recomputed from the partials on file and this device's own
     * share, or null while fewer than `t` check out. Only the requester's device can: the
     * partials are sealed to its host key. Nothing it computes is stored.
     */
    suspend fun open(database: GizaDatabase, requestId: HexKey, userPublicKey: HexKey, nostrPrivateKey: ByteArray): String? {
        val recovery = database.storedSecretDao().getRecovery(requestId) ?: return null
        if (recovery.requesterPublicKey != userPublicKey) return null
        if (recovery.state != StoredSecretRecoveryState.REQUESTED && recovery.state != StoredSecretRecoveryState.OPENED) return null
        val secret = database.storedSecretDao().getById(recovery.secretId)
            ?.takeIf { it.type == StoredSecretType.OPAQUE && it.state == StoredSecretState.HELD }
            ?: return null
        val key = database.dkgSessionDao().getSessionById(secret.id, secret.userPublicKey) ?: return null
        val shares = ShareGenerations.active(database, key)
        val capsule = pointOf(secret.capsule) ?: return null
        val publicShares = shares.publicShares ?: return null
        val hostSecret = ChillDkgRitualManager.deriveHostSecretKey(nostrPrivateKey)

        val partials = linkedMapOf<Int, PublicKey>()
        shares.secretShare?.let { own -> shares.signerIds[userPublicKey]?.let { id -> partials[id] = EcdhPartial.compute(own, capsule) } }

        val holders = database.storedSecretDao().getHolders(secret.id)
        database.marmotInnerEventDao()
            .getByChatRoomAndKinds(secret.chatRoomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
            .filter { StoredSecretEvents.parseRequestId(it.tags) == requestId && StoredSecretEvents.value(it.tags, StoredSecretEvents.TO_TAG) == userPublicKey }
            .forEach { stored ->
                val holder = holders.firstOrNull { it.memberPublicKey == stored.publicKey } ?: return@forEach
                val parsed = runCatching {
                    Nip44.decrypt(stored.content, hostSecret.value.toByteArray(), xOnly(holder.hostPublicKey))
                }.getOrNull()?.split(":")?.takeIf { it.size == 4 } ?: return@forEach
                val id = parsed[2].toIntOrNull()?.takeIf { it == holder.participantId } ?: return@forEach
                val generation = parsed[3].toIntOrNull() ?: return@forEach
                if (generation != shares.generation) return@forEach
                val partial = pointOf(parsed[0]) ?: return@forEach
                val proof = Dleq.Proof.fromHex(parsed[1]) ?: return@forEach
                val publicShare = publicShares.getOrNull(id) ?: return@forEach
                if (!Dleq.verify(publicShare, capsule, partial, context(requestId, generation, id), proof)) {
                    logger.w("A partial for ${requestId.take(8)} from participant $id fails its proof; dropping it")
                    return@forEach
                }
                partials[id] = partial
            }

        if (partials.size < secret.threshold) return null
        val chosen = partials.entries.take(secret.threshold).associate { it.key to it.value }
        val z = ThresholdEcdh.combine(chosen, NpubTweak.of(PublicKey(ByteVector(secret.thresholdPublicKey.hexToByteArray())), emptyList()), capsule)
        return SecretCapsule.open(secret.ciphertext ?: return null, z)
    }

    /**
     * The plaintext of [requestId], once: the partials that open it are deleted atomically with
     * marking the request [StoredSecretRecoveryState.CLOSED] and recording [walScrubPending], and
     * the WAL is truncated and verified afterward (D9, D11). What the screen holds in memory is
     * then the only copy, and goes with it -- a hide, a back, or the process being killed. Seeing
     * it again takes a new request, which the holders answer again.
     */
    suspend fun reveal(database: GizaDatabase, requestId: HexKey, userPublicKey: HexKey, nostrPrivateKey: ByteArray): String? {
        val plaintext = open(database, requestId, userPublicKey, nostrPrivateKey) ?: return null
        beforeRevealCommitForTest?.invoke()
        val scrubGeneration = database.withWriteTransaction<Long?> {
            val recovery = database.storedSecretDao().getRecovery(requestId) ?: return@withWriteTransaction null
            if (recovery.requesterPublicKey != userPublicKey) return@withWriteTransaction null
            val secret = database.storedSecretDao().getById(recovery.secretId) ?: return@withWriteTransaction null
            if (secret.type != StoredSecretType.OPAQUE || secret.state != StoredSecretState.HELD) {
                return@withWriteTransaction null
            }
            val now = Clock.System.now()
            if (database.storedSecretDao().closeRecoveryForRevealIfRevealable(requestId, userPublicKey, now) != 1) {
                return@withWriteTransaction null
            }
            deletePartialsForRequest(database, secret.chatRoomId, requestId, userPublicKey)
            recovery.walScrubGeneration + 1L
        } ?: return null
        scrubRecoveryIfVerified(database, requestId, scrubGeneration)
        return plaintext
    }

    /**
     * Deletes the partials sealed to this device for [requestId], closes a REQUESTED or OPENED
     * request that was never revealed, and scrubs the log behind them. Safe to repeat after a crash
     * or from both ON_STOP and disposal: after this the secret cannot be opened again from this request.
     */
    suspend fun forget(database: GizaDatabase, requestId: HexKey, userPublicKey: HexKey) {
        val scrubGeneration = database.withWriteTransaction<Long?> {
            val recovery = database.storedSecretDao().getRecovery(requestId) ?: return@withWriteTransaction null
            if (recovery.requesterPublicKey != userPublicKey) return@withWriteTransaction null
            val secret = database.storedSecretDao().getById(recovery.secretId) ?: return@withWriteTransaction null
            val deleted = deletePartialsForRequest(database, secret.chatRoomId, requestId, userPublicKey)
            val closeState = if (recovery.state == StoredSecretRecoveryState.REQUESTED || recovery.state == StoredSecretRecoveryState.OPENED) {
                StoredSecretRecoveryState.CLOSED
            } else {
                recovery.state
            }
            val stateChanged = closeState != recovery.state
            val scrubFlag = recovery.walScrubPending || deleted || stateChanged
            val nextGeneration = if (deleted) recovery.walScrubGeneration + 1L else recovery.walScrubGeneration
            if (deleted || stateChanged) {
                database.storedSecretDao().upsert(
                    recovery.copy(
                        state = closeState,
                        walScrubPending = scrubFlag,
                        walScrubGeneration = nextGeneration,
                        updatedAt = Clock.System.now(),
                    )
                )
            }
            if (scrubFlag) nextGeneration else null
        }
        if (scrubGeneration != null) scrubRecoveryIfVerified(database, requestId, scrubGeneration)
    }

    /**
     * Forgets every active or pending-scrub local recovery for [secretId] requested by [userPublicKey].
     * Reads directly from the database so UI lifecycle transitions cannot miss rows during loading.
     */
    internal suspend fun forgetForSecret(database: GizaDatabase, secretId: HexKey, userPublicKey: HexKey) {
        val candidates = database.storedSecretDao().getRecoveries(secretId)
            .filter {
                it.requesterPublicKey == userPublicKey &&
                    (it.state == StoredSecretRecoveryState.REQUESTED ||
                        it.state == StoredSecretRecoveryState.OPENED ||
                        it.walScrubPending)
            }
        for (recovery in candidates) {
            forget(database, recovery.id, userPublicKey)
        }
    }

    /** Finishes any partial deletion or WAL scrub left incomplete by a crash before restart. */
    internal suspend fun resumeCleanup(database: GizaDatabase, secretId: HexKey, userPublicKey: HexKey): Boolean {
        val secret = database.storedSecretDao().getById(secretId) ?: return false
        val isTerminalSecret = secret.state == StoredSecretState.RETIRED || secret.state == StoredSecretState.FAILED
        var moved = false
        for (recovery in database.storedSecretDao().getRecoveries(secretId)) {
            val isOwnActive = (recovery.state == StoredSecretRecoveryState.REQUESTED ||
                recovery.state == StoredSecretRecoveryState.OPENED) &&
                recovery.requesterPublicKey == userPublicKey
            if (recovery.state != StoredSecretRecoveryState.CLOSED && !isTerminalSecret && !isOwnActive && !recovery.walScrubPending) {
                continue
            }
            val (changedInTx, scrubGeneration) = database.withWriteTransaction<Pair<Boolean, Long?>> {
                val current = database.storedSecretDao().getRecovery(recovery.id) ?: return@withWriteTransaction false to null
                val targetUser = if (isTerminalSecret) null else userPublicKey
                val deleted = deletePartialsForRequest(database, secret.chatRoomId, current.id, targetUser)
                val closeState = if (
                    (isTerminalSecret && current.state != StoredSecretRecoveryState.CLOSED && current.state != StoredSecretRecoveryState.DECLINED) ||
                        ((current.state == StoredSecretRecoveryState.REQUESTED || current.state == StoredSecretRecoveryState.OPENED) &&
                            current.requesterPublicKey == userPublicKey)
                ) {
                    StoredSecretRecoveryState.CLOSED
                } else {
                    current.state
                }
                val stateChanged = closeState != current.state
                val scrubFlag = current.walScrubPending || deleted || stateChanged
                val nextGeneration = if (deleted) current.walScrubGeneration + 1L else current.walScrubGeneration
                if (stateChanged || deleted) {
                    database.storedSecretDao().upsert(
                        current.copy(
                            state = closeState,
                            walScrubPending = scrubFlag,
                            walScrubGeneration = nextGeneration,
                            updatedAt = Clock.System.now(),
                        )
                    )
                }
                (stateChanged || deleted) to if (scrubFlag) nextGeneration else null
            }
            val scrubbed = if (scrubGeneration != null) scrubRecoveryIfVerified(database, recovery.id, scrubGeneration) else false
            if (changedInTx || scrubbed) moved = true
        }
        return moved
    }

    internal suspend fun deletePartialsForRequest(
        database: GizaDatabase,
        chatRoomId: String,
        requestId: HexKey,
        toPublicKey: HexKey?,
    ): Boolean {
        var deleted = false
        database.marmotInnerEventDao()
            .getByChatRoomAndKinds(chatRoomId, listOf(StoredSecretEvents.RECOVERY_PARTIAL))
            .filter {
                StoredSecretEvents.parseRequestId(it.tags) == requestId &&
                    (toPublicKey == null || StoredSecretEvents.value(it.tags, StoredSecretEvents.TO_TAG) == toPublicKey)
            }
            .forEach { row ->
                database.marmotInnerEventDao().deleteById(row.id)
                deleted = true
            }
        return deleted
    }

    private suspend fun scrubRecoveryIfVerified(
        database: GizaDatabase,
        requestId: HexKey,
        expectedGeneration: Long,
    ): Boolean {
        if (!StoredSecretWalScrub.verifyScrub(database)) return false
        return database.storedSecretDao().clearRecoveryWalScrubPendingIfGeneration(requestId, expectedGeneration) > 0
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    /** What a proof is bound to: this request, the generation and the holder's id. */
    private fun context(requestId: HexKey, generation: Int, id: Int): ByteArray = Dleq.context("stored-secret:$requestId", generation, id)

    private suspend fun heldOpaque(database: GizaDatabase, secretId: HexKey): StoredSecret? =
        database.storedSecretDao().getById(secretId)?.takeIf { it.type == StoredSecretType.OPAQUE && it.state == StoredSecretState.HELD }

    private suspend fun answered(database: GizaDatabase, requestId: HexKey, member: HexKey): Boolean =
        database.storedSecretDao().getAnswers(requestId).any { it.holderPublicKey == member }

    private fun pointOf(hex: String?): PublicKey? =
        runCatching { PublicKey(ByteVector(hex!!.hexToByteArray())).takeIf { it.isValid() } }.getOrNull()

    private fun xOnly(hostPublicKey: HexKey): ByteArray = hostPublicKey.hexToByteArray().copyOfRange(1, 33)
}
