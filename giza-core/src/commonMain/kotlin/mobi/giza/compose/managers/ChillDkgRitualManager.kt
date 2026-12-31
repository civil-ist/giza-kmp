package mobi.giza.compose.managers

import com.vitorpamplona.marmot.mip01Groups.MlsCiphersuite
import mobi.giza.compose.nostr.MessageTime
import mobi.giza.compose.database.repository.DisappearingSettingsStore
import mobi.giza.compose.database.model.isGuardedSubgroup

import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.tags.people.PTag
import com.vitorpamplona.quartz.nip01Core.tags.people.taggedUsers
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.ByteVector64
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.dkg.chill.ChillDKG
import fr.acinq.secp256k1.ChilldkgFault
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.DkgParticipantMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GiftWrapPayload
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.KeyOrigin
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.KeyPackageByIdSync
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.nostr.SignInSync
import mobi.giza.compose.nostr.dkg.DkgRitualEvents
import mobi.giza.compose.nostr.dkg.tags.DkgKeyPackageTag

/**
 * Runs a ChillDKG ritual in a group's room, on whichever transport that room has.
 *
 * The participant set is who the proposal p-tags, the member who opens the ritual
 * is the coordinator, and every protocol message travels on the kinds in
 * [DkgRitualEvents] — as a gift-wrapped rumor in a NIP-17 room and as an MLS
 * application message in a Marmot one, which are the two pipelines chat messages
 * already use, so there is no second transport to operate.
 *
 * ### Two transports, because a subgroup's ceremony is held by its parent
 *
 * A group's own ceremony runs in the NIP-17 room its members share: there is no
 * MLS tree yet, and cannot be, since the room the key will make is derived from
 * the key the ceremony is about to produce.
 *
 * A *subgroup's* ceremony runs in the **parent's** Marmot room. The parent
 * already exists, already holds exactly the people a subgroup can be drawn from,
 * and already signs the child's birth certificate there — so the alternative was
 * a sibling NIP-17 room whose id was an aggregate of the child's admins, which
 * meant one admin set could hold one subgroup ever. [broadcast] is the only place
 * that knows the difference; everything above it is the same protocol either way.
 *
 * The p-tags stay on **both**, unlike `FrostSigningManager`'s. There they are an
 * address list and a Marmot message needs none; here the p-tag set *is* the
 * participant set every device derives `n` from, and in the parent's room that is
 * a subset of who can read the message. Inside MLS encryption, naming them leaks
 * nothing.
 *
 * The coordinator is a participant too. ChillDKG treats the coordinator as
 * untrusted (it relays but cannot learn secrets or bias the key), so opening
 * the ritual buys it no authority here — only the job of aggregating. That is
 * why any member may open one: there is nothing to gain by being the one who
 * does.
 *
 * ### Why this is driven by arriving messages
 *
 * Every step is a pure function of inputs this device has already stored, so
 * there is no long-lived in-memory session to lose. Each inbound message is
 * persisted and then the ritual is asked whether it can move; if the app dies
 * mid-round it picks up exactly where it left off on the next message.
 *
 * [advance] therefore decides what to do from what is *stored* — "is my round-1
 * message out yet?" — and never from how far [DkgSession.stage] says the ritual
 * got. The stage is a label for the UI. Gating the work on it would mean a
 * device killed between "record the stage" and "publish the message" never
 * publishes at all, and a DKG stalls for everyone when one member stalls.
 */
object ChillDkgRitualManager {
    private const val TAG = "ChillDkgRitualManager"

    private val logger = Logger.withTag(TAG)

    internal var beforeCompleteCommitForTest: (suspend (DkgSession) -> Unit)? = null
    internal var beforeFailCommitForTest: (suspend (DkgSession) -> Unit)? = null
    internal var beforeNonterminalUpdateForTest: (suspend (DkgSession) -> Unit)? = null
    internal var beforePublishOwnForTest: (suspend (DkgSession, Kind) -> Unit)? = null

    /**
     * Domain separator for deriving the ChillDKG host key. The host key must NOT
     * be the nostr identity key: reusing one secret across two protocols means a
     * flaw in either can reach the other. Deriving it from the same seed keeps it
     * recoverable from the wallet backup without being the same key.
     *
     * The `mantra/` prefix has now survived four renames on purpose -- Mantra to
     * Curated, Curated to Curare, Curare to Bennu, and Bennu to Giza, as a fork. It is an
     * input to the hash, so renaming it derives
     * a different host key from the same seed --
     * which loses the outputs of every DKG session already run, since ChillDKG needs
     * the host secret key to recover them. Renaming it is a protocol fork.
     */
    private const val HOST_KEY_DERIVATION_TAG = "mantra/chilldkg/host-key/v1"

    /**
     * Smallest group a ritual can run in. A shared key held by one person is
     * just a key, and [Quorum.range] has nothing to offer below two.
     */
    const val MINIMUM_PARTICIPANTS = 2

    /** Why a ceremony a participant walked away from ended, as every device records it. */
    private const val ABANDONED = "Abandoned by a participant"

    /**
     * This device's long-term ChillDKG host secret key.
     *
     * Deterministic in the nostr secret key, so it survives a reinstall from the
     * wallet seed alone — ChillDKG requires the host secret key to recover a
     * session's outputs, and asking a chat user to back up a second secret is a
     * good way to lose keys.
     */
    fun deriveHostSecretKey(nostrPrivateKey: ByteArray): PrivateKey =
        PrivateKey(Crypto.sha256(HOST_KEY_DERIVATION_TAG.encodeToByteArray() + nostrPrivateKey))

    fun deriveHostPublicKey(nostrPrivateKey: ByteArray): PublicKey =
        ChillDKG.hostPublicKey(deriveHostSecretKey(nostrPrivateKey))

    /**
     * The room's members, one entry per person.
     *
     * [LocalChatRoom.localParticipants] is a row list, not a set — `Participant`
     * is keyed on an autogenerated id, so a room can carry the same member
     * twice. The participant count is `n`, which every device has to agree on
     * or ChillDKG rejects the session, so it must be counted over people.
     */
    fun memberPublicKeys(localChatRoom: LocalChatRoom): Set<HexKey> =
        localChatRoom.localParticipants.map { it.participant.participantPublicKey.lowercase() }.toSet()

    private fun Set<HexKey>.normalized(): Set<HexKey> = map { it.lowercase() }.toSet()

    /**
     * Whether a group of this size can hold a shared key at all. Read by the UI
     * so a ritual that could only fail is never offered.
     */
    fun canRunRitual(localChatRoom: LocalChatRoom): Boolean =
        memberPublicKeys(localChatRoom).size >= MINIMUM_PARTICIPANTS

    /**
     * Whether [localChatRoom] is a Marmot room, and so can host a subgroup's
     * ceremony but never one of its own. The same reading [broadcast] makes to
     * pick a transport.
     */
    fun isMarmotRoom(localChatRoom: LocalChatRoom): Boolean =
        localChatRoom.chatRoom.mlsGroupState != null

    /**
     * Everyone a ceremony is being run with — which is not the same question as
     * who is in the room it runs in.
     *
     * A subgroup's ceremony is held in the parent's room over a subset of the
     * parent's members, so the room's roster names people the ceremony has
     * nothing to do with. [DkgSession.participantPublicKeys] is the set the
     * ceremony was opened on, taken from the proposal's p-tags on every device
     * that did not open it.
     *
     * The room is the fallback, and only for rows written before that column
     * existed: every ceremony then ran in a room whose members were exactly its
     * participants, so reading the room gave the same answer.
     */
    fun participantsOf(session: DkgSession, localChatRoom: LocalChatRoom): Set<HexKey> =
        session.participantPublicKeySet()?.normalized() ?: memberPublicKeys(localChatRoom)

    /**
     * Opens a ritual, making this device the coordinator. An ask repeated while the
     * ceremony it opened is still running gets that one back rather than a second:
     * for a group's own, a running one under the same name; for a subgroup's, one
     * over the same admins. A finished ceremony never stands in the way of another
     * -- the same people may make as many groups as they like, and each one is a
     * ceremony of the room rather than the room (docs/nip17-multiple-ceremonies.md).
     *
     * [participantPublicKeys] is who the ceremony is with, and defaults to the
     * room's members -- which is the whole story for a group's own ceremony,
     * where the room *is* the participant set. A subgroup's ceremony runs in the
     * parent's room over a subset of it, so that caller names the set, and this
     * device is added to it either way: opening a ceremony is being in it.
     *
     * [subject] is what the room this ceremony's key derives will be called. A
     * group's own ceremony takes the name of the room it runs in, since the room
     * it makes administers that group; a subgroup's is named by the coordinator,
     * and is carried to the other admins on the proposal because there is no
     * longer a room of its own for them to read it off.
     *
     * Throws when the group or the threshold cannot support one; the UI checks
     * both before offering the button, so reaching either is a bug rather than a
     * user error.
     */
    suspend fun proposeRitual(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray,
        threshold: Int,
        parentChatRoomId: HexKey? = null,
        participantPublicKeys: Set<HexKey>? = null,
        subject: String? = null,
    ): DkgSession {
        val userPublicKey = userPublicKey.lowercase()
        val leadership = DeviceCeremonyLeadership.resolveForDkg(database, userPublicKey)
        check(leadership.isLeader) {
            (leadership as CeremonyLeadership.Passive).passiveMessage()
        }

        // Built the way a receiver rebuilds it from the proposal — the p-tags
        // `broadcast` writes, plus this device — so both sides count the same `n`
        // even if the room's own rows have drifted.
        val members = (participantPublicKeys ?: memberPublicKeys(localChatRoom)).normalized() + userPublicKey

        // The room's own name, which names a group's own ceremony only when it is
        // the room's first: a second group made by the same people lands in the
        // same room, and naming it after the room would make two rooms called
        // `&Ekklesia`. docs/nip17-multiple-ceremonies.md, D2.
        val roomSubject = localChatRoom.chatRoom.subject?.takeIf { it.isNotBlank() }
        val requestedSubject = subject?.takeIf { it.isNotBlank() }

        // An ask repeated is folded into the ceremony it already opened -- a double
        // tap, a retried call, a user back on the creation screen while the first
        // proposal is still out. A second proposal for the same thing is a second
        // participant set for every member to reconcile.
        //
        // What counts as "the same thing" differs by which kind of ceremony this
        // is, because a parent's room hosts every subgroup ceremony the group ever
        // runs, and a NIP-17 room every group its members ever make. A *finished*
        // ceremony is never a reason to refuse either: it is a group that exists,
        // and the same people are entitled to another. A failed one is not running,
        // and is there to be replaced.
        //
        // Checked before the threshold is, because a running ritual makes the
        // requested threshold moot -- it settled that question when it opened.
        val (session, created) = database.withWriteTransaction {
            val running = if (parentChatRoomId == null) {
                // Still running, under the name asked for. A different name is a
                // different group (D1). A row from before `subject` existed is named
                // by its room, which is what it was named by when it opened.
                val asked = (requestedSubject ?: roomSubject)?.let(::sameName)
                database.dkgSessionDao()
                    .getRunningOwnSessionsFor(localChatRoom.chatRoom.id, userPublicKey)
                    .firstOrNull { (it.subject ?: roomSubject)?.let(::sameName) == asked }
            } else {
                // Same parent, same admins -- and still running. A *completed* one is
                // deliberately not a reason to refuse: it means that subgroup was
                // made, and a group is entitled to a second one run by the same
                // people. That was impossible while the ceremony room was derived
                // from the admins, since asking again handed back the first
                // ceremony's key and the "new" subgroup was the old one renamed.
                database.dkgSessionDao().getLatestSubgroupSessionFor(
                    chatRoomId = localChatRoom.chatRoom.id,
                    parentChatRoomId = parentChatRoomId,
                    participantPublicKeys = DkgSession.formatParticipants(members).orEmpty(),
                    userPublicKey = userPublicKey,
                )?.takeIf {
                    it.stage != DkgRitualStage.FAILED && it.stage != DkgRitualStage.COMPLETE
                }
            }

            if (running != null) {
                logger.i(
                    "Room ${localChatRoom.chatRoom.id} is already running ritual " +
                        "${running.id}; not opening another"
                )
                return@withWriteTransaction running to false
            }

            // Everyone in a ceremony has to be able to hear it. In a NIP-17 room a
            // gift wrap is sealed per p-tag so this was true by construction; in a
            // Marmot room a message reaches the MLS tree and nobody else, so a
            // participant outside it is an `n` that can never be met. Checked here
            // because `SubgroupManager.refuseSubgroup` checking it is a screen not
            // drawing something, which is not a guard.
            val room = memberPublicKeys(localChatRoom) + localChatRoom.chatRoom.userPublicKey.lowercase()
            require(room.containsAll(members)) {
                "A ceremony in ${localChatRoom.chatRoom.id} cannot include " +
                    "${(members - room).joinToString { it.take(8) }}, who are not in it"
            }

            // A Marmot room's id is derived from the key it already has, so a ceremony
            // of its own would make a key the room could never answer to. It hosts its
            // subgroups' ceremonies and nothing else. The screens stopped offering one
            // here, and this is what makes that a rule rather than a screen not drawing
            // a button -- see docs/ceremony-creation.md.
            require(parentChatRoomId != null || !isMarmotRoom(localChatRoom)) {
                "${localChatRoom.chatRoom.id} is a Marmot room; it can only host a subgroup's ceremony"
            }

            require(members.size >= MINIMUM_PARTICIPANTS) {
                "A shared key needs at least $MINIMUM_PARTICIPANTS members, this ceremony has ${members.size}"
            }
            require(threshold in Quorum.range(members.size)) {
                "Quorum $threshold is outside ${Quorum.range(members.size)} for ${members.size} members"
            }

            // A subgroup is named by whoever is making it. Falling back to the room
            // there would name a child after its parent, which is the one name it
            // must not have -- the certificate the parent signs is over this string.
            //
            // A group's own ceremony falls back to the room's name only when the room
            // holds no other group: the room keeps its first group's name (D3), so a
            // second group named by it would be the first one's namesake, and the room
            // its key makes would be another `&Ekklesia`. The screens that open one
            // always name it; reaching this without a name is a bug in the caller.
            val holdsAnotherGroup = parentChatRoomId == null && database.dkgSessionDao()
                .getOwnSessionsForChatRoom(localChatRoom.chatRoom.id, userPublicKey)
                .any { it.stage != DkgRitualStage.FAILED }

            require(parentChatRoomId != null || requestedSubject != null || !holdsAnotherGroup) {
                "${localChatRoom.chatRoom.id} already holds a group of its own; another needs a name of its own"
            }

            val ceremonySubject = requestedSubject
                ?: roomSubject?.takeIf { parentChatRoomId == null && !holdsAnotherGroup }

            val sessionId = RandomInstance.bytes(32).toHex()

            val createdSession = DkgSession(
                id = sessionId,
                chatRoomId = localChatRoom.chatRoom.id,
                coordinatorPublicKey = userPublicKey,
                userPublicKey = userPublicKey,
                threshold = threshold,
                // The `n` every other device will derive from this proposal's p-tags,
                // which `broadcast` assembles from exactly this set.
                participantCount = members.size,
                // And the set itself, because the room can no longer be asked: a
                // subgroup's ceremony runs in the parent's room over a subset of it.
                participantPublicKeys = DkgSession.formatParticipants(members),
                subject = ceremonySubject,
                hostPublicKey = deriveHostPublicKey(nostrPrivateKey).value.toHex(),
                // Fresh per session. Persisted because participantStep1/2 are pure in
                // it, which is what makes the whole ritual restart-safe.
                round1Random = RandomInstance.bytes(32).toHex(),
                round2AuxRandom = RandomInstance.bytes(32).toHex(),
                // Opening a ceremony is already the act of agreeing to be in it, so this
                // member is never asked about it: joining is the only approval a
                // ceremony asks for, and this is it.
                hostKeyApprovedAt = Clock.System.now(),
                // What this ceremony is for, if it is for anything in particular. The
                // coordinator's own copy of the claim they are about to put on the
                // proposal -- unverified there and unverified here, and read for
                // nothing but a screen's title and a way back into an unfinished
                // subgroup flow. See `DkgSession.parentChatRoomId`.
                parentChatRoomId = parentChatRoomId
            )
            database.dkgSessionDao().upsert(createdSession)
            announceStarted(database, createdSession, Clock.System.now())

            logger.i("Proposing DKG ritual $sessionId: $threshold-of-${members.size}")

            broadcast(
                database = database,
                localChatRoom = localChatRoom,
                session = createdSession,
                kind = DkgRitualEvents.PROPOSAL,
                content = "",
                includeThreshold = true,
                // Only on the proposal. Every later message belongs to a session the
                // receiver already has both of these on, so repeating them would be
                // bytes per round to say something already settled -- and would give a
                // later message a say in what an opened ceremony is for.
                includeParent = true,
                // What the room this key derives is to be called. For a group's own
                // ceremony that is the NIP-17 room's name, which until this tag
                // existed reached nobody but its creator --
                // `NostrDao.getOrCreateNip17ChatRoom` has always read a subject off
                // the payload that first tells it about a room, and a ritual proposal
                // is routinely that payload. For a subgroup it is the only way the
                // name travels at all, since the child has no room yet and the room
                // this runs in is the parent's.
                subject = ceremonySubject
            )
            createdSession to true
        }

        if (!created) return session

        val pinned = DeviceCeremonyLeadership.pinDkgLeaderIfUnset(database, userPublicKey, session.id)
        check(pinned.isLeader) {
            (pinned as CeremonyLeadership.Passive).passiveMessage()
        }
        publishHostKey(database, localChatRoom, session)

        return session
    }

    /**
     * Whether two group names are the same name, as far as folding a repeated ask
     * goes: bare, and without regard to case. Bare, so a room still stored under an old
     * mark (`&Ekklesia`) is the same name as an ask for `Ekklesia`
     * (docs/group-name-braces.md, D8). Names are not identities, so this decides
     * nothing but whether an ask is a repeat.
     */
    private fun sameName(name: String): String = MarmotGroupName.bare(name).lowercase()

    /**
     * Feeds one inbound ritual message in and advances the ritual as far as it
     * will go. Safe to call twice with the same message: every write is keyed
     * and every step recomputed from stored inputs.
     *
     * [innerEvent] is the rumor as its sender wrote it, whichever transport
     * carried it -- the decrypted gift wrap in a NIP-17 room, the inner event of
     * a kind:445 in a Marmot one. `sig` is empty on both and nothing here reads
     * it: what vouches for the author is the seal or the MLS frame, not a
     * signature on the payload.
     */
    suspend fun processRitualPayload(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray
    ) {
        val sessionId = DkgRitualEvents.parseSessionId(innerEvent.tags)
        if (sessionId == null) {
            logger.w("DKG payload ${innerEvent.id} has no session tag; dropping")
            return
        }

        val session = if (innerEvent.kind == DkgRitualEvents.PROPOSAL) {
            acceptProposal(
                database = database,
                localChatRoom = localChatRoom,
                innerEvent = innerEvent,
                sessionId = sessionId,
                userPublicKey = userPublicKey,
                nostrPrivateKey = nostrPrivateKey
            )
        } else {
            // Not knowing the session is normal: relays hand events back in no
            // particular order -- and gift wraps carry a randomised created_at on
            // top of that -- so a round-1 message routinely lands before the
            // proposal that opens the ritual. The payload is already stored, and
            // [acceptProposal] replays it once the proposal turns up.
            database.dkgSessionDao().getSessionById(sessionId, userPublicKey.lowercase())
        }

        if (session == null) {
            logger.i("No DKG session $sessionId for kind ${innerEvent.kind}; leaving it stored")
            return
        }

        if (session.chatRoomId != localChatRoom.chatRoom.id) {
            logger.w("Ritual $sessionId arrived through ${localChatRoom.chatRoom.id}, not ${session.chatRoomId}; ignoring")
            return
        }

        // A key dealt to the group shares the table, not the ritual: nothing a ritual message
        // says -- a FAILURE above all -- applies to it (docs/group-stored-secrets.md, D1).
        if (session.origin != KeyOrigin.CEREMONY) {
            logger.w("Ritual message kind ${innerEvent.kind} names ${sessionId.take(8)}, which no ceremony made; ignoring")
            return
        }

        if (session.stage == DkgRitualStage.FAILED || session.stage == DkgRitualStage.COMPLETE) {
            logger.i("Ritual $sessionId is terminal; ignoring kind ${innerEvent.kind}")
            return
        }

        if (!record(database, localChatRoom, session, innerEvent)) return

        advance(
            database = database,
            localChatRoom = localChatRoom,
            sessionId = session.id,
            userPublicKey = session.userPublicKey,
            nostrPrivateKey = nostrPrivateKey
        )
    }

    /**
     * Moves every ceremony [userPublicKey] has joined as far as its stored messages
     * allow. Returns how many it looked at.
     *
     * What a tap on "Contribute" used to do. [advance] runs when a message arrives,
     * and until rounds 1 and 2 stopped being asked about, a member's approval was
     * the other thing that ran it. Without one, a ceremony that already holds
     * every message it needs and will be sent no more never moves -- which is
     * exactly where an older build leaves a ceremony it was waiting to be told to
     * contribute to, and where a crash between storing a message and acting on it
     * leaves any ceremony.
     *
     * Safe to run as often as the caller likes: [advance] repeats no work, and a
     * ceremony with nothing to do returns at its first missing input.
     */
    suspend fun resumeRunning(
        database: GizaDatabase,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray
    ): Int {
        val normalizedUser = userPublicKey.lowercase()
        val running = database.dkgSessionDao().getRunningSessionsFor(normalizedUser)

        running.forEach { session ->
            val localChatRoom = database.chatRoomDao().findChatRoomById(session.chatRoomId)
            if (localChatRoom == null) {
                logger.w("Ritual ${session.id} is in ${session.chatRoomId}, which is gone; not resuming it")
                return@forEach
            }

            advance(
                database = database,
                localChatRoom = localChatRoom,
                sessionId = session.id,
                userPublicKey = session.userPublicKey,
                nostrPrivateKey = nostrPrivateKey
            )
        }

        // Passive linked-device observers never set `hostKeyApprovedAt`; sweep unapproved
        // nonterminal sessions on restart so a crash between storing `CERTIFICATE` and running
        // `observePassiveProgress` never strands the ceremony or downstream `ShareRefresh` replay.
        var passiveResumed = 0
        val unapproved = database.dkgSessionDao().getUnapprovedRunningSessionsFor(normalizedUser)
        unapproved.forEach { session ->
            val isPassiveOrForeign =
                !DeviceCeremonyLeadership.resolveForDkg(database, session.userPublicKey, session.id).isLeader ||
                    hasForeignSiblingContribution(database, session)
            if (!isPassiveOrForeign) return@forEach
            val localChatRoom = database.chatRoomDao().findChatRoomById(session.chatRoomId) ?: return@forEach
            observePassiveProgress(
                database = database,
                localChatRoom = localChatRoom,
                session = session,
                nostrPrivateKey = nostrPrivateKey,
            )
            passiveResumed++
        }

        if (running.isNotEmpty() || passiveResumed > 0) {
            logger.i("Resumed ${running.size} running ritual(s) and $passiveResumed passive observer(s)")
        }

        return running.size + passiveResumed
    }

    /**
     * Records a proposal and answers it with this device's host key. Returns the
     * session, whether it was just created or already known.
     */
    private suspend fun acceptProposal(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        innerEvent: Event,
        sessionId: String,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray
    ): DkgSession? {
        val userPublicKey = userPublicKey.lowercase()
        val coordinatorPublicKey = innerEvent.pubKey.lowercase()
        // This profile's row, not the phone's: two profiles in one group are two participants
        // (docs/two-profiles-in-one-group.md, D3), and finding the other's here is what had the
        // second run behind the first one's host key and share.
        database.dkgSessionDao().getSessionById(sessionId, userPublicKey)?.let { return it }

        // The receiving half of `proposeRitual`'s refusal. A build from before it
        // can still put a group's own ceremony on the wire in a Marmot room, and
        // recording it would show every member a ceremony whose key the room can
        // never use -- which is how a second ceremony ended up beside a subgroup's.
        if (isMarmotRoom(localChatRoom) &&
            DkgRitualEvents.parseParentChatRoomId(innerEvent.tags) == null
        ) {
            logger.w(
                "DKG proposal $sessionId names no parent in Marmot room " +
                    "${localChatRoom.chatRoom.id}; dropping"
            )
            return null
        }

        // The participant set is the proposal's own p-tags plus its sender, NOT
        // this device's view of the room. `n` is hashed into the session identity,
        // so two devices that disagree on it cannot complete a ritual together —
        // and local membership is exactly the thing that drifts between devices.
        //
        // In the parent's room it is not even meant to match: a subgroup's
        // ceremony is run by some of the room, and every member outside the set
        // drops the proposal below rather than joining a ceremony they were not
        // picked for.
        val taggedParticipants = innerEvent.tags.taggedUsers().map { it.pubKey.lowercase() }
        if (taggedParticipants.size != taggedParticipants.toSet().size || coordinatorPublicKey in taggedParticipants) {
            logger.w("DKG proposal $sessionId repeats a participant; dropping")
            return null
        }
        val members = taggedParticipants.toSet() + coordinatorPublicKey

        if (userPublicKey !in members) {
            logger.i("DKG proposal $sessionId does not include this device; dropping")
            return null
        }

        if (members.size < MINIMUM_PARTICIPANTS) {
            logger.w("DKG proposal $sessionId has only ${members.size} participant(s); dropping")
            return null
        }

        val threshold = DkgRitualEvents.parseThreshold(innerEvent.tags)
        if (threshold == null) {
            logger.w("DKG proposal $sessionId carries no threshold; dropping")
            return null
        }

        // A ritual is worth joining only at a quorum the group could have agreed
        // to. `t = 1` is a threshold key any single member can sign with, and
        // ChillDKG will happily generate one — the check has to be here.
        if (threshold !in Quorum.range(members.size)) {
            logger.w(
                "DKG proposal $sessionId asks for a $threshold-of-${members.size} key, " +
                    "outside ${Quorum.range(members.size)}; dropping"
            )
            return null
        }

        val session = DkgSession(
            id = sessionId,
            chatRoomId = localChatRoom.chatRoom.id,
            // Whoever opens the ritual coordinates it. ChillDKG gives the
            // coordinator no power over the outcome, so there is nothing here to
            // reserve for a room's creator or its admins — and in the parent's
            // room, where a member who is neither can put a proposal on the wire,
            // that is what keeps this from needing a permission check. The worst
            // such a proposal can do is ask: the birth certificate two steps later
            // needs the parent's own quorum, which is the check that was always
            // going to be the check.
            coordinatorPublicKey = coordinatorPublicKey,
            userPublicKey = userPublicKey,
            threshold = threshold,
            participantCount = members.size,
            // The set the count is of, kept so the room never has to be asked.
            // In the parent's room asking it would answer with the parent's
            // membership, which is every person this ceremony is not with.
            participantPublicKeys = DkgSession.formatParticipants(members),
            // What the room this key derives is to be called, as claimed. Taken
            // as said for the same reason the parent below is: nothing is granted
            // on it, and the certificate the parent's quorum signs is over this
            // name, so an admin who dislikes it declines that.
            subject = DkgRitualEvents.parseSubject(innerEvent.tags),
            // What a Bennu coordinator said the subgroup's wallet is to be, as
            // written: Giza does not join a guarded one (W5), and the join screen
            // says so. docs/giza-wallet-removal.md.
            walletPolicy = DkgRitualEvents.parseWalletPolicy(innerEvent.tags),
            hostPublicKey = deriveHostPublicKey(nostrPrivateKey).value.toHex(),
            round1Random = RandomInstance.bytes(32).toHex(),
            round2AuxRandom = RandomInstance.bytes(32).toHex(),
            // Taken as said, because there is nothing here to check it against and
            // nothing is granted on it. A proposal claiming a parent this member has
            // never heard of, or one they are not in, still opens exactly the
            // ceremony it would have opened without the tag -- the participant set
            // is the p-tags and the threshold is the threshold. What it changes is
            // that the screen can say what the ceremony is for. The parent's own
            // signature turns up two steps later, on the birth certificate.
            parentChatRoomId = DkgRitualEvents.parseParentChatRoomId(innerEvent.tags)
        )
        val isCeremonyLeader = DeviceCeremonyLeadership.pinDkgLeaderIfUnset(database, userPublicKey, sessionId).isLeader
        val (storedSession, inserted) = database.withWriteTransaction {
            database.dkgSessionDao().getSessionById(sessionId, userPublicKey)?.let { return@withWriteTransaction it to false }
            database.dkgSessionDao().upsert(session)
            // The proposal's time, not this device's: it may be hearing of it days late.
            announceStarted(database, session, MessageTime.claimed(innerEvent.createdAt))
            // Deliberately publishes nothing. This used to put the device's host key on
            // the wire, which meant a relay delivering an event was enough to enrol its
            // owner in the group's permanent signing quorum. The session is recorded so
            // the ritual can be shown and stored messages replayed; [advance] sends
            // nothing until [approve] has been called.
            if (isCeremonyLeader) {
                announceApprovalNeeded(database, session, DkgApprovalStep.HOST_KEY)
            }
            session to true
        }
        if (!inserted) return storedSession

        logger.i("Recorded DKG ritual $sessionId ($threshold-of-${members.size}); awaiting approval")

        replayStoredMessages(database, localChatRoom, storedSession)

        return storedSession
    }

    /**
     * Feeds in every message of this ritual that arrived before the proposal did.
     *
     * They were dropped at the time for want of a session to file them under, but
     * the inbound path stores every payload it decrypts before dispatching on
     * kind, so nothing was actually lost — this reads them back out. Without it a
     * ritual whose proposal loses the race to its own round-1 messages waits
     * forever on messages that already arrived.
     *
     * Out of whichever store the room's transport writes to, which has to be the
     * same reading [broadcast] makes: a ceremony in a NIP-17 room has its backlog
     * in the gift-wrap payloads and none at all in the inner events, and looking
     * in the wrong one is a stall with nothing to blame it on.
     */
    private suspend fun replayStoredMessages(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: DkgSession
    ) {
        val kinds = DkgRitualEvents.ALL.toList()

        val received = if (localChatRoom.chatRoom.mlsGroupState != null) {
            database.marmotInnerEventDao()
                .getByChatRoomAndKinds(chatRoomId = session.chatRoomId, kinds = kinds)
                .map { stored ->
                    Event(
                        id = stored.id,
                        pubKey = stored.publicKey,
                        createdAt = stored.createdAt.epochSeconds,
                        kind = stored.kind,
                        tags = stored.tags,
                        content = stored.content,
                        sig = ""
                    )
                }
        } else {
            database.giftWrapPayloadDao()
                .getByChatRoomAndKinds(chatRoomId = session.chatRoomId, kinds = kinds)
                .map { stored ->
                    Event(
                        id = stored.id,
                        pubKey = stored.publicKey,
                        createdAt = stored.createdAt.epochSeconds,
                        kind = stored.kind,
                        tags = stored.tags,
                        content = stored.content,
                        sig = ""
                    )
                }
        }

        val stored = received.filter { payload ->
            payload.kind != DkgRitualEvents.PROPOSAL &&
                DkgRitualEvents.parseSessionId(payload.tags) == session.id
        }

        if (stored.isEmpty()) return

        logger.i("Replaying ${stored.size} stored message(s) for ritual ${session.id}")

        stored.forEach { payload ->
            if (!record(database, localChatRoom, session, payload)) return
        }
    }

    /**
     * Files one ritual message. Returns false when the message ends the ritual,
     * so the caller stops rather than trying to advance a dead session.
     *
     * The session row is re-read for every write: this is called in a loop during
     * a replay, and each caller holding its own stale copy would have them
     * clobber each other's columns.
     */
    private suspend fun record(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: DkgSession,
        innerEvent: Event
    ): Boolean {
        val authorPublicKey = innerEvent.pubKey.lowercase()
        when (innerEvent.kind) {
            DkgRitualEvents.PROPOSAL -> Unit // handled by acceptProposal; host key already published

            DkgRitualEvents.HOST_KEY,
            DkgRitualEvents.ROUND_1,
            DkgRitualEvents.ROUND_2 -> {
                if (authorPublicKey !in participantsOf(session, localChatRoom)) {
                    logger.w(
                        "Ritual ${session.id}: kind ${innerEvent.kind} from ${authorPublicKey.take(8)}, " +
                            "who is not in it; ignoring"
                    )
                    return true
                }

                if (
                    innerEvent.kind == DkgRitualEvents.HOST_KEY &&
                    authorPublicKey == session.userPublicKey.lowercase() &&
                    !innerEvent.content.equals(session.hostPublicKey, ignoreCase = true) &&
                    DeviceCeremonyLeadership.resolveForDkg(database, session.userPublicKey, session.id).isLeader
                ) {
                    logger.w("Ritual ${session.id}: local HOST_KEY does not match this device's pinned host key; ignoring")
                    return true
                }

                val keyPackageTags = if (innerEvent.kind == DkgRitualEvents.HOST_KEY) {
                    innerEvent.tags.filter { it.firstOrNull() == DkgKeyPackageTag.TAG_NAME }
                } else {
                    emptyList()
                }
                val keyPackageEventId = when (keyPackageTags.size) {
                    0 -> null
                    1 -> DkgKeyPackageTag.parse(keyPackageTags.single())?.keyPackageEventId
                    else -> null
                }
                if (keyPackageTags.isNotEmpty() && keyPackageEventId == null) {
                    logger.w("Ritual ${session.id}: HOST_KEY has malformed or duplicate KeyPackage pin(s); ignoring")
                    return true
                }

                // Read before writing so the line goes out once. Relays redeliver,
                // and a replay feeds the whole backlog through here again; the
                // upsert below absorbs that, but a chat row has no key to absorb it
                // with.
                val knownRow = database.dkgSessionDao()
                    .getMessage(session.id, session.userPublicKey, innerEvent.kind, authorPublicKey)

                // Written once, on first arrival. Its `createdAt` is when this
                // device first heard from that member at that step, and the ritual
                // screen dates a stall from the newest of them -- rewriting the row
                // on every redelivery would restart that clock each time a relay
                // repeated itself. A member's message for a step is the same bytes
                // every time it is sent, so keeping the first loses nothing.
                if (knownRow == null) {
                    database.dkgSessionDao().upsert(
                        DkgParticipantMessage(
                            sessionId = session.id,
                            userPublicKey = session.userPublicKey,
                            participantPublicKey = authorPublicKey,
                            kind = innerEvent.kind,
                            payload = innerEvent.content,
                            keyPackageEventId = keyPackageEventId,
                        )
                    )

                    announceStep(database, session, innerEvent.kind, authorPublicKey, MessageTime.claimed(innerEvent.createdAt))
                }

                if (
                    innerEvent.kind == DkgRitualEvents.HOST_KEY &&
                    keyPackageEventId != null &&
                    authorPublicKey != session.userPublicKey.lowercase()
                ) {
                    runCatching {
                        if (database.marmotKeyPackageDao().getMarmotKeyPackageById(keyPackageEventId) == null) {
                            KeyPackageByIdSync.enqueueFetchById(
                                database = database,
                                keyPackageEventId = keyPackageEventId,
                                authorPublicKey = authorPublicKey,
                                ownerPublicKey = session.userPublicKey.lowercase(),
                            )
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        logger.w("Failed to enqueue fetch for ceremony KeyPackage $keyPackageEventId", e)
                    }
                }
            }

            // Both aggregates come from the coordinator and only ever once. Taking
            // them from anyone else lets any member stall the ritual by getting a
            // bogus one in first, since the real one would then be ignored.
            DkgRitualEvents.COORDINATOR_ROUND_1 -> {
                if (!isFromCoordinator(session, innerEvent)) return true

                var stored = false
                update(database, session) { current ->
                    stored = false
                    if (current.coordinatorRound1 == null) {
                        stored = true
                        current.copy(coordinatorRound1 = innerEvent.content)
                    } else {
                        current
                    }
                }

                if (stored) {
                    announceStep(database, session, innerEvent.kind, authorPublicKey, MessageTime.claimed(innerEvent.createdAt))
                }
            }

            DkgRitualEvents.CERTIFICATE -> {
                if (!isFromCoordinator(session, innerEvent)) return true

                var stored = false
                update(database, session) { current ->
                    stored = false
                    if (current.certificate == null) {
                        stored = true
                        current.copy(certificate = innerEvent.content)
                    } else {
                        current
                    }
                }

                if (stored) {
                    announceStep(database, session, innerEvent.kind, authorPublicKey, MessageTime.claimed(innerEvent.createdAt))
                }
            }

            DkgRitualEvents.FAILURE -> {
                // Only somebody in the ceremony can end it. In a parent's room every
                // member can read a subgroup's proposal, and so could name its
                // session -- but a member who was never in it walking away is not
                // the ceremony failing.
                if (authorPublicKey !in participantsOf(session, localChatRoom)) {
                    logger.w(
                        "Ritual ${session.id}: FAILURE from ${authorPublicKey.take(8)}, " +
                            "who is not in it; ignoring"
                    )
                    return true
                }

                fail(
                    database = database,
                    session = session,
                    reason = "Abandoned by ${authorPublicKey.take(8)}: ${innerEvent.content}",
                    culprit = authorPublicKey,
                    at = MessageTime.claimed(innerEvent.createdAt),
                )
                return false
            }
        }

        return true
    }

    private fun isFromCoordinator(session: DkgSession, innerEvent: Event): Boolean {
        if (innerEvent.pubKey.equals(session.coordinatorPublicKey, ignoreCase = true)) return true

        logger.w(
            "Ritual ${session.id}: kind ${innerEvent.kind} from " +
                "${innerEvent.pubKey.take(8)}, who is not the coordinator; ignoring"
        )
        return false
    }

    /**
     * Takes every step the stored messages now allow, in order, stopping at the
     * first one still waiting on somebody.
     *
     * Each step asks whether its output already exists rather than whether the
     * stage says it has run, so re-entering after a crash — or after the same
     * message is delivered twice — repeats no work and skips none.
     */
    private suspend fun advance(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        userPublicKey: HexKey,
        nostrPrivateKey: ByteArray
    ) {
        var session = database.dkgSessionDao().getSessionById(sessionId, userPublicKey)?.takeIf { it.origin == KeyOrigin.CEREMONY } ?: return
        if (session.stage == DkgRitualStage.COMPLETE || session.stage == DkgRitualStage.FAILED) return

        if (hasForeignSiblingContribution(database, session)) {
            observePassiveProgress(database, localChatRoom, session, nostrPrivateKey)
            return
        }
        val committedLocally = isOwnInFlightContribution(database, session)
        val leadership = if (!committedLocally && ownMessage(database, session, DkgRitualEvents.HOST_KEY) == null) {
            // Every pre-HOST_KEY advance/resume path MUST durably persist and re-resolve the
            // session pin (failing closed on storage errors) so a restart after a failed pin write
            // in proposeRitual/handleProposal/approve can never publish HOST_KEY unpinned.
            DeviceCeremonyLeadership.pinDkgLeaderIfUnset(database, session.userPublicKey, session.id)
        } else {
            DeviceCeremonyLeadership.resolveForDkg(database, session.userPublicKey, session.id)
        }
        if (!leadership.isLeader && !committedLocally) {
            observePassiveProgress(database, localChatRoom, session, nostrPrivateKey)
            return
        }

        val hostSeckey = deriveHostSecretKey(nostrPrivateKey)

        try {
            // Nothing of this device's own goes out before its owner has said so,
            // and joining is the one thing they are asked. It returns rather than
            // throwing: the ritual is not failing, it is waiting on a person, and
            // everything already received stays stored so it resumes the moment
            // they approve.
            //
            // Rounds 1 and 2 used to be gates of their own. They were never
            // decisions: contributing follows from having joined, and confirming
            // is the check ChillDKG makes below, which refuses a mismatch whether
            // or not anybody is looking. See docs/automatic-key-ceremony.md.
            if (session.hostKeyApprovedAt == null) return

            if (ownMessage(database, session, DkgRitualEvents.HOST_KEY) == null) {
                if (!publishHostKey(database, localChatRoom, session)) return
            }

            // Waiting on host keys: the participant set isn't settled, so there is
            // nothing this device can compute yet.
            val hostPublicKeys = hostPublicKeys(database, session) ?: return

            val step1 = ChillDKG.participantStep1(
                hostSecretKey = hostSeckey,
                hostPublicKeys = hostPublicKeys,
                threshold = session.threshold,
                random = ByteVector32(session.round1Random)
            )
            val step1Hex = step1.message.toHex()
            if (hasForeignSiblingContribution(database, session, localStep1MessageHex = step1Hex)) {
                observePassiveProgress(database, localChatRoom, session, nostrPrivateKey)
                return
            }

            if (ownMessage(database, session, DkgRitualEvents.ROUND_1) == null) {
                if (!publishOwn(database, localChatRoom, session, DkgRitualEvents.ROUND_1, step1Hex)) return
            }
            session = moveTo(database, session, DkgRitualStage.COLLECTING_ROUND_1)
            if (session.isTerminal()) return

            if (session.coordinatorPublicKey.equals(session.userPublicKey, ignoreCase = true) && session.coordinatorRound1 == null) {
                val pmsgs1 = orderedPayloads(database, session, DkgRitualEvents.ROUND_1) ?: return
                val cmsg1 = coordinatorStep1(pmsgs1, hostPublicKeys, session).message.toHex()

                beforeNonterminalUpdateForTest?.invoke(session)
                session = database.withWriteTransaction {
                    val current = database.dkgSessionDao().getSessionById(session.id, session.userPublicKey) ?: session
                    if (current.isTerminal()) return@withWriteTransaction current
                    if (current.coordinatorRound1 == null) {
                        val stamped = current.copy(coordinatorRound1 = cmsg1, updatedAt = Clock.System.now())
                        database.dkgSessionDao().upsert(stamped)
                        broadcast(database, localChatRoom, stamped, DkgRitualEvents.COORDINATOR_ROUND_1, cmsg1)
                        announceStep(
                            database,
                            stamped,
                            DkgRitualEvents.COORDINATOR_ROUND_1,
                            stamped.userPublicKey,
                            Clock.System.now(),
                        )
                        stamped
                    } else {
                        current
                    }
                }
                if (session.isTerminal()) return
            }

            val coordinatorRound1 = session.coordinatorRound1 ?: return

            // A real check rather than a formality: signing here asserts the
            // combined result matches what this device sent, which is what stops a
            // coordinator swapping in a key the members never contributed to. The
            // device makes it -- `participantStep2` faults on a mismatch, and the
            // catch below fails the ceremony for everyone -- so a person approving
            // it would add nothing to it.
            val step2 = ChillDKG.participantStep2(
                hostSecretKey = hostSeckey,
                state = step1.state,
                coordinatorMessage = ByteVector(coordinatorRound1.hexToByteArray()),
                auxRand = ByteVector32(session.round2AuxRandom)
            )
            step2.fault.raiseIfFaulty("round 2")

            if (ownMessage(database, session, DkgRitualEvents.ROUND_2) == null) {
                if (!publishOwn(
                        database,
                        localChatRoom,
                        session,
                        DkgRitualEvents.ROUND_2,
                        step2.certEqSignature.toHex()
                    )
                ) return
            }
            session = moveTo(database, session, DkgRitualStage.COLLECTING_ROUND_2)
            if (session.isTerminal()) return

            if (session.coordinatorPublicKey.equals(session.userPublicKey, ignoreCase = true) && session.certificate == null) {
                val pmsgs2 = orderedPayloads(database, session, DkgRitualEvents.ROUND_2) ?: return

                // Rebuild the coordinator state from the round-1 messages rather
                // than holding it across rounds — same inputs, same state, and it
                // survives a restart between the two aggregations.
                val pmsgs1 = orderedPayloads(database, session, DkgRitualEvents.ROUND_1) ?: return
                val certified = ChillDKG.coordinatorFinalize(
                    state = coordinatorStep1(pmsgs1, hostPublicKeys, session).state,
                    certEqSignatures = pmsgs2.map { ByteVector64(it) },
                    threshold = session.threshold
                )
                certified.fault.raiseIfFaulty("certificate")
                val cmsg2 = certified.certificate.toHex()

                beforeNonterminalUpdateForTest?.invoke(session)
                session = database.withWriteTransaction {
                    val current = database.dkgSessionDao().getSessionById(session.id, session.userPublicKey) ?: session
                    if (current.isTerminal()) return@withWriteTransaction current
                    if (current.certificate == null) {
                        val stamped = current.copy(certificate = cmsg2, updatedAt = Clock.System.now())
                        database.dkgSessionDao().upsert(stamped)
                        broadcast(database, localChatRoom, stamped, DkgRitualEvents.CERTIFICATE, cmsg2)
                        announceStep(database, stamped, DkgRitualEvents.CERTIFICATE, stamped.userPublicKey, Clock.System.now())
                        stamped
                    } else {
                        current
                    }
                }
                if (session.isTerminal()) return
            }

            val certificate = session.certificate ?: return

            // The payoff: verify the certificate and keep the share.
            val output = ChillDKG.participantFinalize(
                state = step2.state,
                certificate = ByteVector(certificate.hexToByteArray()),
                nParticipants = hostPublicKeys.size,
                threshold = session.threshold
            )
            output.fault.raiseIfFaulty("finalize")

            val publicShares = output.publicShares
                .joinToString(",") { share -> share.value.toHex() }
                .takeIf { output.publicShares.isNotEmpty() }
            beforeCompleteCommitForTest?.invoke(session)
            val completed = database.dkgSessionDao().completeIfRunning(
                sessionId = session.id,
                userPublicKey = session.userPublicKey,
                thresholdPublicKey = output.thresholdPublicKey?.value?.toHex(),
                secretShare = output.secretShare?.value?.toHex(),
                publicShares = publicShares,
                recoveryData = output.recovery?.toHex(),
                updatedAt = Clock.System.now(),
            ) == 1
            if (!completed) return

            DeviceCeremonyLeadership.notifyLocalShareHoldingsChanged(database, session.userPublicKey)

            announce(
                database = database,
                session = session,
                messageType = ChatMessage.TYPE_DKG_COMPLETE,
                content = "${session.subject ?: "The group"} has a shared key. It takes " +
                    "${session.threshold} of ${session.participantCount} members to sign with it.",
                actor = session.coordinatorPublicKey,
                // This device's conclusion, written when it reached it.
                at = Clock.System.now(),
            )

            logger.i("DKG ritual $sessionId complete")
        } catch (e: CancellationException) {
            // The sync was torn down mid-step, which says nothing about the ritual.
            // Killing the session here would abandon it — and tell the whole group
            // to abandon it — because this device closed a coroutine scope.
            throw e
        } catch (e: Throwable) {
            // The session is over for this device. Either a protocol fault came
            // back from a ChillDKG step -- [raiseIfFaulty] turns those into
            // exceptions naming the culprit -- or a step rejected a local input.
            // Either way the key is not usable, so say so rather than leaving a
            // spinner running forever.
            logger.e("DKG ritual $sessionId failed", e)
            if (fail(database, session, e.message ?: e::class.simpleName ?: "Unknown error")) {
                broadcast(
                    database = database,
                    localChatRoom = localChatRoom,
                    session = session,
                    kind = DkgRitualEvents.FAILURE,
                    content = e.message ?: "Ritual failed"
                )
            }
        }
    }

    /**
     * Passive sibling observer path: advances public stage labels and, once all public protocol
     * messages (`HOST_KEY`, `ROUND_1`, `ROUND_2`) and the coordinator's `CERTIFICATE` are present,
     * cryptographically verifies the ceremony via [ChillDKG.coordinatorStep1] +
     * [ChillDKG.coordinatorFinalize] (requiring no secret key) and marks the session [DkgRitualStage.COMPLETE]
     * with `secretShare = null` so subsequent ShareRefresh / ShareRepair flows can observe cleanly.
     */
    private suspend fun observePassiveProgress(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: DkgSession,
        nostrPrivateKey: ByteArray,
    ) {
        val certificate = session.certificate
        if (certificate != null) {
            val hostPublicKeys = hostPublicKeys(database, session)
            val pmsgs1 = if (hostPublicKeys != null) orderedPayloads(database, session, DkgRitualEvents.ROUND_1) else null
            val pmsgs2 = if (hostPublicKeys != null) orderedPayloads(database, session, DkgRitualEvents.ROUND_2) else null
            if (hostPublicKeys != null && pmsgs1 != null && pmsgs2 != null) {
                val verified = runCatching {
                    val step1 = coordinatorStep1(pmsgs1, hostPublicKeys, session)
                    val certified = ChillDKG.coordinatorFinalize(
                        state = step1.state,
                        certEqSignatures = pmsgs2.map { ByteVector64(it) },
                        threshold = session.threshold,
                    )
                    certified.takeIf {
                        it.fault.isOk &&
                            it.thresholdPublicKey != null &&
                            it.publicShares.size == hostPublicKeys.size &&
                            it.certificate.toHex().equals(certificate, ignoreCase = true)
                    }
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    logger.w("Passive DKG ${session.id}: certificate verification failed; not completing", e)
                    null
                }
                if (verified != null) {
                    val publicShares = verified.publicShares
                        .joinToString(",") { share -> share.value.toHex() }
                        .takeIf { verified.publicShares.isNotEmpty() }
                    val completed = database.dkgSessionDao().completeIfRunning(
                        sessionId = session.id,
                        userPublicKey = session.userPublicKey,
                        thresholdPublicKey = verified.thresholdPublicKey?.value?.toHex(),
                        secretShare = null,
                        publicShares = publicShares,
                        recoveryData = verified.recovery?.toHex(),
                        updatedAt = Clock.System.now(),
                    ) == 1
                    if (completed) {
                        announce(
                            database = database,
                            session = session,
                            messageType = ChatMessage.TYPE_DKG_COMPLETE,
                            content = "${session.subject ?: "The group"} has a shared key. It takes " +
                                "${session.threshold} of ${session.participantCount} members to sign with it.",
                            actor = session.coordinatorPublicKey,
                            at = Clock.System.now(),
                        )
                        logger.i("Passive DKG ritual ${session.id} observed to completion (public shares only)")
                        ShareRefreshManager.replayDeferredPassiveProposals(
                            database = database,
                            dkgSessionId = session.id,
                            expectedBaseGeneration = 0,
                            userPublicKey = session.userPublicKey,
                            nostrPrivateKey = nostrPrivateKey,
                        )
                    }
                    return
                }
            }
        }
        if (session.coordinatorRound1 != null) {
            moveTo(database, session, DkgRitualStage.COLLECTING_ROUND_2)
        } else if (database.dkgSessionDao().getMessagesByKind(session.id, session.userPublicKey, DkgRitualEvents.ROUND_1).isNotEmpty()) {
            moveTo(database, session, DkgRitualStage.COLLECTING_ROUND_1)
        }
    }

    /**
     * The agreed participant set, or null while host keys are still outstanding.
     * Ordering is a bytewise sort of the host public keys: ChillDKG fails outright
     * if the participants disagree on the order, and sorting is the only ordering
     * every device can derive independently.
     *
     * ChillDKG has no session-params object: every step takes this list and the
     * threshold, and hashes them into the session identity itself.
     */
    private suspend fun hostPublicKeys(
        database: GizaDatabase,
        session: DkgSession
    ): List<PublicKey>? {
        val allowed = session.participantPublicKeySet()?.normalized()
        val hostKeys = database.dkgSessionDao().getMessagesByKind(session.id, session.userPublicKey, DkgRitualEvents.HOST_KEY)
            .let { rows ->
                if (allowed != null) rows.filter { it.participantPublicKey.lowercase() in allowed } else rows
            }

        if (hostKeys.size < session.participantCount) {
            logger.d("Ritual ${session.id}: ${hostKeys.size}/${session.participantCount} host keys")
            return null
        }

        // More host keys than the ritual was opened for means someone is running a
        // different participant set than the proposal named. Every device would
        // derive a different session identity from here on, so there is no key to
        // be had — better to say so than to grind to a halt inside ChillDKG.
        check(hostKeys.size == session.participantCount) {
            "${hostKeys.size} participants joined a ritual opened for ${session.participantCount}"
        }

        // Case-folded before sorting: hex from another client could arrive upper
        // case, and it is the *order* that has to match on every device, not the
        // bytes — a stray capital would silently reorder the participant set.
        return hostKeys.map { it.payload.lowercase() }
            .sorted()
            .map { PublicKey(ByteVector(it.hexToByteArray())) }
    }

    /**
     * The coordinator's round-1 aggregation. Called twice — once to publish
     * `cmsg1`, once to rebuild the state the finalization needs — so the fault
     * check lives here rather than at both call sites.
     */
    private fun coordinatorStep1(
        pmsgs1: List<ByteArray>,
        hostPublicKeys: List<PublicKey>,
        session: DkgSession
    ) = ChillDKG.coordinatorStep1(
        participantMessages = pmsgs1.map { ByteVector(it) },
        hostPublicKeys = hostPublicKeys,
        threshold = session.threshold
    ).also { it.fault.raiseIfFaulty("coordinator round 1") }

    /**
     * Turns a protocol fault into an exception so it joins [advance]'s single
     * failure path.
     *
     * ChillDKG reports faults as values, not exceptions, because a faulty
     * participant is a normal outcome of a DKG rather than a bug. This ritual has
     * exactly one response to every one of them — the key is unusable, so the
     * session dies and the group is told — so there is nothing to gain from
     * handling them individually. What is worth keeping is the culprit: on a
     * failed DKG, which participant to blame is the only actionable thing there
     * is, and it goes into the failure reason shown to the user.
     */
    private fun ChilldkgFault.raiseIfFaulty(step: String) {
        if (isOk) return

        val culprit = participantIndex?.let { " (participant $it)" } ?: ""
        val reason = when (code) {
            ChilldkgFault.FAULTY_COORDINATOR -> "the coordinator is faulty"
            ChilldkgFault.FAULTY_PARTICIPANT -> "a participant is faulty"
            ChilldkgFault.FAULTY_PARTICIPANT_OR_COORDINATOR -> "a participant or the coordinator is faulty"
            ChilldkgFault.UNKNOWN_FAULTY_PARTICIPANT_OR_COORDINATOR ->
                "an unidentified participant or the coordinator is faulty"
            ChilldkgFault.INVALID_INPUT -> "invalid input"
            else -> "unrecognised fault code $code"
        }
        throw IllegalStateException("ChillDKG $step failed: $reason$culprit")
    }

    /**
     * Round messages in participant order — i.e. ordered by the sender's host key,
     * matching the [hostPublicKeys] ordering. Null while any are missing: both
     * coordinator steps require exactly `n` entries.
     */
    private suspend fun orderedPayloads(
        database: GizaDatabase,
        session: DkgSession,
        kind: Kind
    ): List<ByteArray>? {
        val allowedParticipants = session.participantPublicKeySet()?.normalized()
        val hostKeyByParticipant = database.dkgSessionDao()
            .getMessagesByKind(session.id, session.userPublicKey, DkgRitualEvents.HOST_KEY)
            .let { rows ->
                if (allowedParticipants != null) {
                    rows.filter { it.participantPublicKey.lowercase() in allowedParticipants }
                } else {
                    rows
                }
            }
            .associate { it.participantPublicKey.lowercase() to it.payload }

        val messages = database.dkgSessionDao()
            .getMessagesByKind(session.id, session.userPublicKey, kind)
            .let { rows ->
                if (allowedParticipants != null) {
                    rows.filter { it.participantPublicKey.lowercase() in allowedParticipants }
                } else {
                    rows
                }
            }
        if (messages.size < session.participantCount) {
            logger.d("Ritual ${session.id}: ${messages.size}/${session.participantCount} of kind $kind")
            return null
        }

        // Pair each message with its sender's host key so it can be sorted into
        // participant order. A message from someone who never published a host key
        // cannot be placed, and a short list would be rejected by ChillDKG anyway.
        val orderable = messages.mapNotNull { message ->
            hostKeyByParticipant[message.participantPublicKey.lowercase()]?.let { hostKey ->
                hostKey.lowercase() to message.payload
            }
        }
        if (orderable.size < session.participantCount) {
            logger.d("Ritual ${session.id}: ${orderable.size}/${session.participantCount} of kind $kind are placeable")
            return null
        }

        return orderable
            .sortedBy { (hostKey, _) -> hostKey }
            .map { (_, payload) -> payload.hexToByteArray() }
    }

    /**
     * True when THIS device has already approved and committed its own `HOST_KEY` (matching
     * `session.hostPublicKey`) into this ceremony. Once a device has published its own
     * contribution on the wire, it must finish its local ChillDKG steps and persist its real
     * secret share even if leadership shifts mid-ceremony or the roster is transiently
     * unavailable — routing it through `observePassiveProgress` would overwrite `secretShare`
     * with `null` while any newly promoted sibling stays passive via [hasForeignSiblingContribution].
     */
    private suspend fun isOwnInFlightContribution(
        database: GizaDatabase,
        session: DkgSession,
    ): Boolean {
        if (session.hostKeyApprovedAt == null) return false
        val recordedHostKey = ownMessage(database, session, DkgRitualEvents.HOST_KEY) ?: return false
        return recordedHostKey.payload.equals(session.hostPublicKey, ignoreCase = true)
    }

    /**
     * True when another linked device for the same account has already emitted `HOST_KEY` or
     * `ROUND_1` into this session on the wire. Even if leadership shifts mid-ceremony (e.g.
     * anchor change or custodian removal/unlink), this device must NOT reuse those account-wide
     * rows with its own `hostKeySeed`/`round1Random` — doing so would fault `participantStep2`
     * and broadcast `FAILURE` to abort a viable ceremony.
     */
    private suspend fun hasForeignSiblingContribution(
        database: GizaDatabase,
        session: DkgSession,
        localStep1MessageHex: String? = null,
    ): Boolean {
        val recordedHostKey = ownMessage(database, session, DkgRitualEvents.HOST_KEY)
        if (recordedHostKey != null && !recordedHostKey.payload.equals(session.hostPublicKey, ignoreCase = true)) {
            return true
        }
        val recordedRound1 = ownMessage(database, session, DkgRitualEvents.ROUND_1)
        if (recordedRound1 != null) {
            if (session.hostKeyApprovedAt == null) return true
            if (localStep1MessageHex != null && !recordedRound1.payload.equals(localStep1MessageHex, ignoreCase = true)) {
                return true
            }
        }
        if (session.hostKeyApprovedAt == null && recordedHostKey != null) {
            return true
        }
        return false
    }

    /** This device's own message of [kind], if it has published one. */
    private suspend fun ownMessage(
        database: GizaDatabase,
        session: DkgSession,
        kind: Kind
    ): DkgParticipantMessage? = database.dkgSessionDao().getMessage(
        sessionId = session.id,
        userPublicKey = session.userPublicKey,
        kind = kind,
        participantPublicKey = session.userPublicKey.lowercase()
    )

    private fun DkgSession.isTerminal(): Boolean =
        stage == DkgRitualStage.COMPLETE || stage == DkgRitualStage.FAILED

    /**
     * Applies [transform] to the *stored* session and returns what was written.
     *
     * Runs inside a write transaction so nonterminal updates never race against
     * atomic terminal transitions (`completeIfRunning` / `failIfRunning`), and
     * refuses to overwrite an already-terminal row.
     */
    private suspend fun update(
        database: GizaDatabase,
        session: DkgSession,
        transform: (DkgSession) -> DkgSession
    ): DkgSession {
        beforeNonterminalUpdateForTest?.invoke(session)
        return database.withWriteTransaction {
            val current = database.dkgSessionDao().getSessionById(session.id, session.userPublicKey) ?: session
            if (current.isTerminal()) return@withWriteTransaction current

            val updated = transform(current)
            if (updated == current) return@withWriteTransaction current

            val stamped = updated.copy(updatedAt = Clock.System.now())
            database.dkgSessionDao().upsert(stamped)
            stamped
        }
    }

    /**
     * Moves the progress label forward, never back. Stages are declared in the
     * order the ritual runs them (see [DkgRitualStage]), so a message arriving
     * out of order cannot walk the UI back down the ladder.
     */
    private suspend fun moveTo(
        database: GizaDatabase,
        session: DkgSession,
        stage: DkgRitualStage
    ): DkgSession = update(database, session) { current ->
        val settled = current.stage == DkgRitualStage.COMPLETE || current.stage == DkgRitualStage.FAILED

        if (settled || current.stage.ordinal >= stage.ordinal) current else current.copy(stage = stage)
    }

    private suspend fun fail(
        database: GizaDatabase,
        session: DkgSession,
        reason: String,
        // Whoever ended it. A member who sent FAILURE, or this device when it hit a
        // fault of its own -- which amounts to the same thing from the group's side,
        // since hitting one makes this device broadcast FAILURE in turn.
        culprit: HexKey = session.userPublicKey,
        // A member's FAILURE is dated by their message; a fault of this device's, now.
        at: Instant = Clock.System.now(),
    ): Boolean {
        val current = database.dkgSessionDao().getSessionById(session.id, session.userPublicKey) ?: session
        if (current.stage == DkgRitualStage.FAILED || current.stage == DkgRitualStage.COMPLETE) return false
        if (current.origin != KeyOrigin.CEREMONY) return false

        beforeFailCommitForTest?.invoke(current)
        val failed = database.dkgSessionDao().failIfRunning(
            sessionId = current.id,
            userPublicKey = current.userPublicKey,
            reason = reason,
            updatedAt = Clock.System.now(),
        ) == 1
        if (!failed) return false

        announce(
            database = database,
            session = current,
            messageType = ChatMessage.TYPE_DKG_FAILED,
            // The fault itself is deliberately left out and kept on the ritual
            // screen this line taps through to. "a participant is faulty
            // (participant 2)" is worth having, but not in the middle of a
            // sentence about who walked away.
            content = "abandoned ${ceremonyPhrase(current)}. No key was created, " +
                "and it is safe to run it again.",
            actor = culprit,
            at = at,
        )
        return true
    }

    private suspend fun announceStarted(database: GizaDatabase, session: DkgSession, at: Instant) = announce(
        database = database,
        session = session,
        messageType = ChatMessage.TYPE_DKG_STARTED,
        // Reads after the actor's name -- see ChatMessage.DKG_AUTHORED_TYPES. Who
        // opened a ceremony matters: any member can, and it settles a group's
        // signing quorum for good.
        //
        // A subgroup's ceremony says so, because it lands in the *parent's* room
        // and the unqualified sentence reads there as though this group were
        // getting a new key. It is not: the quorum quoted is the child's, over
        // the child's admins, and the parent's own key is untouched. Getting that
        // wrong is how a member approves something they did not follow.
        content = if (session.parentChatRoomId != null) {
            "started a key ceremony for ${session.subject ?: "a subgroup"}, a subgroup of " +
                "this group. It will take ${session.threshold} of " +
                "${session.participantCount} of its admins to sign with the subgroup's key, " +
                "and it finishes once all of them have taken part."
        } else if (session.subject != null) {
            // Named, because the same people may make more than one group in one
            // room (docs/nip17-multiple-ceremonies.md), and a line read days later
            // cannot ask which ceremony it was about. Every named one says so, not
            // only a second: the room may have one at the time and two by the time
            // somebody reads this.
            "started a key ceremony for ${session.subject}. It will take ${session.threshold} of " +
                "${session.participantCount} members to sign with its key, and it finishes " +
                "once everyone has taken part."
        } else {
            "started a shared key ceremony. It will take ${session.threshold} of " +
                "${session.participantCount} members to sign with the key, and it finishes " +
                "once everyone has taken part."
        },
        actor = session.coordinatorPublicKey,
        at = at,
    )

    /**
     * What this ritual is waiting on its owner for, or null if it is waiting on
     * somebody else — or on nothing, being finished.
     *
     * Mirrors the gate in [advance]: a step is pending exactly when [advance] would
     * stop at it. The two must agree, or the screen offers an approval that does
     * nothing, or none while the ritual sits still. There is one gate now, joining;
     * rounds 1 and 2 were gates until docs/automatic-key-ceremony.md, and are never
     * returned here.
     *
     * Still suspending and still handed the database, though this reading needs
     * neither, so a gate that does need them can come back without every caller
     * changing shape.
     */
    suspend fun pendingApproval(database: GizaDatabase, session: DkgSession): DkgApprovalStep? {
        if (session.stage == DkgRitualStage.COMPLETE || session.stage == DkgRitualStage.FAILED) return null
        if (!DeviceCeremonyLeadership.resolveForDkg(database, session.userPublicKey, session.id).isLeader) return null
        if (hasForeignSiblingContribution(database, session)) return null

        return if (session.hostKeyApprovedAt == null) DkgApprovalStep.HOST_KEY else null
    }

    /**
     * Ends a ceremony this device is in, for everyone in it.
     *
     * ChillDKG has no "no" short of this: a participant who never approves stalls
     * the ceremony for good, and the others are left waiting on a key that will
     * not come. Saying so lets them stop. It is the same FAILURE message a fault
     * sends, and every device files it the same way -- no key is created, and the
     * group can start again.
     *
     * Returns whether it was ended. Refuses, rather than throws, a ceremony this
     * device is not in or one that is already over: a stale screen may ask.
     */
    suspend fun abandon(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        /** Whose part in it to abandon: a ceremony id names no row on its own. */
        userPublicKey: HexKey,
    ): Boolean {
        val session = database.dkgSessionDao().getSessionById(sessionId, userPublicKey)?.takeIf { it.origin == KeyOrigin.CEREMONY } ?: return false

        if (session.stage == DkgRitualStage.COMPLETE || session.stage == DkgRitualStage.FAILED) {
            logger.i("Ritual $sessionId is already over; nothing to abandon")
            return false
        }

        if (session.userPublicKey.lowercase() !in participantsOf(session, localChatRoom)) {
            logger.w("Ritual $sessionId does not include this device; not abandoning it")
            return false
        }

        if (!DeviceCeremonyLeadership.canAbandonDkg(database, session.userPublicKey, session.id)) {
            logger.i("Ritual $sessionId is handled on another linked device; not abandoning from passive device")
            return false
        }

        logger.i("Abandoning ritual $sessionId")

        if (!fail(database, session, ABANDONED)) return false

        broadcast(
            database = database,
            localChatRoom = localChatRoom,
            session = session,
            kind = DkgRitualEvents.FAILURE,
            content = ABANDONED
        )

        return true
    }

    /**
     * Records that this device's owner agreed to [step], then lets the ritual run as
     * far as the next thing it is waiting on -- which, once they have joined, is
     * the end of the ceremony or another member.
     *
     * Approving a step it is not actually waiting on is a no-op rather than an error:
     * a stale screen left open across a redelivery should not publish anything, and
     * the caller has no way to know the ritual has moved on since it was drawn. That
     * covers [DkgApprovalStep.ROUND_1] and [DkgApprovalStep.ROUND_2] too, which
     * [pendingApproval] no longer returns: a screen for either left open across the
     * upgrade does nothing.
     */
    suspend fun approve(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        sessionId: String,
        /**
         * Whose approval it is. A ceremony id alone names no row, and approving on behalf of the
         * other profile on the phone would publish its host key.
         */
        userPublicKey: HexKey,
        step: DkgApprovalStep,
        nostrPrivateKey: ByteArray
    ) {
        val session = database.dkgSessionDao().getSessionById(sessionId, userPublicKey)?.takeIf { it.origin == KeyOrigin.CEREMONY } ?: return

        if (pendingApproval(database, session) != step) {
            logger.i("Ritual $sessionId is not waiting on $step; ignoring the approval")
            return
        }

        // A guarded subgroup's ceremony is one Giza does not join: its certificate
        // has to be guarded, and Giza takes no part in wallets (W5,
        // docs/giza-wallet-removal.md). The join screen says so and offers no
        // button; this is the backstop.
        if (step == DkgApprovalStep.HOST_KEY && session.isGuardedSubgroup) {
            logger.w("Ritual $sessionId makes a guarded subgroup; not joining")
            return
        }

        if (!DeviceCeremonyLeadership.pinDkgLeaderIfUnset(database, session.userPublicKey, session.id).isLeader) {
            logger.i("Ritual $sessionId is pinned to another linked device; ignoring the approval")
            return
        }

        val now = Clock.System.now()
        update(database, session) {
            when (step) {
                DkgApprovalStep.HOST_KEY -> it.copy(hostKeyApprovedAt = now)
                DkgApprovalStep.ROUND_1 -> it.copy(round1ApprovedAt = now)
                DkgApprovalStep.ROUND_2 -> it.copy(round2ApprovedAt = now)
            }
        }

        logger.i("Ritual $sessionId: $step approved")

        advance(
            database = database,
            localChatRoom = localChatRoom,
            sessionId = sessionId,
            userPublicKey = session.userPublicKey,
            nostrPrivateKey = nostrPrivateKey
        )
    }

    /**
     * Tells the group's chat that this ritual is waiting on the reader.
     *
     * The ritual is otherwise silent while it waits, and waiting is its normal
     * state: it cannot finish until every member has taken part, so a member who
     * never notices stalls it for everybody. The line is not addressed to the group
     * — every device writes its own, and each only ever writes its own owner's.
     *
     * Written once per step by [DkgSession.approvalRequestedThrough], because
     * [advance] runs on every arriving message and would otherwise ask again on each
     * one.
     */
    private suspend fun announceApprovalNeeded(
        database: GizaDatabase,
        session: DkgSession,
        step: DkgApprovalStep
    ) {
        var recorded = false
        update(database, session) { current ->
            recorded = false
            val asked = current.approvalRequestedThrough
            if (asked != null && asked.ordinal >= step.ordinal) {
                current
            } else {
                recorded = true
                current.copy(approvalRequestedThrough = step)
            }
        }
        if (!recorded) return

        val (messageType, content) = when (step) {
            DkgApprovalStep.HOST_KEY -> ChatMessage.TYPE_DKG_APPROVAL_NEEDED_HOST_KEY to
                "Your approval is needed to join ${ceremonyPhrase(session)}. Nothing has been " +
                    "published from this device yet."

            // Never reached: rounds 1 and 2 are no longer asked for. Kept because the
            // enum keeps the values for rows that recorded asking, and this is the
            // wording those rows were written with -- MIGRATION_3_4 matches on it.
            DkgApprovalStep.ROUND_1 -> ChatMessage.TYPE_DKG_APPROVAL_NEEDED_ROUND_1 to
                "Everyone has joined the shared key ceremony. Your approval is needed to " +
                    "contribute to the key."

            DkgApprovalStep.ROUND_2 -> ChatMessage.TYPE_DKG_APPROVAL_NEEDED_ROUND_2 to
                "The contributions have been combined. Your approval is needed to check the " +
                    "result and confirm it."
        }

        announce(
            database = database,
            session = session,
            messageType = messageType,
            content = content,
            actor = session.userPublicKey,
            at = Clock.System.now(),
        )
    }

    /**
     * Puts one protocol message in the group's chat, as a line naming who sent it.
     *
     * The ritual is otherwise a black box. Its kinds are gift-wrapped payloads that
     * never become chat messages, so a ceremony that fixes the group's signing
     * quorum for good ran with nothing to watch, and a stalled one gave no way to
     * see which member it was waiting on. Naming the sender is the point: every one
     * of these is a thing a particular member's device did.
     *
     * The wording describes what the step accomplishes rather than what it is
     * called. "sent their contribution to the key" is a true and useful thing to
     * read in a group chat; "sent pmsg1" is not, and the protocol names are on the
     * shared-key screen for anyone who wants them.
     *
     * Each is written once per device, guarded at the point of first arrival --
     * relays redeliver and [replayStoredMessages] feeds the whole backlog through
     * again, both of which the keyed [DkgParticipantMessage] absorbs and a chat row
     * cannot.
     */
    private suspend fun announceStep(
        database: GizaDatabase,
        session: DkgSession,
        kind: Kind,
        actor: HexKey,
        at: Instant,
    ) {
        val (messageType, content) = when (kind) {
            DkgRitualEvents.HOST_KEY -> ChatMessage.TYPE_DKG_HOST_KEY to
                "joined ${ceremonyPhrase(session)}, publishing the key their device is " +
                    "identified by for the rest of it."

            DkgRitualEvents.ROUND_1 -> ChatMessage.TYPE_DKG_ROUND_1 to
                "sent their contribution to the key. Every member's is mixed in, so no " +
                    "single device ever holds the whole thing."

            DkgRitualEvents.COORDINATOR_ROUND_1 -> ChatMessage.TYPE_DKG_COORDINATOR_ROUND_1 to
                "combined everyone's contributions and sent the result back to be checked."

            DkgRitualEvents.ROUND_2 -> ChatMessage.TYPE_DKG_ROUND_2 to
                "checked the combined result and signed to confirm it matches what they sent."

            DkgRitualEvents.CERTIFICATE -> ChatMessage.TYPE_DKG_CERTIFICATE to
                "gathered everyone's confirmations into a certificate. A device that has " +
                    "it can finish and keep its share of the key."

            // PROPOSAL and FAILURE are announced by the code that acts on them --
            // both say more than the message itself carries, the quorum in one case
            // and who walked away in the other.
            else -> return
        }

        announce(
            database = database,
            session = session,
            messageType = messageType,
            content = content,
            actor = actor,
            at = at,
        )
    }

    /**
     * How a transcript line names its ceremony: by the group it makes when it has a
     * name, which every ceremony Giza opens now does. The same people may run more
     * than one in a room (docs/nip17-multiple-ceremonies.md), and "the shared key
     * ceremony" said beside a second one names neither. A ceremony from before names
     * were carried keeps the words it always had.
     */
    private fun ceremonyPhrase(session: DkgSession): String =
        session.subject?.let { "the key ceremony for $it" } ?: "the shared key ceremony"

    /**
     * Puts a ritual milestone in the group's chat.
     *
     * The ritual is otherwise invisible: its kinds never become chat messages, so a
     * member's device would join a ceremony that fixes the group's signing quorum
     * for good without anything appearing where they would look. Each device writes
     * its own row from the ritual messages it has already received, so this costs no
     * traffic and cannot disagree with the ritual it describes.
     *
     * Written once by construction, not by de-duplication. There is no key on
     * ChatMessage to make a second insert idempotent -- its id is autogenerated --
     * so every caller checks before it writes: a session is created once (its caller
     * returns early if the row exists), [advance] leaves a completed ritual alone,
     * [fail] checks the stage, and [announceStep] reads the row it is about to
     * write over. Those guards are what keep the transcript honest.
     */
    private suspend fun announce(
        database: GizaDatabase,
        session: DkgSession,
        messageType: String,
        content: String,
        actor: HexKey,
        // When it happened: the member's message for a step they took, this device's clock
        // for what this device did or concluded (docs/message-timestamps.md, Phase 2).
        at: Instant,
    ) {
        val actorPublicKey = actor.lowercase()
        database.chatMessageDao().upsert(
            ChatMessage(
                senderPublicKey = actorPublicKey,
                isUserMessage = actorPublicKey == session.userPublicKey.lowercase(),
                giftWrapPayloadId = null,
                marmotGroupEventId = null,
                marmotInnerEventId = null,
                chatRoomId = session.chatRoomId,
                content = content,
                messageType = messageType,
                // Which ceremony this line is about. A room can hold more than
                // one -- see `ChatMessage.dkgSessionId` -- and the transcript is
                // what a member taps to reach the one that wants them.
                dkgSessionId = session.id,
                createdAt = at,
            )
        )
    }

    private suspend fun publishHostKey(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: DkgSession
    ): Boolean {
        val userPublicKey = session.userPublicKey.lowercase()
        runCatching {
            database.marmotKeyPackageBundleDao().retireSupersededBundles(userPublicKey)
        }.onFailure { e ->
            if (e is CancellationException) throw e
            logger.w("Failed to retire superseded KeyPackage bundles for ceremony ${session.id}", e)
        }

        val activeBundle = runCatching {
            database.marmotKeyPackageBundleDao()
                .getAllMarmotKeyPackageBundles(userPublicKey)
                // The primary slot's: a keyed room is founded on `0x0001`, and its founder adds the
                // package pinned here (docs/post-quantum-ciphersuites.md, Phase 3).
                .firstOrNull {
                    !it.consumed && !it.rotated && it.profileOrLegacy in MarmotProfile.PUBLISHED &&
                        PqIdentityProofs.suiteOf(it) == MlsCiphersuite.DEFAULT.id
                }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            logger.w("Could not read active KeyPackage bundle for ceremony ${session.id}", e)
        }.getOrNull()

        val keyPackageEventId = activeBundle?.id?.lowercase()

        if (activeBundle != null) {
            runCatching {
                val signedEvent = database.nostrEventDao().getNostrEventById(activeBundle.id)
                if (
                    signedEvent != null &&
                    signedEvent.pubKey.equals(userPublicKey, ignoreCase = true)
                ) {
                    val outbox = database.nostrEventDao()
                        .getNostrEventByPublicKeyAndKind(userPublicKey, AdvertisedRelayListEvent.KIND)
                        ?.let { SignInSync.writeRelaysOf(it.tags, alreadyAsked = emptyList()) }
                        .orEmpty()
                    val targetRelays = (Relays.DefaultDMRelayList + outbox).distinct().map { it.url }
                    database.nostrDao().enqueueMissingBroadcastRequests(
                        nostrEventId = signedEvent.id,
                        unsignedNostrEventId = null,
                        targetRelays = targetRelays,
                    )
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                logger.w("Failed to backfill KeyPackage broadcast for ceremony ${session.id}", e)
            }
        }

        return publishOwn(
            database = database,
            localChatRoom = localChatRoom,
            session = session,
            kind = DkgRitualEvents.HOST_KEY,
            content = session.hostPublicKey,
            keyPackageEventId = keyPackageEventId,
        )
    }

    /**
     * Broadcasts one of this device's own protocol messages AND records it
     * locally. The local copy matters: the coordinator is a participant too, and
     * its own message has to be in the aggregation alongside everyone else's.
     *
     * Runs inside a write transaction and re-checks that the session is still
     * nonterminal so a concurrent `abandon()` or `FAILURE` cannot be followed by
     * stale outbound/local writes. Returns `false` if the session has already
     * settled (or vanished).
     */
    private suspend fun publishOwn(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: DkgSession,
        kind: Kind,
        content: String,
        keyPackageEventId: HexKey? = null,
    ): Boolean {
        beforePublishOwnForTest?.invoke(session, kind)
        return database.withWriteTransaction {
            val current = database.dkgSessionDao().getSessionById(session.id, session.userPublicKey) ?: return@withWriteTransaction false
            if (current.isTerminal()) return@withWriteTransaction false
            if (ownMessage(database, current, kind) != null) return@withWriteTransaction true

            broadcast(
                database = database,
                localChatRoom = localChatRoom,
                session = current,
                kind = kind,
                content = content,
                keyPackageEventId = keyPackageEventId,
            )
            database.dkgSessionDao().upsert(
                DkgParticipantMessage(
                    sessionId = current.id,
                    userPublicKey = current.userPublicKey,
                    participantPublicKey = current.userPublicKey.lowercase(),
                    kind = kind,
                    payload = content,
                    keyPackageEventId = keyPackageEventId,
                )
            )
            announceStep(database, current, kind, current.userPublicKey, Clock.System.now())
            true
        }
    }

    /**
     * Queues one of this device's ritual messages for the outbound pipeline, on
     * whichever transport the room it is in has.
     *
     * In a NIP-17 room it is a gift-wrap payload: `NotaryEngine` picks it up,
     * seals a copy per participant and broadcasts. In a Marmot room it is an
     * unprocessed inner event, MLS-encrypted and broadcast as a kind:445 for the
     * room. Both are the paths chat messages already take, which is why this
     * needs no transport of its own.
     *
     * **The p-tags go on both**, which is where this parts company with
     * `FrostSigningManager.broadcast`. There a p-tag is an address, and a group
     * event needs none because it is encrypted to the whole tree. Here the p-tag
     * set *is* the participant set: `acceptProposal` builds `n` out of it on
     * every device, and `n` is hashed into the session identity, so dropping the
     * tags in a Marmot room would leave every receiver unable to say what
     * ceremony they had been invited to. In the parent's room they are also the
     * only thing separating the subgroup's admins from everybody else who can
     * read the message, and naming them inside MLS encryption leaks nothing.
     *
     * Off the session rather than off the room, for that same reason. A
     * subgroup's ceremony runs in the parent's room, so the room's roster would
     * invite the whole parent into the child's key.
     */
    private suspend fun broadcast(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        session: DkgSession,
        kind: Kind,
        content: String,
        includeThreshold: Boolean = false,
        includeParent: Boolean = false,
        subject: String? = null,
        keyPackageEventId: HexKey? = null,
    ) {
        val userPublicKey = session.userPublicKey.lowercase()
        // Sorted so a receiver comparing two devices' proposals is comparing the
        // same bytes, and the sender is implied rather than tagged -- together
        // they are the set every receiver derives `n` from.
        val relayHints = localChatRoom.localParticipants
            .associate { it.participant.participantPublicKey.lowercase() to it.participant.relayHint }

        val receiverTags = participantsOf(session, localChatRoom)
            .filterNot { it == userPublicKey }
            .sorted()
            .map { participant ->
                PTag.assemble(
                    participant,
                    relayHints[participant]?.let { NormalizedRelayUrl(it) }
                )
            }

        val baseTags = receiverTags.toTypedArray() + DkgRitualEvents.assembleTags(
            sessionId = session.id,
            threshold = if (includeThreshold) session.threshold else null,
            parentChatRoomId = if (includeParent) session.parentChatRoomId else null,
            subject = subject,
            keyPackageEventId = keyPackageEventId,
        )

        val createdAt = Clock.System.now().epochSeconds

        // A NIP-17 round expires like everything else in a wrap, after at least the ceremony
        // floor (docs/disappearing-messages.md, D2). The tag is part of the rumor, so it goes on
        // before the id is hashed. A Marmot room's rounds follow the group's own retention.
        val tags = if (localChatRoom.chatRoom.mlsGroupState == null) {
            DisappearingSettingsStore(database).stamp(localChatRoom.chatRoom.id, userPublicKey, kind, createdAt, baseTags)
        } else {
            baseTags
        }

        // The rumor id the outbound pipeline will recompute from these same
        // fields when it assembles the event to encrypt, on either transport.
        val id = EventHasher.hashId(
            pubKey = userPublicKey,
            createdAt = createdAt,
            tags = tags,
            content = content,
            kind = kind
        )

        // No MLS state is what marks a room NIP-17 -- the same reading
        // `NostrNip17Dao.getOrCreateChatRoom` writes, `sendChatMessage` makes when
        // it chooses between a group event and gift wraps, and
        // [replayStoredMessages] has to make again to find this message later.
        if (localChatRoom.chatRoom.mlsGroupState != null) {
            database.marmotInnerEventDao().upsert(
                MarmotInnerEvent(
                    id = id,
                    publicKey = userPublicKey,
                    kind = kind,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                    tags = tags,
                    content = content,
                    chatRoomId = localChatRoom.chatRoom.id
                )
            )
        } else {
            database.giftWrapPayloadDao().upsert(
                GiftWrapPayload(
                    id = id,
                    kind = kind,
                    tags = tags,
                    createdAt = Instant.fromEpochSeconds(createdAt),
                    content = content,
                    chatRoomId = localChatRoom.chatRoom.id,
                    publicKey = userPublicKey
                )
            )
        }
    }

}
