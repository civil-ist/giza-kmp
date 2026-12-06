package mobi.giza.bridge

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto
import com.vitorpamplona.quartz.utils.TimeUtils
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.ByteVector64
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.dkg.chill.ChillDKG
import fr.acinq.bitcoin.crypto.frost.AggregatedNonce
import fr.acinq.bitcoin.crypto.frost.IndividualNonce
import fr.acinq.bitcoin.crypto.frost.SecretNonce
import fr.acinq.bitcoin.crypto.frost.Session
import fr.acinq.bitcoin.utils.Either
import fr.acinq.secp256k1.ChilldkgFault
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import mobi.giza.compose.extensions.parseEventQuietlyOrNull

@Serializable
data class BridgeFrostNotification(
    val type: String,
    val profile: String,
    @SerialName("session_id") val sessionId: String,
    @SerialName("chat_room_id") val chatRoomId: String,
    val stage: String,
    val summary: String,
    @SerialName("threshold_public_key") val thresholdPublicKey: String? = null,
    @SerialName("derived_room_id") val derivedRoomId: String? = null,
    @SerialName("events_json") val eventsJson: List<String> = emptyList(),
)

/**
 * Headless ChillDKG + FROST threshold signing engine for a single `BridgeProfileEngine`.
 *
 * Security invariants mirrored from Giza's `ChillDkgRitualManager` & `FrostSigningManager`:
 * - Explicit approval gate (`approveDkg` / `approveFrost`) before publishing host keys or nonces.
 * - Unallowlisted coordinators are rejected fail-closed.
 * - Unsigned event IDs are recomputed locally under the group's own derived public key.
 * - `signerIds` + `aggregatedNonce` are strictly write-once to prevent nonce reuse / share extraction.
 * - Aggregated 64-byte BIP-340 Schnorr signatures are verified via `Nip01Crypto.verify` before completion.
 */
class BridgeFrostEngine(
    private val profileName: String,
    private val pubkeyHex: HexKey,
    private val privateKeyBytes: ByteArray,
    private val allowedUsersHex: Set<HexKey>,
    val store: BridgeFrostStore,
    private val sendRumor: suspend (
        transport: BridgeFrostTransportKind,
        chatRoomId: String,
        recipients: List<HexKey>,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
    ) -> Unit,
    private val publishSignedEvent: suspend (Event) -> Unit = {},
    private val publishSignedEvents: suspend (List<Event>) -> Unit = { events ->
        events.forEach { publishSignedEvent(it) }
    },
    private val publishFrostSignedEvents: suspend (frostSessionId: String, events: List<Event>) -> Unit = { _, events ->
        publishSignedEvents(events)
    },
    private val onNotify: suspend (BridgeFrostNotification) -> Unit = {},
    private val nowEpochSecProvider: () -> Long = { TimeUtils.now() },
) {
    private val logger = Logger.withTag("BridgeFrostEngine[$profileName]")
    private val selfLower: String = pubkeyHex.lowercase()
    private val allowedUsersLower: Set<String> = allowedUsersHex.mapTo(HashSet()) { it.lowercase() }
    private val hostSecretKey: PrivateKey = BridgeFrostProtocol.deriveHostSecretKey(privateKeyBytes)
    val hostPublicKeyHex: String = BridgeFrostProtocol.deriveHostPublicKey(privateKeyBytes).value.toByteArray().toHexKey()

    private fun isAuthorizedPeer(pubkey: HexKey): Boolean {
        val lower = pubkey.lowercase()
        return lower == selfLower || lower in allowedUsersLower
    }

    private fun dkgAuthorizationViolation(session: StoredDkgSession): String? {
        val participantsLower = session.participants.map { it.lowercase() }
        if (selfLower !in participantsLower) {
            return "Current identity ${selfLower.take(8)}… is not a participant in DKG ${session.id.take(8)}…"
        }
        if (!session.hostPublicKey.equals(hostPublicKeyHex, ignoreCase = true)) {
            return "DKG ${session.id.take(8)}… belongs to a rotated or different host identity"
        }
        if (!isAuthorizedPeer(session.coordinatorPubkey)) {
            return "DKG ${session.id.take(8)}… coordinator ${session.coordinatorPubkey.take(8)}… is not allowlisted"
        }
        val unauthorizedPeers = participantsLower.filterNot { isAuthorizedPeer(it) }
        if (unauthorizedPeers.isNotEmpty()) {
            return "DKG ${session.id.take(8)}… includes non-allowlisted participant(s): " +
                unauthorizedPeers.joinToString { "${it.take(8)}…" }
        }
        return null
    }

    private fun frostAuthorizationViolation(
        session: StoredFrostSession,
        key: StoredDkgSession,
    ): String? {
        dkgAuthorizationViolation(key)?.let { return it }
        val expectedSignerId = key.participantIds()[selfLower]
        if (expectedSignerId == null || expectedSignerId != session.signerId) {
            return "FROST ${session.id.take(8)}… signerId does not match current identity ${selfLower.take(8)}…"
        }
        if (!isAuthorizedPeer(session.coordinatorPubkey)) {
            return "FROST ${session.id.take(8)}… coordinator ${session.coordinatorPubkey.take(8)}… is not allowlisted"
        }
        return null
    }

    /**
     * Revalidates a persisted DKG session against current profile identity, host key, coordinator,
     * and participant allowlist. Returns `null` when authorized, or a violation reason otherwise.
     */
    fun dkgSessionAuthorizationError(sessionId: String): String? {
        val session = store.getDkg(sessionId)
            ?: return "Unknown DKG session ${sessionId.take(8)}…"
        return dkgAuthorizationViolation(session)
    }

    /**
     * Revalidates a persisted FROST session (and its backing DKG key) against current profile
     * identity, host key, signer ID, coordinator, and participant allowlist. Returns `null` when
     * authorized, or a violation reason otherwise.
     */
    fun frostSessionAuthorizationError(sessionId: String): String? {
        val session = store.getFrost(sessionId)
            ?: return "Unknown FROST session ${sessionId.take(8)}…"
        val key = store.getDkg(session.dkgSessionId)
            ?: return "Missing backing DKG session ${session.dkgSessionId.take(8)}…"
        return frostAuthorizationViolation(session, key)
    }

    // =========================================================================
    // ChillDKG
    // =========================================================================

    suspend fun proposeDkg(
        transport: BridgeFrostTransportKind,
        chatRoomId: String,
        threshold: Int,
        participantPubkeys: Set<HexKey>,
        subject: String? = null,
        parentChatRoomId: String? = null,
    ): StoredDkgSession {
        val members = (participantPubkeys.map { it.lowercase() } + selfLower).toSortedSet()
        require(members.size >= 2) { "ChillDKG requires at least 2 participants" }
        require(threshold in 2..members.size) { "Threshold $threshold must be in 2..${members.size}" }
        val unauthorizedPeers = members.filterNot { isAuthorizedPeer(it) }
        if (unauthorizedPeers.isNotEmpty()) {
            throw IllegalStateException(
                "Refusing ChillDKG proposal with non-allowlisted participant(s): " +
                    unauthorizedPeers.joinToString { "${it.take(8)}…" },
            )
        }

        val sessionId = RandomInstance.bytes(32).toHexKey()
        val session = StoredDkgSession(
            id = sessionId,
            transport = transport,
            chatRoomId = chatRoomId.lowercase(),
            coordinatorPubkey = pubkeyHex.lowercase(),
            threshold = threshold,
            participants = members.toList(),
            subject = subject,
            parentChatRoomId = parentChatRoomId?.lowercase(),
            hostPublicKey = hostPublicKeyHex,
            round1Random = RandomInstance.bytes(32).toHexKey(),
            round2AuxRandom = RandomInstance.bytes(32).toHexKey(),
            approved = true,
            stage = BridgeDkgStage.COLLECTING_HOST_KEYS,
            proposalSent = false,
        )
        // Persist the proposal-pending session (including round randomness) BEFORE enqueueing the
        // proposal so a crash after outbox enqueue never strands peers waiting on a session the
        // coordinator cannot recover. Delete it cleanly if outbox backpressure rejects before enqueue.
        store.saveDkg(session)
        try {
            broadcastDkgProposal(session)
        } catch (err: BridgeOutboundOutboxFullException) {
            store.deleteDkg(sessionId)
            throw err
        }
        store.saveDkg(session.copy(proposalSent = true))
        advanceDkg(sessionId)
        return store.getDkg(sessionId) ?: session
    }

    private suspend fun broadcastDkgProposal(session: StoredDkgSession) {
        val recipients = session.participants.filterNot { it == pubkeyHex.lowercase() }
        val proposalTags = BridgeFrostProtocol.assembleDkgTags(
            sessionId = session.id,
            recipients = recipients,
            threshold = session.threshold,
            parentChatRoomId = session.parentChatRoomId,
            subject = session.subject,
        )
        sendRumor(
            session.transport,
            session.chatRoomId,
            recipients,
            BridgeFrostProtocol.DKG_PROPOSAL,
            proposalTags,
            "",
        )
    }

    /**
     * Retries any approved/declined in-flight DKG or FROST ceremonies that were deferred due to
     * protocol outbox backpressure once outbox capacity frees up, strictly re-checking current
     * profile identity and allowlist authorization before every resumed action.
     */
    suspend fun resumePendingCeremonies() {
        for (dkg in store.allDkg()) {
            if (dkg.approved && dkg.stage != BridgeDkgStage.COMPLETE && dkg.stage != BridgeDkgStage.FAILED) {
                val violation = dkgAuthorizationViolation(dkg)
                if (violation != null) {
                    logger.w("Blocking resume of DKG ${dkg.id.take(8)}…: $violation")
                    continue
                }
                advanceDkg(dkg.id)
            }
        }
        for (frost in store.allFrost()) {
            if ((frost.approved || frost.declined) &&
                frost.stage != BridgeFrostStage.COMPLETE &&
                frost.stage != BridgeFrostStage.FAILED
            ) {
                val key = store.getDkg(frost.dkgSessionId)
                val violation = if (key == null) {
                    "Missing backing DKG session ${frost.dkgSessionId.take(8)}…"
                } else {
                    frostAuthorizationViolation(frost, key)
                }
                if (violation != null) {
                    logger.w("Blocking resume of FROST ${frost.id.take(8)}…: $violation")
                    continue
                }
                advanceFrost(frost.id)
            }
        }
    }

    suspend fun approveDkg(sessionId: String): StoredDkgSession {
        val existing = store.getDkg(sessionId)
            ?: throw IllegalArgumentException("Unknown DKG session: $sessionId")
        if (existing.stage == BridgeDkgStage.COMPLETE || existing.stage == BridgeDkgStage.FAILED) {
            return existing
        }
        dkgAuthorizationViolation(existing)?.let { violation ->
            throw IllegalStateException("Refusing to approve unauthorized DKG session: $violation")
        }
        val updated = existing.copy(
            approved = true,
            stage = if (existing.stage == BridgeDkgStage.AWAITING_APPROVAL) {
                BridgeDkgStage.COLLECTING_HOST_KEYS
            } else {
                existing.stage
            },
        )
        store.saveDkg(updated)
        advanceDkg(sessionId)
        return store.getDkg(sessionId) ?: updated
    }

    suspend fun handleDkgRumor(
        transport: BridgeFrostTransportKind,
        chatRoomId: String,
        rumor: Event,
    ) {
        val now = nowEpochSecProvider()
        if (!BridgeProfileEngine.isProtocolRumorFresh(rumor, BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS, now)) {
            logger.w("Dropping expired or malformed-expiry DKG rumor ${rumor.id.take(8)}…")
            return
        }
        val sessionId = BridgeFrostProtocol.parseDkgSessionId(rumor.tags) ?: return
        val sender = rumor.pubKey.lowercase()
        if (!isAuthorizedPeer(sender)) {
            logger.w("Dropping DKG rumor ${rumor.id.take(8)}… from non-allowlisted sender ${sender.take(8)}…")
            return
        }

        var session = if (rumor.kind == BridgeFrostProtocol.DKG_PROPOSAL) {
            acceptDkgProposal(transport, chatRoomId.lowercase(), rumor, sessionId)
        } else {
            store.getDkg(sessionId)
        }

        if (session == null) {
            if (rumor.kind != BridgeFrostProtocol.DKG_PROPOSAL) {
                val stashed = store.stashPendingDkg(
                    sessionId,
                    StoredPendingRumor(transport, chatRoomId.lowercase(), rumor.toJson()),
                )
                if (!stashed) {
                    logger.w("Dropped pre-proposal DKG rumor ${rumor.id.take(8)}… for $sessionId (stash rejected or cap reached)")
                }
            }
            return
        }
        if (session.stage == BridgeDkgStage.FAILED || session.stage == BridgeDkgStage.COMPLETE) return

        val alive = recordDkgMessage(session, rumor, sender)
        if (!alive) return

        // Replay any messages that arrived before the proposal, revalidating sender allowlist,
        // session authorization, and freshness per item immediately before recording so revoked
        // senders or expired entries can never mutate or terminally fail the session.
        if (rumor.kind == BridgeFrostProtocol.DKG_PROPOSAL) {
            for (pending in store.takePendingDkg(sessionId)) {
                val ev = parseEventQuietlyOrNull(pending.eventJson) ?: continue
                val pendingSender = ev.pubKey.lowercase()
                if (!isAuthorizedPeer(pendingSender)) {
                    logger.w(
                        "Dropping stashed DKG rumor ${ev.id.take(8)}… from revoked/non-allowlisted sender " +
                            "${pendingSender.take(8)}… on replay for session $sessionId",
                    )
                    continue
                }
                val itemNow = nowEpochSecProvider()
                if (!BridgeProfileEngine.isProtocolRumorFresh(
                        ev,
                        BridgeProfileEngine.CEREMONY_EXPIRY_FLOOR_SECONDS,
                        itemNow,
                    )
                ) {
                    logger.w("Dropping expired stashed DKG rumor ${ev.id.take(8)}… on replay for session $sessionId")
                    continue
                }
                val current = store.getDkg(sessionId) ?: break
                if (current.stage == BridgeDkgStage.FAILED || current.stage == BridgeDkgStage.COMPLETE) break
                dkgAuthorizationViolation(current)?.let { violation ->
                    logger.w("Halting DKG backlog replay for $sessionId: $violation")
                    return
                }
                recordDkgMessage(current, ev, pendingSender)
            }
        }

        advanceDkg(sessionId)
    }

    private suspend fun acceptDkgProposal(
        transport: BridgeFrostTransportKind,
        chatRoomId: String,
        rumor: Event,
        sessionId: String,
    ): StoredDkgSession? {
        store.getDkg(sessionId)?.let { existing ->
            dkgAuthorizationViolation(existing)?.let { violation ->
                logger.w("Refusing DKG re-proposal for unauthorized session $sessionId: $violation")
                return null
            }
            return existing
        }

        val coordinator = rumor.pubKey.lowercase()
        if (!isAuthorizedPeer(coordinator)) {
            logger.w("Refusing DKG proposal $sessionId from unallowlisted coordinator ${coordinator.take(8)}…")
            return null
        }

        val participants = BridgeFrostProtocol.parseParticipantsFromPTags(rumor).toSortedSet()
        if (selfLower !in participants) {
            logger.d("Ignoring DKG proposal $sessionId that does not include this profile")
            return null
        }
        val unauthorizedPeers = participants.filterNot { isAuthorizedPeer(it) }
        if (unauthorizedPeers.isNotEmpty()) {
            logger.w(
                "Refusing DKG proposal $sessionId with non-allowlisted participant(s): " +
                    unauthorizedPeers.joinToString { "${it.take(8)}…" },
            )
            return null
        }
        if (participants.size < 2) return null

        val threshold = BridgeFrostProtocol.parseDkgThreshold(rumor.tags) ?: return null
        if (threshold !in 2..participants.size) {
            logger.w("Refusing DKG proposal $sessionId with invalid threshold $threshold/${participants.size}")
            return null
        }

        val session = StoredDkgSession(
            id = sessionId,
            transport = transport,
            chatRoomId = chatRoomId,
            coordinatorPubkey = coordinator,
            threshold = threshold,
            participants = participants.toList(),
            subject = BridgeFrostProtocol.parseSubject(rumor.tags),
            parentChatRoomId = BridgeFrostProtocol.parseSubgroupParent(rumor.tags),
            hostPublicKey = hostPublicKeyHex,
            round1Random = RandomInstance.bytes(32).toHexKey(),
            round2AuxRandom = RandomInstance.bytes(32).toHexKey(),
            approved = false,
            stage = BridgeDkgStage.AWAITING_APPROVAL,
        )
        store.saveDkg(session)
        onNotify(
            BridgeFrostNotification(
                type = "dkg_proposal",
                profile = profileName,
                sessionId = sessionId,
                chatRoomId = chatRoomId,
                stage = session.stage.name,
                summary = "DKG proposal ${session.threshold}-of-${session.participants.size} from ${coordinator.take(8)}… awaiting approval",
            ),
        )
        return session
    }

    private suspend fun recordDkgMessage(
        session: StoredDkgSession,
        rumor: Event,
        sender: HexKey,
    ): Boolean {
        val current = store.getDkg(session.id) ?: return false
        if (!isAuthorizedPeer(sender)) {
            logger.w("Refusing to record DKG rumor ${rumor.id.take(8)}… from non-allowlisted sender ${sender.take(8)}…")
            return false
        }
        dkgAuthorizationViolation(current)?.let { violation ->
            logger.w("Refusing to record DKG rumor ${rumor.id.take(8)}… for unauthorized session ${current.id.take(8)}…: $violation")
            return false
        }
        if (sender !in current.participants) return true

        when (rumor.kind) {
            BridgeFrostProtocol.DKG_PROPOSAL -> Unit

            BridgeFrostProtocol.DKG_HOST_KEY -> {
                if (sender !in current.hostKeys) {
                    store.saveDkg(current.copy(hostKeys = current.hostKeys + (sender to rumor.content.lowercase())))
                }
            }

            BridgeFrostProtocol.DKG_ROUND_1 -> {
                if (sender !in current.round1Msgs) {
                    store.saveDkg(current.copy(round1Msgs = current.round1Msgs + (sender to rumor.content.lowercase())))
                }
            }

            BridgeFrostProtocol.DKG_COORDINATOR_ROUND_1 -> {
                if (sender != current.coordinatorPubkey) return true
                if (current.coordinatorRound1 == null) {
                    store.saveDkg(current.copy(coordinatorRound1 = rumor.content.lowercase()))
                }
            }

            BridgeFrostProtocol.DKG_ROUND_2 -> {
                if (sender !in current.round2Msgs) {
                    store.saveDkg(current.copy(round2Msgs = current.round2Msgs + (sender to rumor.content.lowercase())))
                }
            }

            BridgeFrostProtocol.DKG_CERTIFICATE -> {
                if (sender != current.coordinatorPubkey) return true
                if (current.certificate == null) {
                    store.saveDkg(current.copy(certificate = rumor.content.lowercase()))
                }
            }

            BridgeFrostProtocol.DKG_FAILURE -> {
                failDkg(current, "Abandoned by ${sender.take(8)}: ${rumor.content}")
                return false
            }
        }
        return true
    }

    private suspend fun advanceDkg(sessionId: String) {
        var session = store.getDkg(sessionId) ?: return
        if (session.stage == BridgeDkgStage.COMPLETE || session.stage == BridgeDkgStage.FAILED) return
        if (!session.approved) return
        dkgAuthorizationViolation(session)?.let { violation ->
            logger.w("Refusing to advance DKG ${session.id.take(8)}…: $violation")
            return
        }

        val self = selfLower
        val isCoordinator = session.coordinatorPubkey == self

        try {
            if (isCoordinator && !session.proposalSent) {
                broadcastDkgProposal(session)
                session = session.copy(proposalSent = true)
                store.saveDkg(session)
            }

            if (self !in session.hostKeys) {
                publishOwnDkg(session, BridgeFrostProtocol.DKG_HOST_KEY, session.hostPublicKey)
                session = store.getDkg(sessionId) ?: return
            }

            if (session.hostKeys.size < session.participants.size) return
            check(session.hostKeys.size == session.participants.size) {
                "Unexpected host key count ${session.hostKeys.size}/${session.participants.size}"
            }

            val orderedHostKeysHex = session.hostKeys.values.map { it.lowercase() }.sorted()
            val hostPublicKeys = orderedHostKeysHex.map { PublicKey(ByteVector(it.hexToByteArray())) }

            val step1 = ChillDKG.participantStep1(
                hostSecretKey = hostSecretKey,
                hostPublicKeys = hostPublicKeys,
                threshold = session.threshold,
                random = ByteVector32(session.round1Random),
            )

            if (self !in session.round1Msgs) {
                publishOwnDkg(session, BridgeFrostProtocol.DKG_ROUND_1, step1.message.toByteArray().toHexKey())
                session = store.getDkg(sessionId) ?: return
            }
            if (session.stage.ordinal < BridgeDkgStage.COLLECTING_ROUND_1.ordinal) {
                session = session.copy(stage = BridgeDkgStage.COLLECTING_ROUND_1)
                store.saveDkg(session)
            }

            if (isCoordinator && session.coordinatorRound1 == null) {
                val pmsgs1 = orderedDkgPayloads(session, session.round1Msgs) ?: return
                val cStep1 = ChillDKG.coordinatorStep1(
                    participantMessages = pmsgs1.map { ByteVector(it) },
                    hostPublicKeys = hostPublicKeys,
                    threshold = session.threshold,
                )
                cStep1.fault.raiseIfFaulty("coordinator round 1")
                val cmsg1Hex = cStep1.message.toByteArray().toHexKey()
                broadcastDkg(session, BridgeFrostProtocol.DKG_COORDINATOR_ROUND_1, cmsg1Hex)
                session = session.copy(coordinatorRound1 = cmsg1Hex)
                store.saveDkg(session)
            }

            val coordinatorRound1 = session.coordinatorRound1 ?: return

            val step2 = ChillDKG.participantStep2(
                hostSecretKey = hostSecretKey,
                state = step1.state,
                coordinatorMessage = ByteVector(coordinatorRound1.hexToByteArray()),
                auxRand = ByteVector32(session.round2AuxRandom),
            )
            step2.fault.raiseIfFaulty("round 2")

            if (self !in session.round2Msgs) {
                publishOwnDkg(session, BridgeFrostProtocol.DKG_ROUND_2, step2.certEqSignature.toByteArray().toHexKey())
                session = store.getDkg(sessionId) ?: return
            }
            if (session.stage.ordinal < BridgeDkgStage.COLLECTING_ROUND_2.ordinal) {
                session = session.copy(stage = BridgeDkgStage.COLLECTING_ROUND_2)
                store.saveDkg(session)
            }

            if (isCoordinator && session.certificate == null) {
                val pmsgs2 = orderedDkgPayloads(session, session.round2Msgs) ?: return
                val pmsgs1 = orderedDkgPayloads(session, session.round1Msgs) ?: return
                val cStep1 = ChillDKG.coordinatorStep1(
                    participantMessages = pmsgs1.map { ByteVector(it) },
                    hostPublicKeys = hostPublicKeys,
                    threshold = session.threshold,
                )
                cStep1.fault.raiseIfFaulty("coordinator round 1 replay")
                val certified = ChillDKG.coordinatorFinalize(
                    state = cStep1.state,
                    certEqSignatures = pmsgs2.map { ByteVector64(it) },
                    threshold = session.threshold,
                )
                certified.fault.raiseIfFaulty("certificate")
                val certHex = certified.certificate.toByteArray().toHexKey()
                broadcastDkg(session, BridgeFrostProtocol.DKG_CERTIFICATE, certHex)
                session = session.copy(certificate = certHex)
                store.saveDkg(session)
            }

            val certificate = session.certificate ?: return

            val output = ChillDKG.participantFinalize(
                state = step2.state,
                certificate = ByteVector(certificate.hexToByteArray()),
                nParticipants = hostPublicKeys.size,
                threshold = session.threshold,
            )
            output.fault.raiseIfFaulty("finalize")

            val thresholdPubHex = output.thresholdPublicKey?.value?.toByteArray()?.toHexKey()
                ?: error("ChillDKG finalize produced null thresholdPublicKey")
            val secretShareHex = output.secretShare?.value?.toByteArray()?.toHexKey()
                ?: error("ChillDKG finalize produced null secretShare")
            val publicSharesHex = output.publicShares.map { it.value.toByteArray().toHexKey() }
            val derivedRoomId = BridgeFrostProtocol.marmotGroupId(thresholdPubHex)

            val completed = session.copy(
                stage = BridgeDkgStage.COMPLETE,
                thresholdPublicKey = thresholdPubHex,
                secretShare = secretShareHex,
                publicShares = publicSharesHex,
                derivedRoomId = derivedRoomId,
            )
            store.saveDkg(completed)
            logger.i("Completed ChillDKG $sessionId (${completed.threshold}-of-${completed.participants.size}, derivedRoom=${derivedRoomId.take(8)}…)")
            onNotify(
                BridgeFrostNotification(
                    type = "dkg_complete",
                    profile = profileName,
                    sessionId = sessionId,
                    chatRoomId = completed.chatRoomId,
                    stage = completed.stage.name,
                    summary = "Shared key ready (${completed.threshold}-of-${completed.participants.size})",
                    thresholdPublicKey = thresholdPubHex,
                    derivedRoomId = derivedRoomId,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: BridgeOutboundOutboxFullException) {
            logger.w("Deferring ChillDKG $sessionId advancement due to protocol outbox backpressure: ${err.message}")
            return
        } catch (err: Exception) {
            logger.e("ChillDKG $sessionId failed: ${err.message}", err)
            val reason = err.message ?: err::class.simpleName ?: "ChillDKG failed"
            failDkg(session, reason)
            runCatching { broadcastDkg(session, BridgeFrostProtocol.DKG_FAILURE, reason) }
        }
    }

    private fun orderedDkgPayloads(session: StoredDkgSession, messages: Map<String, String>): List<ByteArray>? {
        if (messages.size < session.participants.size) return null
        val orderable = messages.mapNotNull { (pubkey, payload) ->
            session.hostKeys[pubkey.lowercase()]?.let { hostKey -> hostKey.lowercase() to payload }
        }
        if (orderable.size < session.participants.size) return null
        return orderable.sortedBy { it.first }.map { it.second.hexToByteArray() }
    }

    private suspend fun publishOwnDkg(session: StoredDkgSession, kind: Kind, content: String) {
        val self = pubkeyHex.lowercase()
        val current = store.getDkg(session.id) ?: session
        // Enqueue durably BEFORE marking local state as sent so outbox backpressure leaves the
        // step retryable instead of suppressing future transmission.
        broadcastDkg(current, kind, content)
        val updated = when (kind) {
            BridgeFrostProtocol.DKG_HOST_KEY -> current.copy(hostKeys = current.hostKeys + (self to content.lowercase()))
            BridgeFrostProtocol.DKG_ROUND_1 -> current.copy(round1Msgs = current.round1Msgs + (self to content.lowercase()))
            BridgeFrostProtocol.DKG_ROUND_2 -> current.copy(round2Msgs = current.round2Msgs + (self to content.lowercase()))
            else -> current
        }
        store.saveDkg(updated)
    }

    private suspend fun broadcastDkg(session: StoredDkgSession, kind: Kind, content: String) {
        val recipients = session.participants.filterNot { it == pubkeyHex.lowercase() }
        val tags = BridgeFrostProtocol.assembleDkgTags(sessionId = session.id, recipients = recipients)
        sendRumor(session.transport, session.chatRoomId, recipients, kind, tags, content)
    }

    private suspend fun failDkg(session: StoredDkgSession, reason: String) {
        val current = store.getDkg(session.id) ?: session
        if (current.stage == BridgeDkgStage.FAILED || current.stage == BridgeDkgStage.COMPLETE) return
        store.saveDkg(current.copy(stage = BridgeDkgStage.FAILED, failureReason = reason))
        onNotify(
            BridgeFrostNotification(
                type = "dkg_failed",
                profile = profileName,
                sessionId = current.id,
                chatRoomId = current.chatRoomId,
                stage = BridgeDkgStage.FAILED.name,
                summary = reason,
            ),
        )
    }

    // =========================================================================
    // FROST Threshold Signing
    // =========================================================================

    suspend fun proposeFrostSigning(
        transport: BridgeFrostTransportKind,
        chatRoomId: String,
        dkgSessionId: String? = null,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        createdAt: Long = TimeUtils.now(),
    ): StoredFrostSession {
        val key = dkgSessionId?.let { store.getDkg(it) }
            ?: store.findCompletedDkgForRoom(chatRoomId)
            ?: throw IllegalStateException("No completed ChillDKG key for room $chatRoomId")
        require(key.stage == BridgeDkgStage.COMPLETE && key.secretShare != null && key.thresholdPublicKey != null) {
            "DKG session ${key.id} is not complete"
        }
        dkgAuthorizationViolation(key)?.let { violation ->
            throw IllegalStateException("Refusing to propose FROST signing under unauthorized DKG key: $violation")
        }

        val self = selfLower
        val signerId = key.participantIds()[self]
            ?: throw IllegalStateException("Profile $profileName holds no share in DKG ${key.id}")

        val path = BridgeFrostProtocol.MARMOT_ADMIN_GROUP_PATH
        val groupPubKeyHex = BridgeFrostProtocol.deriveSharedKey(key.thresholdPublicKey, path).hex
        val unsignedEvent = BridgeFrostProtocol.unsignedEventOf(
            groupPubKeyHex = groupPubKeyHex,
            kind = kind,
            tags = tags,
            content = content,
            createdAt = createdAt,
        )

        val sessionId = RandomInstance.bytes(32).toHexKey()
        val item = StoredFrostItem(
            eventId = unsignedEvent.id,
            unsignedEventJson = unsignedEvent.toJson(),
            nonceRandom = RandomInstance.bytes(32).toHexKey(),
        )
        val session = StoredFrostSession(
            id = sessionId,
            transport = transport,
            chatRoomId = chatRoomId.lowercase(),
            coordinatorPubkey = self,
            dkgSessionId = key.id,
            threshold = key.threshold,
            participantCount = key.participants.size,
            signerId = signerId,
            derivationPath = path,
            items = listOf(item),
            approved = true,
            stage = BridgeFrostStage.COLLECTING_NONCES,
            proposalSent = false,
            signerSetSent = true,
        )
        // Persist the proposal-pending session (including nonceRandom and unsignedEventJson) BEFORE
        // enqueueing the proposal so a crash after outbox enqueue never leaves peers with an
        // unrecoverable session. Delete it cleanly if outbox backpressure rejects before enqueue.
        store.saveFrost(session)
        try {
            broadcastFrostProposal(session, key)
        } catch (err: BridgeOutboundOutboxFullException) {
            store.deleteFrost(sessionId)
            throw err
        }
        store.saveFrost(session.copy(proposalSent = true))

        advanceFrost(sessionId)
        return store.getFrost(sessionId) ?: session
    }

    private suspend fun broadcastFrostProposal(session: StoredFrostSession, key: StoredDkgSession) {
        val unsignedEvents = session.items.map { item ->
            parseEventQuietlyOrNull(item.unsignedEventJson)
                ?: error("Corrupt unsigned event JSON for ${item.eventId}")
        }
        broadcastFrost(
            session = session,
            key = key,
            kind = BridgeFrostProtocol.FROST_PROPOSAL,
            content = BridgeFrostProtocol.encodeProposal(unsignedEvents),
            includeKey = true,
        )
    }

    suspend fun approveFrostSigning(sessionId: String): StoredFrostSession {
        val existing = store.getFrost(sessionId)
            ?: throw IllegalArgumentException("Unknown FROST signing session: $sessionId")
        if (existing.stage == BridgeFrostStage.COMPLETE || existing.stage == BridgeFrostStage.FAILED) {
            return existing
        }
        require(!existing.declined) { "Session $sessionId was already declined" }
        val key = store.getDkg(existing.dkgSessionId)
            ?: throw IllegalStateException("Missing backing DKG key for FROST session $sessionId")
        frostAuthorizationViolation(existing, key)?.let { violation ->
            throw IllegalStateException("Refusing to approve unauthorized FROST session: $violation")
        }
        val updated = existing.copy(
            approved = true,
            stage = if (existing.stage == BridgeFrostStage.AWAITING_APPROVAL) {
                BridgeFrostStage.COLLECTING_NONCES
            } else {
                existing.stage
            },
        )
        store.saveFrost(updated)
        advanceFrost(sessionId)
        return store.getFrost(sessionId) ?: updated
    }

    suspend fun declineFrostSigning(sessionId: String, reason: String): StoredFrostSession {
        val existing = store.getFrost(sessionId)
            ?: throw IllegalArgumentException("Unknown FROST signing session: $sessionId")
        if (existing.stage == BridgeFrostStage.COMPLETE || existing.stage == BridgeFrostStage.FAILED) {
            return existing
        }
        require(!existing.approved) { "Session $sessionId was already approved" }
        val key = store.getDkg(existing.dkgSessionId)
            ?: throw IllegalStateException("Missing backing DKG key for FROST session $sessionId")
        frostAuthorizationViolation(existing, key)?.let { violation ->
            throw IllegalStateException("Refusing to decline unauthorized FROST session: $violation")
        }
        val cleanReason = reason.ifBlank { "Declined by $profileName" }
        val updated = existing.copy(declined = true, declineReason = cleanReason)
        store.saveFrost(updated)
        advanceFrost(sessionId)
        return store.getFrost(sessionId) ?: updated
    }

    suspend fun handleFrostRumor(
        transport: BridgeFrostTransportKind,
        chatRoomId: String,
        rumor: Event,
    ) {
        val now = nowEpochSecProvider()
        if (!BridgeProfileEngine.isProtocolRumorFresh(rumor, BridgeProfileEngine.SIGNING_EXPIRY_FLOOR_SECONDS, now)) {
            logger.w("Dropping expired or malformed-expiry FROST rumor ${rumor.id.take(8)}…")
            return
        }
        val sessionId = BridgeFrostProtocol.parseFrostSessionId(rumor.tags) ?: return
        val sender = rumor.pubKey.lowercase()
        if (!isAuthorizedPeer(sender)) {
            logger.w("Dropping FROST rumor ${rumor.id.take(8)}… from non-allowlisted sender ${sender.take(8)}…")
            return
        }

        val session = if (rumor.kind == BridgeFrostProtocol.FROST_PROPOSAL) {
            acceptFrostProposal(transport, chatRoomId.lowercase(), rumor, sessionId)
        } else {
            store.getFrost(sessionId)
        }

        if (session == null) {
            if (rumor.kind != BridgeFrostProtocol.FROST_PROPOSAL) {
                val stashed = store.stashPendingFrost(
                    sessionId,
                    StoredPendingRumor(transport, chatRoomId.lowercase(), rumor.toJson()),
                )
                if (!stashed) {
                    logger.w("Dropped pre-proposal FROST rumor ${rumor.id.take(8)}… for $sessionId (stash rejected or cap reached)")
                }
            }
            return
        }
        if (session.stage == BridgeFrostStage.FAILED || session.stage == BridgeFrostStage.COMPLETE) return

        val alive = recordFrostMessage(session, rumor, sender)
        if (!alive) return

        if (rumor.kind == BridgeFrostProtocol.FROST_PROPOSAL) {
            for (pending in store.takePendingFrost(sessionId)) {
                val ev = parseEventQuietlyOrNull(pending.eventJson) ?: continue
                val pendingSender = ev.pubKey.lowercase()
                if (!isAuthorizedPeer(pendingSender)) {
                    logger.w(
                        "Dropping stashed FROST rumor ${ev.id.take(8)}… from revoked/non-allowlisted sender " +
                            "${pendingSender.take(8)}… on replay for session $sessionId",
                    )
                    continue
                }
                val itemNow = nowEpochSecProvider()
                if (!BridgeProfileEngine.isProtocolRumorFresh(
                        ev,
                        BridgeProfileEngine.SIGNING_EXPIRY_FLOOR_SECONDS,
                        itemNow,
                    )
                ) {
                    logger.w("Dropping expired stashed FROST rumor ${ev.id.take(8)}… on replay for session $sessionId")
                    continue
                }
                val current = store.getFrost(sessionId) ?: break
                if (current.stage == BridgeFrostStage.FAILED || current.stage == BridgeFrostStage.COMPLETE) break
                val key = store.getDkg(current.dkgSessionId) ?: break
                frostAuthorizationViolation(current, key)?.let { violation ->
                    logger.w("Halting FROST backlog replay for $sessionId: $violation")
                    return
                }
                recordFrostMessage(current, ev, pendingSender)
            }
        }

        advanceFrost(sessionId)
    }

    private suspend fun acceptFrostProposal(
        transport: BridgeFrostTransportKind,
        chatRoomId: String,
        rumor: Event,
        sessionId: String,
    ): StoredFrostSession? {
        store.getFrost(sessionId)?.let { existing ->
            val key = store.getDkg(existing.dkgSessionId)
            val violation = if (key == null) {
                "Missing backing DKG session ${existing.dkgSessionId.take(8)}…"
            } else {
                frostAuthorizationViolation(existing, key)
            }
            if (violation != null) {
                logger.w("Refusing FROST re-proposal for unauthorized session $sessionId: $violation")
                return null
            }
            // Immutable items invariant: never let a re-proposed session swap unsigned events under an existing nonce!
            val proposed = BridgeFrostProtocol.decodeProposal(rumor.content)
            if (proposed != null && proposed.map { it.id } != existing.items.map { it.eventId }) {
                logger.w("Refusing tampered re-proposal for FROST session $sessionId")
            }
            return existing
        }

        val dkgSessionId = BridgeFrostProtocol.parseFrostKey(rumor.tags) ?: return null
        val key = store.getDkg(dkgSessionId)
        if (key == null || key.stage != BridgeDkgStage.COMPLETE || key.secretShare == null || key.thresholdPublicKey == null) {
            logger.w("Dropping FROST proposal $sessionId: unknown or incomplete key $dkgSessionId")
            return null
        }
        dkgAuthorizationViolation(key)?.let { violation ->
            logger.w("Dropping FROST proposal $sessionId: $violation")
            return null
        }

        val sender = rumor.pubKey.lowercase()
        val participantIds = key.participantIds()
        if (sender !in participantIds || !isAuthorizedPeer(sender)) {
            logger.w("Dropping FROST proposal $sessionId from unauthorized/non-participant ${sender.take(8)}…")
            return null
        }
        val selfSignerId = participantIds[selfLower] ?: return null

        val generation = BridgeFrostProtocol.parseFrostGeneration(rumor.tags)
        if (generation != 0) {
            logger.w("Dropping FROST proposal $sessionId for unsupported share generation $generation")
            return null
        }

        val proposed = BridgeFrostProtocol.decodeProposal(rumor.content) ?: return null
        if (proposed.isEmpty() || proposed.size > BridgeFrostProtocol.MAX_BATCH_SIZE) return null

        val path = BridgeFrostProtocol.MARMOT_ADMIN_GROUP_PATH
        val groupPubKeyHex = BridgeFrostProtocol.deriveSharedKey(key.thresholdPublicKey, path).hex
        val rebuiltEvents = proposed.map { ev ->
            BridgeFrostProtocol.unsignedEventOf(
                groupPubKeyHex = groupPubKeyHex,
                kind = ev.kind,
                tags = ev.tags,
                content = ev.content,
                createdAt = ev.createdAt,
            )
        }
        rebuiltEvents.forEachIndexed { idx, rebuilt ->
            if (rebuilt.id != proposed[idx].id || !proposed[idx].pubKey.equals(groupPubKeyHex, ignoreCase = true)) {
                logger.w("Dropping FROST proposal $sessionId: event #$idx hash/pubkey mismatch")
                return null
            }
        }

        val hasCompletedKeyState = store.allFrost().any { existing ->
            existing.dkgSessionId == key.id &&
                existing.stage == BridgeFrostStage.COMPLETE &&
                existing.items.any { item ->
                    parseEventQuietlyOrNull(item.unsignedEventJson)?.kind == BridgeFrostProtocol.GROUP_KEY_STATE_KIND
                }
        }
        val autoVouched = !hasCompletedKeyState &&
            key.derivedRoomId != null &&
            BridgeFrostProtocol.isSelfVerifiedGroupKeyState(
                events = rebuiltEvents,
                dkgSessionId = key.id,
                thresholdPublicKeyHex = key.thresholdPublicKey,
                derivedRoomIdHex = key.derivedRoomId,
            )

        val items = rebuiltEvents.map { ev ->
            StoredFrostItem(
                eventId = ev.id,
                unsignedEventJson = ev.toJson(),
                nonceRandom = RandomInstance.bytes(32).toHexKey(),
            )
        }
        val session = StoredFrostSession(
            id = sessionId,
            transport = transport,
            chatRoomId = chatRoomId,
            coordinatorPubkey = sender,
            dkgSessionId = key.id,
            threshold = key.threshold,
            participantCount = key.participants.size,
            signerId = selfSignerId,
            derivationPath = path,
            items = items,
            approved = autoVouched,
            stage = if (autoVouched) BridgeFrostStage.COLLECTING_NONCES else BridgeFrostStage.AWAITING_APPROVAL,
        )
        store.saveFrost(session)
        if (!autoVouched) {
            onNotify(
                BridgeFrostNotification(
                    type = "frost_proposal",
                    profile = profileName,
                    sessionId = sessionId,
                    chatRoomId = chatRoomId,
                    stage = session.stage.name,
                    summary = "FROST signing proposal (${items.size} event(s)) from ${sender.take(8)}… awaiting approval",
                    eventsJson = items.map { it.unsignedEventJson },
                ),
            )
        }
        return session
    }

    private suspend fun recordFrostMessage(
        session: StoredFrostSession,
        rumor: Event,
        sender: HexKey,
    ): Boolean {
        val current = store.getFrost(session.id) ?: return false
        val key = store.getDkg(current.dkgSessionId) ?: return false
        if (!isAuthorizedPeer(sender)) {
            logger.w("Refusing to record FROST rumor ${rumor.id.take(8)}… from non-allowlisted sender ${sender.take(8)}…")
            return false
        }
        frostAuthorizationViolation(current, key)?.let { violation ->
            logger.w("Refusing to record FROST rumor ${rumor.id.take(8)}… for unauthorized session ${current.id.take(8)}…: $violation")
            return false
        }
        val participants = key.participantIds().keys
        if (sender !in participants) return true

        when (rumor.kind) {
            BridgeFrostProtocol.FROST_PROPOSAL -> Unit

            BridgeFrostProtocol.FROST_NONCE -> {
                if (sender !in current.nonces) {
                    store.saveFrost(current.copy(nonces = current.nonces + (sender to rumor.content.lowercase())))
                }
            }

            BridgeFrostProtocol.FROST_SIGNER_SET -> {
                if (sender != current.coordinatorPubkey) return true
                // Write-once security gate: never accept a second SIGNER_SET!
                if (current.signerIds != null) return true
                val signerIds = BridgeFrostProtocol.parseFrostSignerIds(rumor.tags) ?: return true
                if (signerIds.size != current.threshold) return true
                val aggregated = BridgeFrostProtocol.splitPayload(rumor.content, current.items.size) ?: return true
                val updatedItems = current.items.mapIndexed { idx, item ->
                    item.copy(aggregatedNonce = aggregated[idx].lowercase())
                }
                store.saveFrost(current.copy(signerIds = signerIds, items = updatedItems))
            }

            BridgeFrostProtocol.FROST_PARTIAL_SIGNATURE -> {
                if (sender !in current.partials) {
                    store.saveFrost(current.copy(partials = current.partials + (sender to rumor.content.lowercase())))
                }
            }

            BridgeFrostProtocol.FROST_SIGNATURE -> {
                if (sender != current.coordinatorPubkey) return true
                if (current.items.all { it.signature != null }) return true
                val sigs = BridgeFrostProtocol.splitPayload(rumor.content, current.items.size) ?: return true
                val updatedItems = current.items.mapIndexed { idx, item ->
                    item.copy(signature = sigs[idx].lowercase())
                }
                store.saveFrost(current.copy(items = updatedItems))
            }

            BridgeFrostProtocol.FROST_FAILURE -> {
                failFrost(current, "Abandoned by ${sender.take(8)}: ${rumor.content}")
                return false
            }

            BridgeFrostProtocol.FROST_DECLINE -> {
                val updatedDeclines = current.declines + (sender to rumor.content)
                store.saveFrost(current.copy(declines = updatedDeclines))
                if (updatedDeclines.size >= current.declinesThatAbandon()) {
                    failFrost(
                        current.copy(declines = updatedDeclines),
                        "Abandoned: ${updatedDeclines.size} of ${current.participantCount} members declined (threshold ${current.threshold})",
                    )
                    return false
                }
            }
        }
        return true
    }

    private suspend fun advanceFrost(sessionId: String) {
        var session = store.getFrost(sessionId) ?: return
        if (session.stage == BridgeFrostStage.COMPLETE || session.stage == BridgeFrostStage.FAILED) return

        val key = store.getDkg(session.dkgSessionId) ?: return
        frostAuthorizationViolation(session, key)?.let { violation ->
            logger.w("Refusing to advance FROST ${session.id.take(8)}…: $violation")
            return
        }
        val thresholdPublicKey = key.thresholdPublicKey ?: return
        val secretShareHex = key.secretShare ?: return

        val self = selfLower
        val isCoordinator = session.coordinatorPubkey == self

        try {
            if (isCoordinator && !session.proposalSent) {
                broadcastFrostProposal(session, key)
                session = session.copy(proposalSent = true)
                store.saveFrost(session)
            }

            if (session.items.all { it.signature != null }) {
                completeFrost(session)
                return
            }

            if (!session.approved) {
                if (session.declined && self !in session.declines) {
                    val reason = session.declineReason ?: "Declined"
                    broadcastFrost(session, key, BridgeFrostProtocol.FROST_DECLINE, reason)
                    val updated = session.copy(declines = session.declines + (self to reason))
                    store.saveFrost(updated)
                    if (updated.declines.size >= updated.declinesThatAbandon()) {
                        failFrost(
                            updated,
                            "Abandoned: ${updated.declines.size} of ${updated.participantCount} members declined (threshold ${updated.threshold})",
                        )
                    }
                }
                return
            }

            val secretShare = PrivateKey(ByteVector32(secretShareHex))
            val publicShares = key.publicShares.map { PublicKey(ByteVector(it.hexToByteArray())) }
            val derived = BridgeFrostProtocol.deriveSharedKey(thresholdPublicKey, session.derivationPath)
            val tweakCache = derived.cache
            val messages = session.items.map { ByteVector(it.eventId.hexToByteArray()) }

            val nonces by lazy {
                session.items.mapIndexed { idx, item ->
                    SecretNonce.generate(
                        sessionRandom = ByteVector32(item.nonceRandom),
                        secretShare = secretShare,
                        publicShare = publicShares.getOrNull(session.signerId),
                        tweakedThresholdPublicKey = tweakCache.tweakedPublicKey,
                        message = messages[idx],
                        extraInput = null,
                    )
                }
            }

            if (self !in session.nonces) {
                val noncePayload = BridgeFrostProtocol.joinPayload(
                    nonces.map { (_, pubNonce) -> pubNonce.data.toByteArray().toHexKey() },
                )
                broadcastFrost(session, key, BridgeFrostProtocol.FROST_NONCE, noncePayload)
                session = session.copy(nonces = session.nonces + (self to noncePayload))
                store.saveFrost(session)
            }

            if (isCoordinator) {
                if (session.signerIds == null) {
                    val offered = orderedFrostNonces(session, key) ?: return
                    val chosen = offered.take(session.threshold)
                    val chosenIds = chosen.map { it.first }
                    val aggregated = session.items.indices.map { idx ->
                        IndividualNonce.aggregate(chosen.map { it.second[idx] })
                            .orThrow("aggregating nonces")
                            .toByteArray()
                            .toHexKey()
                    }
                    val updatedItems = session.items.mapIndexed { idx, item ->
                        item.copy(aggregatedNonce = aggregated[idx])
                    }
                    // Persist the write-once signer set and aggregated nonces BEFORE any possible
                    // broadcast/enqueue so a crash followed by a late lower-ID nonce can never fork
                    // the chosen signer set.
                    session = session.copy(
                        signerIds = chosenIds,
                        items = updatedItems,
                        signerSetSent = false,
                    )
                    store.saveFrost(session)
                }
                if (!session.signerSetSent) {
                    val persistedSignerIds = session.signerIds ?: return
                    val persistedAggregated = session.items.map { it.aggregatedNonce ?: return }
                    broadcastFrost(
                        session = session,
                        key = key,
                        kind = BridgeFrostProtocol.FROST_SIGNER_SET,
                        content = BridgeFrostProtocol.joinPayload(persistedAggregated),
                        signerIds = persistedSignerIds,
                    )
                    session = session.copy(signerSetSent = true)
                    store.saveFrost(session)
                }
            }

            val signerIds = session.signerIds ?: return
            if (session.stage.ordinal < BridgeFrostStage.COLLECTING_PARTIALS.ordinal) {
                session = session.copy(stage = BridgeFrostStage.COLLECTING_PARTIALS)
                store.saveFrost(session)
            }

            val isChosenSigner = session.signerId in signerIds
            val needPartial = isChosenSigner && self !in session.partials
            val needAggregate = isCoordinator && !session.items.all { it.signature != null }
            if (!needPartial && !needAggregate) {
                if (session.items.all { it.signature != null }) completeFrost(session)
                return
            }

            val signingSessions = session.items.mapIndexed { idx, item ->
                val aggHex = item.aggregatedNonce ?: return
                Session.create(
                    aggregatedNonce = AggregatedNonce(aggHex.hexToByteArray()),
                    signerIds = signerIds.map { it.toUInt() },
                    signerPublicShares = signerIds.mapNotNull { publicShares.getOrNull(it) }
                        .takeIf { it.size == signerIds.size },
                    nParticipants = session.participantCount,
                    threshold = session.threshold,
                    tweakCache = tweakCache,
                    message = messages[idx],
                )
            }

            if (needPartial) {
                val partialsHex = signingSessions.mapIndexed { idx, frostSession ->
                    frostSession
                        .sign(nonces[idx].first, secretShare, session.signerId.toUInt())
                        .orThrow("signing")
                        .toByteArray()
                        .toHexKey()
                }
                val payload = BridgeFrostProtocol.joinPayload(partialsHex)
                broadcastFrost(session, key, BridgeFrostProtocol.FROST_PARTIAL_SIGNATURE, payload)
                session = session.copy(partials = session.partials + (self to payload))
                store.saveFrost(session)
            }

            if (needAggregate) {
                val partials = orderedFrostPartials(session, key, signerIds) ?: return
                val signatures = signingSessions.mapIndexed { idx, frostSession ->
                    frostSession
                        .aggregateSigs(partials.map { ByteVector32(it[idx]) })
                        .orThrow("aggregating partial signatures")
                        .toByteArray()
                        .toHexKey()
                }
                val updatedItems = session.items.mapIndexed { idx, item ->
                    item.copy(signature = signatures[idx])
                }
                broadcastFrost(
                    session = session,
                    key = key,
                    kind = BridgeFrostProtocol.FROST_SIGNATURE,
                    content = BridgeFrostProtocol.joinPayload(signatures),
                )
                session = session.copy(items = updatedItems)
                store.saveFrost(session)
            }

            if (session.items.all { it.signature != null }) {
                completeFrost(session)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: BridgeOutboundOutboxFullException) {
            logger.w("Deferring FROST signing $sessionId advancement due to protocol outbox backpressure: ${err.message}")
            return
        } catch (err: Exception) {
            logger.e("FROST signing $sessionId failed: ${err.message}", err)
            val reason = err.message ?: err::class.simpleName ?: "FROST signing failed"
            failFrost(session, reason)
            runCatching { broadcastFrost(session, key, BridgeFrostProtocol.FROST_FAILURE, reason) }
        }
    }

    private fun orderedFrostNonces(
        session: StoredFrostSession,
        key: StoredDkgSession,
    ): List<Pair<Int, List<IndividualNonce>>>? {
        val ids = key.participantIds()
        val valid = session.nonces.mapNotNull { (pubkey, payload) ->
            val signerId = ids[pubkey.lowercase()] ?: return@mapNotNull null
            val parts = BridgeFrostProtocol.splitPayload(payload, session.items.size) ?: return@mapNotNull null
            val parsed = parts.mapNotNull { hex ->
                runCatching { IndividualNonce(ByteVector(hex.hexToByteArray())) }.getOrNull()
            }
            if (parsed.size != session.items.size) return@mapNotNull null
            signerId to parsed
        }.sortedBy { it.first }
        return valid.takeIf { it.size >= session.threshold }
    }

    private fun orderedFrostPartials(
        session: StoredFrostSession,
        key: StoredDkgSession,
        signerIds: List<Int>,
    ): List<List<ByteArray>>? {
        val pubkeyById = key.participantIds().entries.associate { (pub, id) -> id to pub }
        val result = mutableListOf<List<ByteArray>>()
        for (id in signerIds) {
            val pub = pubkeyById[id] ?: return null
            val raw = session.partials[pub] ?: return null
            val parts = BridgeFrostProtocol.splitPayload(raw, session.items.size) ?: return null
            result += parts.map { it.hexToByteArray() }
        }
        return result
    }

    private suspend fun completeFrost(session: StoredFrostSession) {
        val signedEvents = session.items.map { item ->
            val sigHex = item.signature ?: error("Missing signature on item ${item.eventId}")
            val unsigned = parseEventQuietlyOrNull(item.unsignedEventJson)
                ?: error("Corrupt unsigned event JSON for ${item.eventId}")
            val verified = Nip01Crypto.verify(
                signature = sigHex.hexToByteArray(),
                hash = unsigned.id.hexToByteArray(),
                pubKey = unsigned.pubKey.hexToByteArray(),
            )
            check(verified) { "Aggregated BIP-340 signature failed verification for ${unsigned.id}" }
            Event(
                id = unsigned.id,
                pubKey = unsigned.pubKey,
                createdAt = unsigned.createdAt,
                kind = unsigned.kind,
                tags = unsigned.tags,
                content = unsigned.content,
                sig = sigHex,
            )
        }

        // Enqueue ALL verified public events atomically BEFORE marking stage = COMPLETE so protocol
        // outbox backpressure leaves the session resumable rather than stranding kind:31980 events.
        if (session.coordinatorPubkey == pubkeyHex.lowercase()) {
            val publicEvents = signedEvents.filter { it.kind in BridgeFrostProtocol.PUBLIC_PUBLISH_KINDS }
            if (publicEvents.isNotEmpty()) {
                logger.i(
                    "Enqueueing ${publicEvents.size} verified FROST public event(s) for session ${session.id}",
                )
                publishFrostSignedEvents(session.id, publicEvents)
            }
        }

        val completed = session.copy(
            stage = BridgeFrostStage.COMPLETE,
            signedEventsJson = signedEvents.map { it.toJson() },
        )
        store.saveFrost(completed)
        logger.i("Completed FROST signing ${completed.id} (${signedEvents.size} verified event(s))")
        onNotify(
            BridgeFrostNotification(
                type = "frost_signed",
                profile = profileName,
                sessionId = completed.id,
                chatRoomId = completed.chatRoomId,
                stage = completed.stage.name,
                summary = "Signed ${signedEvents.size} group event(s) with verified BIP-340 threshold signature",
                eventsJson = completed.signedEventsJson,
            ),
        )
    }

    private suspend fun broadcastFrost(
        session: StoredFrostSession,
        key: StoredDkgSession,
        kind: Kind,
        content: String,
        includeKey: Boolean = false,
        signerIds: List<Int>? = null,
    ) {
        val recipients = if (session.transport == BridgeFrostTransportKind.NIP17) {
            key.participants.filterNot { it == pubkeyHex.lowercase() }
        } else {
            emptyList()
        }
        val tags = BridgeFrostProtocol.assembleFrostTags(
            sessionId = session.id,
            recipients = recipients,
            dkgSessionId = if (includeKey) session.dkgSessionId else null,
            signerIds = signerIds,
        )
        sendRumor(session.transport, session.chatRoomId, recipients, kind, tags, content)
    }

    private suspend fun failFrost(session: StoredFrostSession, reason: String) {
        val current = store.getFrost(session.id) ?: session
        if (current.stage == BridgeFrostStage.FAILED || current.stage == BridgeFrostStage.COMPLETE) return
        store.saveFrost(current.copy(stage = BridgeFrostStage.FAILED, failureReason = reason))
        onNotify(
            BridgeFrostNotification(
                type = "frost_failed",
                profile = profileName,
                sessionId = current.id,
                chatRoomId = current.chatRoomId,
                stage = BridgeFrostStage.FAILED.name,
                summary = reason,
            ),
        )
    }

    private fun ChilldkgFault.raiseIfFaulty(step: String) {
        if (isOk) return
        val culprit = participantIndex?.let { " (participant $it)" } ?: ""
        throw IllegalStateException("ChillDKG $step failed (code=$code)$culprit")
    }

    private fun <T> Either<Throwable, T>.orThrow(step: String): T = when (this) {
        is Either.Right -> value
        is Either.Left -> throw IllegalStateException("FROST $step failed: ${value.message}", value)
    }
}
