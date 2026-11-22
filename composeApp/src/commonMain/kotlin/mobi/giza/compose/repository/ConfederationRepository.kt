package mobi.giza.compose.repository

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.time.Instant
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationCeremonyMessage
import mobi.giza.compose.database.model.ConfederationEvent
import mobi.giza.compose.database.model.ConfederationSigningAttempt
import mobi.giza.compose.database.model.ConfederationSigningMessage
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder
import mobi.giza.compose.database.model.FrostSigningSession
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.managers.ConfederationManager
import mobi.giza.compose.nostr.confederation.ConfederationStatus
import mobi.giza.compose.nostr.confederation.ConfederationProfileChangeStatus

/**
 * The confederation's events on this device, for the relay layer and the screens
 * (docs/confederation.md).
 */
interface ConfederationRepository {
    /** Files [event] if it is a confederation's charter its author signed: the one confederation event heard on relays. Whether it was new. */
    suspend fun record(event: Event): Boolean

    /** Charters this device's confederation signing proposed and still owes to relays. */
    fun observeUnpublished(): Flow<List<ConfederationEvent>>

    suspend fun markPublished(eventId: HexKey, at: Instant)

    /** Every proposal naming the group [groupPublicKey], newest first, with where each stands. */
    fun observeStatusesNaming(groupPublicKey: HexKey): Flow<List<ConfederationStatus>>

    /** Where [proposalId] stands, as it changes. Null while this device does not hold it. */
    fun observeStatus(proposalId: HexKey): Flow<ConfederationStatus?>

    /** Whether [userPublicKey] is one of [chatRoomId]'s current admins, and so may propose its statements. */
    suspend fun isAdmin(chatRoomId: String, userPublicKey: HexKey): Boolean

    /** Whether this device has heard [groupPublicKey] announce an inbox: a signed 10044 (docs/confederation-without-coordinator.md, D5). */
    suspend fun hasInbox(groupPublicKey: HexKey): Boolean

    /** Whether [userPublicKey] holds the inbox key [chatRoomId] has announced: what its statements are sealed from. */
    suspend fun holdsAnnouncedInbox(chatRoomId: String, userPublicKey: HexKey): Boolean

    /** What an acceptance by [chatRoomId] would disclose, read as its signers will read it. Null when it could not take part. */
    suspend fun disclosure(chatRoomId: String): ConfederationManager.Disclosure?

    /** How a line or a screen names a group. */
    suspend fun nameOf(groupPublicKey: HexKey, inRoom: String? = null): String

    suspend fun proposeConfederation(
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        invitees: List<HexKey>,
        threshold: Int,
        name: String,
        expiresAt: Long,
    ): FrostSigningSession

    suspend fun proposeAcceptance(localChatRoom: LocalChatRoom, userPublicKey: HexKey, proposalId: HexKey): FrostSigningSession

    suspend fun proposeRejection(localChatRoom: LocalChatRoom, userPublicKey: HexKey, proposalId: HexKey, reason: String): FrostSigningSession

    suspend fun proposeWithdrawal(localChatRoom: LocalChatRoom, userPublicKey: HexKey, proposalId: HexKey): FrostSigningSession

    /** What every admin's device can say once every group has accepted (docs/confederation-without-coordinator.md, D7). */
    suspend fun outcome(proposalId: HexKey): ConfederationManager.Outcome?

    /** A signing session this room has open over an answer to [proposalId], if any: one at a time. */
    fun observePendingAnswer(chatRoomId: String, proposalId: HexKey): Flow<FrostSigningSession?>

    /** The key ceremony this device holds for [proposalId], as it changes. docs/confederation.md, Phase 11. */
    fun observeCeremony(proposalId: HexKey): Flow<ConfederationCeremony?>

    fun observeCeremonyMessages(sessionId: String): Flow<List<ConfederationCeremonyMessage>>

    /** The roster's plan a ceremony runs over, or null if its basis no longer reads. */
    fun ceremonyPlan(ceremony: ConfederationCeremony): ConfederationRosterBuilder.Plan?

    /**
     * Joins the key ceremony for [proposalId], once every group has accepted: what every admin of
     * every group is offered, nobody opening it first. After a failed attempt it joins the next
     * (docs/confederation-without-coordinator.md, D8 and D10).
     */
    suspend fun joinCeremony(proposalId: HexKey): ConfederationCeremony

    /**
     * The roster this identity would join [proposalId]'s ceremony over, or null when it cannot join
     * from here: the same checks [joinCeremony] makes, run without making anything.
     */
    suspend fun joinablePlan(proposalId: HexKey): ConfederationRosterBuilder.Plan?

    suspend fun abandonCeremony(sessionId: String)

    /** One attempt by a confederation to sign an event, as it changes. docs/confederation.md, Phase 14. */
    fun observeSigningAttempt(attemptId: String): Flow<ConfederationSigningAttempt?>

    fun observeSigningMessages(attemptId: String): Flow<List<ConfederationSigningMessage>>

    /** The roster's plan for the confederation whose room [confederationId] is, if this device holds it. */
    suspend fun confederationPlan(confederationId: HexKey): ConfederationRosterBuilder.Plan?

    suspend fun approveSigning(attemptId: String)

    suspend fun declineSigning(attemptId: String)

    /** The confederations [groupPublicKey] is part of, on this device. docs/confederation.md, Phase 12. */
    fun observeConfederationsOf(groupPublicKey: HexKey): Flow<List<Confederation>>

    /**
     * Every change to [confederationId]'s profile this device holds, newest first, with where each
     * stands, as it changes. docs/confederation-profile.md, D4.
     */
    fun observeProfileChanges(confederationId: HexKey): Flow<List<ConfederationProfileChangeStatus>> = flowOf(emptyList())

    /** One change to a confederation's profile, as it changes; null while this device does not hold it. */
    fun observeProfileChange(changeId: HexKey): Flow<ConfederationProfileChangeStatus?> = flowOf(null)

    companion object {
        /** Holds nothing and proposes nothing: for screens and tests with no confederation behind them. */
        val NO_OP_CONFEDERATION_REPOSITORY: ConfederationRepository = object : ConfederationRepository {
            override suspend fun record(event: Event): Boolean = false
            override fun observeUnpublished(): Flow<List<ConfederationEvent>> = flowOf(emptyList())
            override suspend fun markPublished(eventId: HexKey, at: Instant) = Unit
            override fun observeStatusesNaming(groupPublicKey: HexKey): Flow<List<ConfederationStatus>> = flowOf(emptyList())
            override fun observeStatus(proposalId: HexKey): Flow<ConfederationStatus?> = flowOf(null)
            override suspend fun isAdmin(chatRoomId: String, userPublicKey: HexKey): Boolean = false
            override suspend fun hasInbox(groupPublicKey: HexKey): Boolean = false
            override suspend fun holdsAnnouncedInbox(chatRoomId: String, userPublicKey: HexKey): Boolean = false
            override suspend fun disclosure(chatRoomId: String): ConfederationManager.Disclosure? = null
            override suspend fun nameOf(groupPublicKey: HexKey, inRoom: String?): String = groupPublicKey.take(8)
            override suspend fun proposeConfederation(
                localChatRoom: LocalChatRoom,
                userPublicKey: HexKey,
                invitees: List<HexKey>,
                threshold: Int,
                name: String,
                expiresAt: Long,
            ): FrostSigningSession = throw UnsupportedOperationException("No confederation here")
            override suspend fun proposeAcceptance(localChatRoom: LocalChatRoom, userPublicKey: HexKey, proposalId: HexKey): FrostSigningSession =
                throw UnsupportedOperationException("No confederation here")
            override suspend fun proposeRejection(localChatRoom: LocalChatRoom, userPublicKey: HexKey, proposalId: HexKey, reason: String): FrostSigningSession =
                throw UnsupportedOperationException("No confederation here")
            override suspend fun proposeWithdrawal(localChatRoom: LocalChatRoom, userPublicKey: HexKey, proposalId: HexKey): FrostSigningSession =
                throw UnsupportedOperationException("No confederation here")
            override fun observePendingAnswer(chatRoomId: String, proposalId: HexKey): Flow<FrostSigningSession?> = flowOf(null)
            override suspend fun outcome(proposalId: HexKey): ConfederationManager.Outcome? = null
            override fun observeCeremony(proposalId: HexKey): Flow<ConfederationCeremony?> = flowOf(null)
            override fun observeCeremonyMessages(sessionId: String): Flow<List<ConfederationCeremonyMessage>> = flowOf(emptyList())
            override fun ceremonyPlan(ceremony: ConfederationCeremony): ConfederationRosterBuilder.Plan? = null
            override suspend fun joinCeremony(proposalId: HexKey): ConfederationCeremony =
                throw UnsupportedOperationException("No confederation here")
            override suspend fun joinablePlan(proposalId: HexKey): ConfederationRosterBuilder.Plan? = null
            override suspend fun abandonCeremony(sessionId: String) = Unit
            override fun observeConfederationsOf(groupPublicKey: HexKey): Flow<List<Confederation>> = flowOf(emptyList())
            override fun observeSigningAttempt(attemptId: String): Flow<ConfederationSigningAttempt?> = flowOf(null)
            override fun observeSigningMessages(attemptId: String): Flow<List<ConfederationSigningMessage>> = flowOf(emptyList())
            override suspend fun confederationPlan(confederationId: HexKey): ConfederationRosterBuilder.Plan? = null
            override suspend fun approveSigning(attemptId: String) = Unit
            override suspend fun declineSigning(attemptId: String) = Unit
        }
    }
}
