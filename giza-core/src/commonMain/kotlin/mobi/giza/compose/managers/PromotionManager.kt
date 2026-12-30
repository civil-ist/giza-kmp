package mobi.giza.compose.managers

import androidx.room3.withWriteTransaction
import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import com.vitorpamplona.marmot.appComponents.AccountDevicesV1
import com.vitorpamplona.marmot.appComponents.AdminPolicyV1
import com.vitorpamplona.marmot.groups.currentAdminIdentities
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.tree.Credential
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.crypto.frost.FrostEnrollment
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.GovernanceProposal
import mobi.giza.compose.database.model.GovernanceProposalStage
import mobi.giza.compose.database.model.GroupKeyState
import mobi.giza.compose.database.model.KeyShareGeneration
import mobi.giza.compose.database.model.KeyShareMember
import mobi.giza.compose.database.model.MarmotInnerEvent
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.types.DkgRitualStage
import mobi.giza.compose.database.model.types.ShareGenerationState
import mobi.giza.compose.database.model.types.ShareRepairStage
import mobi.giza.compose.database.model.types.ShareStanding
import mobi.giza.compose.exceptions.MarmotMissingChatGroupException
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.frost.GroupKeyStateEvent
import mobi.giza.compose.nostr.frost.PromotionEvents

/**
 * Making a member an admin of a keyed room, which makes them a holder of its key
 * too (R1). docs/member-admin-promotion.md, Phase 8; the steps are on
 * [PromotionEvents].
 *
 * The new member is enrolled at the next participant id, `n`, by reduced FROST
 * enrollment -- the repair protocol run with `newId = n` and the `n` before it
 * (`ShareRepairManager`). Every device puts the id in its table the same way: its
 * public share is derived from the table it already has ([publicShareFor]) and
 * accepted only when the extended table hashes to what the group signed
 * ([enrollNewId]). So nothing about the new id is anybody's say-so.
 *
 * Only from a key past its ceremony's generation: generation 0 lives in the
 * ceremony's own record, which has no room for an id the ceremony did not make.
 */
object PromotionManager {
    private val logger = Logger.withTag("PromotionManager")

    // ---- the new id's public share, the same on every device -------------------------------------------------------

    /**
     * The public share of participant [newId] on the polynomial [table] lies on, by
     * interpolation in the exponent from its first [threshold] entries. Any t entries
     * give the same point, so every device that holds the same table gets the same one.
     */
    fun publicShareFor(table: List<PublicKey>, threshold: Int, newId: Int): PublicKey {
        val helperIds = (0 until threshold).map { it.toUInt() }
        val derived = FrostEnrollment.derivePublicShare(table.take(threshold), helperIds, newId.toUInt(), newId, threshold)
        return derived.right ?: throw IllegalStateException("Couldn't derive id $newId's public share: ${derived.left?.message}")
    }

    /** [table] with the next id's public share appended. */
    fun extended(table: List<PublicKey>, threshold: Int): List<PublicKey> = table + publicShareFor(table, threshold, table.size)

    /**
     * Puts the next id in this device's table at [state]'s generation, when [binding]
     * names it and the table extended by its derived public share is the one the
     * group signed. Called with a signed key state's bindings, before they are
     * applied; anything else -- an id already there, a table that would hash
     * differently -- is left alone.
     */
    suspend fun enrollNewId(database: GizaDatabase, state: GroupKeyState, userPublicKey: HexKey, binding: GroupKeyStateEvent.MemberBinding) {
        val generation = state.generation ?: return
        val key = database.dkgSessionDao().getSessionById(state.dkgSessionId, userPublicKey) ?: return
        val row = database.keyShareDao().getGeneration(key.id, key.userPublicKey, generation) ?: return
        val table = row.publicShareList() ?: return
        if (binding.participantId != table.size) return
        if (database.keyShareDao().getMembers(key.id, key.userPublicKey, generation).any { it.participantId == binding.participantId }) return

        val withNewId = extended(table, key.threshold)
        if (ShareGenerations.publicSharesHash(withNewId) != state.publicSharesHash) {
            logger.w("A key state enrolls id ${binding.participantId} of ${key.id} with a table this device's does not extend to; leaving it")
            return
        }
        val now = Clock.System.now()
        database.keyShareDao().upsert(row.copy(publicShares = withNewId.joinToString(",") { it.value.toHex() }, updatedAt = now))
        database.keyShareDao().upsert(
            listOf(
                KeyShareMember(
                    dkgSessionId = key.id,
                    userPublicKey = key.userPublicKey,
                    generation = generation,
                    participantId = binding.participantId,
                    memberPublicKey = binding.memberPublicKey,
                    hostPublicKey = binding.hostPublicKey,
                    standing = ShareStanding.STALE,
                )
            )
        )
        logger.i("Id ${binding.participantId} of ${key.id} added for ${binding.memberPublicKey.take(8)}…, to be enrolled")
    }

    // ---- 1. the offer --------------------------------------------------------------------------------------------

    /**
     * Offers [target] the role of admin in [localChatRoom], as [me]. Refused, in words
     * a person can act on, where the room or its key cannot take a new admin.
     */
    suspend fun offer(database: GizaDatabase, localChatRoom: LocalChatRoom, me: HexKey, target: HexKey, nostrPrivateKey: ByteArray? = null): HexKey {
        val group = database.marmotEngine.groupFor(localChatRoom.routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        check(AdminGovernance.keyedChangesAllowed(group)) { "This group's admins can't be changed from this device" }
        check(me in group.currentAdminIdentities()) { "Only an admin can make someone else one" }
        require(target in AdminGovernance.members(group)) { "They are not in the group any more" }
        if (target in group.currentAdminIdentities()) return ""
        // An offer the group cannot act on until a rotation ends only asks them to wait.
        check(AdminGovernance.adminChangeHold(database, localChatRoom, me) == null) { AdminGovernance.ROTATION_PENDING_REFUSAL }
        val key = FrostSigningManager.completedKey(database, localChatRoom.chatRoom.id, me)
            ?: throw IllegalStateException("This device holds no share of the group's key")
        // The ceremony's generation has no room for a new id: the first rotation makes
        // the rows an enrollment extends. Rather than send the admin to rotate by hand
        // and come back, the offer starts that rotation -- which withholds nobody new,
        // so nobody is asked to take part -- and its proposal waits for it in
        // GovernanceFollowThrough (docs/admin-change-rotation.md, Phase 6).
        val rotatesFirst = ShareGenerations.active(database, key).generation == 0
        if (rotatesFirst) {
            checkNotNull(nostrPrivateKey) {
                "Rotate the group's shares once before adding an admin: the key's first generation is its ceremony's, and has no room for a new member"
            }
            ShareRefreshManager.proposeRefresh(database, localChatRoom, me, nostrPrivateKey, key)
        }
        val joinedEpoch = findActiveJoinedEpoch(localChatRoom, target)
            ?: findActiveJoinedEpoch(database.chatRoomDao().findChatRoomById(localChatRoom.chatRoom.id), target)
            ?: throw IllegalStateException("Cannot offer promotion without recorded membership epoch for ${target.take(8)}…")
        val targetIncarnation = requireNotNull(memberIncarnation(group, target, joinedEpoch)) { "They are not in the group any more" }
        val id = send(
            database,
            localChatRoom.chatRoom.id,
            me,
            PromotionEvents.OFFER,
            "",
            PromotionEvents.offerTags(
                chatRoomId = localChatRoom.chatRoom.id,
                target = target,
                memberIncarnation = targetIncarnation,
                offerEpoch = group.epoch,
            ),
        )
        announce(
            database, localChatRoom.chatRoom.id, me, ChatMessage.TYPE_ADMIN_OFFERED,
            if (rotatesFirst) "Asked ${nameOf(database, target)} to become an admin. The group's shares are rotated first"
            else "Asked ${nameOf(database, target)} to become an admin",
        )
        return id
    }

    /**
     * Stable identifier for [member]'s current MLS membership incarnation in [group]:
     * leaf index, leaf signature public key, and basic credential identity.
     *
     * Deliberately excludes the leaf's HPKE encryption key (`LeafNodeSource.COMMIT` rotates the
     * committer's own encryption key on every non-SelfRemove commit, so hashing the full TLS leaf
     * would falsely invalidate a member's legitimate pending promotion when they author an
     * unrelated commit). Same-leaf / same-key / identical-leaf-bytes remove-and-re-add replays are
     * blocked by `offer_epoch >= Participant.joinedEpoch` plus explicit `Remove`/`Add` proposal
     * detection in `GovernanceGate.commitMembershipDelta` (M2).
     */
    /**
     * Non-collidable identifier for [member]'s current MLS membership incarnation in [group]:
     * binds `Participant.joinedEpoch`, leaf index, leaf signature public key, and basic credential
     * identity (`v3`) so even a same-leaf / same-signature-key remove-and-re-add produces a
     * strictly distinct incarnation string while remaining invariant across `LeafNodeSource.COMMIT`
     * HPKE encryption-key rotations (M2).
     */
    internal fun memberIncarnation(group: MlsGroup, member: HexKey, joinedEpoch: Long): String? {
        if (AccountDevicesV1.isRequired(group.view().extensions)) {
            val hasLeaf = group.members().any { (_, leaf) ->
                (leaf.credential as? Credential.Basic)?.identity?.toHexKey()?.equals(member, ignoreCase = true) == true
            }
            return if (hasLeaf) "v3:account:$joinedEpoch:${member.lowercase()}" else null
        }
        return group.members().sortedBy { it.first }.firstNotNullOfOrNull { (leafIndex, leaf) ->
            val identity = (leaf.credential as? Credential.Basic)?.identity?.toHexKey()
            if (identity == member) {
                "v3:$joinedEpoch:$leafIndex:${leaf.signatureKey.toHexKey()}:$identity"
            } else {
                null
            }
        }
    }

    internal fun allMemberIncarnations(group: MlsGroup): Map<HexKey, String> =
        buildMap {
            val accountScoped = AccountDevicesV1.isRequired(group.view().extensions)
            for ((leafIndex, leaf) in group.members().sortedBy { it.first }) {
                val identity = (leaf.credential as? Credential.Basic)?.identity?.toHexKey() ?: continue
                if (!containsKey(identity)) {
                    val incarnation = if (accountScoped) {
                        "v2:account:${identity.lowercase()}"
                    } else {
                        "v2:$leafIndex:${leaf.signatureKey.toHexKey()}:$identity"
                    }
                    put(identity, incarnation)
                }
            }
        }

    private fun findActiveJoinedEpoch(room: LocalChatRoom?, member: HexKey): Long? =
        room?.localParticipants
            ?.firstOrNull { it.participant.participantPublicKey == member && it.participant.deletedAt == null }
            ?.participant
            ?.joinedEpoch

    /**
     * Permanently deletes any pending promotion offers and acceptances in [chatRoomId]
     * for members removed from the MLS group, so a later re-add cannot silently reuse
     * prior consent.
     */
    suspend fun invalidateForMembers(database: GizaDatabase, chatRoomId: String, removedMembers: Set<HexKey>) {
        if (removedMembers.isEmpty()) return
        val normalizedRemoved = removedMembers.map { it.lowercase() }.toSet()
        val events = database.marmotInnerEventDao().getByChatRoomAndKinds(
            chatRoomId,
            listOf(PromotionEvents.OFFER, PromotionEvents.ACCEPT),
        )
        val removedOfferIds = events
            .filter {
                it.kind == PromotionEvents.OFFER &&
                    PromotionEvents.value(it.tags, PromotionEvents.TARGET_TAG)?.lowercase() in normalizedRemoved
            }
            .map { it.id }
            .toSet()
        events.forEach { event ->
            val matchesRemovedOffer = event.id in removedOfferIds ||
                (event.kind == PromotionEvents.ACCEPT && (
                    event.publicKey.lowercase() in normalizedRemoved ||
                        PromotionEvents.value(event.tags, PromotionEvents.OFFER_TAG) in removedOfferIds
                    ))
            if (matchesRemovedOffer) {
                database.marmotInnerEventDao().deleteById(event.id)
            }
        }
    }

    private suspend fun deleteOfferAndAcceptances(database: GizaDatabase, chatRoomId: String, offerId: HexKey) {
        database.marmotInnerEventDao().deleteById(offerId)
        database.marmotInnerEventDao()
            .getByChatRoomAndKinds(chatRoomId, listOf(PromotionEvents.ACCEPT))
            .filter { PromotionEvents.value(it.tags, PromotionEvents.OFFER_TAG) == offerId }
            .forEach { database.marmotInnerEventDao().deleteById(it.id) }
    }

    private suspend fun resolveRoomAndGroupOrNull(
        database: GizaDatabase,
        chatRoomId: String,
    ): Pair<LocalChatRoom, MlsGroup>? {
        val room = database.chatRoomDao().findChatRoomById(chatRoomId) ?: return null
        val group = runCatching {
            (if (room.routings.isNotEmpty()) database.marmotEngine.groupFor(room.routingId) else null)
                ?: room.chatRoom.toMlsGroup()
        }.getOrNull() ?: return null
        return room to group
    }

    /**
     * Fail-closed MLS membership/tenure check for promotion offers (M2):
     * rejects whenever the live/persisted MLS group is unavailable, the target lacks an active
     * `Participant` row with a non-null `joinedEpoch`, `offer_epoch` is missing/malformed or
     * predates `joinedEpoch`, or `member_incarnation` does not match the member's current leaf
     * and tenure.
     */
    private fun isOfferValidForGroup(
        room: LocalChatRoom?,
        group: MlsGroup?,
        offer: MarmotInnerEvent,
        target: HexKey,
    ): Boolean {
        if (room == null || group == null) return false
        val joinedEpoch = findActiveJoinedEpoch(room, target) ?: return false
        val offerEpoch = PromotionEvents.value(offer.tags, PromotionEvents.OFFER_EPOCH_TAG)?.toLongOrNull()
            ?: return false
        if (offerEpoch < joinedEpoch) return false
        val currentV3 = memberIncarnation(group, target, joinedEpoch) ?: return false
        val offerIncarnation = PromotionEvents.value(offer.tags, PromotionEvents.MEMBER_INCARNATION_TAG)
            ?: return false
        return offerIncarnation == currentV3
    }

    private fun matchesCurrentIncarnation(
        group: MlsGroup,
        target: HexKey,
        joinedEpoch: Long,
        incarnationTag: String?,
    ): Boolean {
        if (incarnationTag == null) return false
        return incarnationTag == memberIncarnation(group, target, joinedEpoch)
    }

    /** An offer to [me] in [chatRoomId] that has not been answered, if there is one. */
    data class Offer(val id: HexKey, val from: HexKey)

    suspend fun pendingOffer(database: GizaDatabase, chatRoomId: String, me: HexKey): Offer? {
        val (room, group) = resolveRoomAndGroupOrNull(database, chatRoomId) ?: return null
        val events = database.marmotInnerEventDao().getByChatRoomAndKinds(chatRoomId, listOf(PromotionEvents.OFFER, PromotionEvents.ACCEPT))
        val answered = events.filter { it.kind == PromotionEvents.ACCEPT && it.publicKey == me }
            .mapNotNull { PromotionEvents.value(it.tags, PromotionEvents.OFFER_TAG) }
            .toSet()
        val offer = events.lastOrNull {
            it.kind == PromotionEvents.OFFER &&
                PromotionEvents.value(it.tags, PromotionEvents.TARGET_TAG) == me &&
                it.id !in answered &&
                isOfferValidForGroup(room, group, it, me)
        } ?: return null
        return Offer(offer.id, offer.publicKey)
    }

    /**
     * Who in [chatRoomId] has been offered admin, by anyone, and has not answered:
     * a second offer would only ask them twice. docs/member-row-actions.md, Phase 5.
     */
    suspend fun unansweredOfferTargets(database: GizaDatabase, chatRoomId: String): Set<HexKey> {
        val (room, group) = resolveRoomAndGroupOrNull(database, chatRoomId) ?: return emptySet()
        val events = database.marmotInnerEventDao().getByChatRoomAndKinds(chatRoomId, listOf(PromotionEvents.OFFER, PromotionEvents.ACCEPT))
        val answered = events.filter { it.kind == PromotionEvents.ACCEPT }
            .mapNotNull { accept -> PromotionEvents.value(accept.tags, PromotionEvents.OFFER_TAG)?.let { it to accept.publicKey } }
            .toSet()
        return events.filter { it.kind == PromotionEvents.OFFER }
            .mapNotNull { offer ->
                val target = PromotionEvents.value(offer.tags, PromotionEvents.TARGET_TAG) ?: return@mapNotNull null
                if (!isOfferValidForGroup(room, group, offer, target)) return@mapNotNull null
                target.takeIf { (offer.id to target) !in answered }
            }
            .toSet()
    }

    // ---- 2. the acceptance ---------------------------------------------------------------------------------------

    /**
     * Accepts [offerId], as [me], naming the ChillDKG host key that shares sent to
     * this device will be sealed to: derived from the account key, as a ceremony's is.
     */
    suspend fun accept(database: GizaDatabase, localChatRoom: LocalChatRoom, me: HexKey, nostrPrivateKey: ByteArray, offerId: HexKey) {
        val room = database.chatRoomDao().findChatRoomById(localChatRoom.chatRoom.id) ?: localChatRoom
        val group = (if (room.routings.isNotEmpty()) database.marmotEngine.groupFor(room.routingId) else null)
            ?: room.chatRoom.toMlsGroup()
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        val joinedEpoch = requireNotNull(findActiveJoinedEpoch(room, me)) {
            "This promotion offer cannot be accepted without recorded group membership epoch"
        }
        val currentIncarnation = requireNotNull(memberIncarnation(group, me, joinedEpoch)) {
            "You are no longer in this group"
        }
        val offer = checkNotNull(database.marmotInnerEventDao().getById(offerId)) {
            "Promotion offer $offerId was not found"
        }
        check(offer.kind == PromotionEvents.OFFER && offer.chatRoomId == localChatRoom.chatRoom.id) {
            "Promotion offer $offerId does not belong to this room"
        }
        check(PromotionEvents.value(offer.tags, PromotionEvents.TARGET_TAG) == me) {
            "This promotion offer is not addressed to your identity"
        }
        check(isOfferValidForGroup(room, group, offer, me)) {
            "This promotion offer is no longer valid for your current group membership"
        }
        val offerEpoch = checkNotNull(PromotionEvents.value(offer.tags, PromotionEvents.OFFER_EPOCH_TAG)?.toLongOrNull()) {
            "This promotion offer is missing a valid offer_epoch tag"
        }
        val host = ChillDkgRitualManager.deriveHostPublicKey(nostrPrivateKey).value.toHex()
        send(
            database,
            localChatRoom.chatRoom.id,
            me,
            PromotionEvents.ACCEPT,
            "",
            PromotionEvents.acceptTags(
                chatRoomId = localChatRoom.chatRoom.id,
                offerId = offerId,
                hostPublicKey = host,
                memberIncarnation = currentIncarnation,
                offerEpoch = offerEpoch,
            ),
        )
        announce(database, localChatRoom.chatRoom.id, me, ChatMessage.TYPE_ADMIN_OFFERED, "You accepted becoming an admin. The group signs it next")
    }

    // ---- stepping down, asked of another admin ---------------------------------------------------------------------

    /**
     * Asks, as [me], to stop being an admin of keyed room [localChatRoom]. An admin
     * cannot propose their own demotion there: the rotation that takes their share
     * away is started by the demotion's proposer, who has to keep a share. So the
     * request goes into the room, and [followStepDowns] on
     * [AdminGovernance.stepDownProposer]'s device proposes it, as that admin pressing
     * **Remove as admin** would. Nothing is committed here.
     */
    suspend fun requestStepDown(database: GizaDatabase, localChatRoom: LocalChatRoom, me: HexKey): HexKey {
        val group = database.marmotEngine.groupFor(localChatRoom.routingId)
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        check(me in group.currentAdminIdentities()) { "You're not an admin of this group" }
        check(AdminGovernance.stepDownProposer(group, me) != null) { "You're the only admin. Make someone else an admin first" }
        check(AdminGovernance.adminChangeHold(database, localChatRoom, me) == null) { AdminGovernance.ROTATION_PENDING_REFUSAL }
        val id = send(database, localChatRoom.chatRoom.id, me, PromotionEvents.STEP_DOWN, "", PromotionEvents.stepDownTags(localChatRoom.chatRoom.id))
        announce(database, localChatRoom.chatRoom.id, me, ChatMessage.TYPE_ADMIN_OFFERED, "You asked to step down as admin. The group signs it next")
        return id
    }

    /**
     * Takes up the step-down requests whose [AdminGovernance.stepDownProposer] is
     * [me]: proposes each one's demotion for the group's signature, through the same
     * `demote` an admin's own **Remove as admin** runs, so its rotation follows the
     * same way. Run by `GovernanceFollowThrough` whenever a request arrives, and on
     * start.
     *
     * A request is used once. The proposer's device drops it after proposing, or
     * after saying in the room why it could not; every device drops one whose
     * requester is no longer an admin, so a member made an admin again later is not
     * stepped down by what they asked the first time.
     *
     * @return how many demotions were proposed.
     */
    suspend fun followStepDowns(database: GizaDatabase, me: HexKey): Int {
        var proposed = 0
        database.marmotInnerEventDao().getByKinds(listOf(PromotionEvents.STEP_DOWN)).forEach { request ->
            val requester = request.publicKey
            val room = database.chatRoomDao().findChatRoomById(request.chatRoomId)
            val group = room?.let { database.marmotEngine.groupFor(it.routingId) }
            if (room == null || group == null || requester !in group.currentAdminIdentities()) {
                database.marmotInnerEventDao().deleteById(request.id)
                return@forEach
            }
            val proposer = AdminGovernance.stepDownDevice(group, requester)
            if (room.chatRoom.userPublicKey != me || proposer == null || proposer.account != me || proposer.leafIndex != group.leafIndex) return@forEach
            // Kept, not used up, while the room's shares are being rotated: taken up by
            // the first pass after the group signs the new ones (docs/admin-change-rotation.md, A7).
            if (AdminGovernance.adminChangeHold(database, room, me) != null) return@forEach

            val failure = runCatching { database.marmotOutboundDao().demote(room, requester) }.exceptionOrNull()
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            database.marmotInnerEventDao().deleteById(request.id)
            if (failure == null) {
                proposed++
                logger.i("Proposed ${requester.take(8)}…'s step-down in ${room.chatRoom.id}")
            } else {
                logger.w("Couldn't propose ${requester.take(8)}…'s step-down: ${failure.message}")
                announce(
                    database, room.chatRoom.id, me, ChatMessage.TYPE_CHANGE_NOT_APPLIED,
                    "Couldn't ask the group to remove ${nameOf(database, requester)} as admin, as they asked: ${failure.message}",
                )
            }
        }
        return proposed
    }

    // ---- 3. the proposal, by the device that offered ---------------------------------------------------------------

    /**
     * Whether [offer], accepted, can be proposed in [localChatRoom] now: not while the
     * shares are being rotated, which a first promotion starts itself (Phase 6 of
     * docs/admin-change-rotation.md), and not while the key is still at its
     * ceremony's generation. Still there with nothing running means the rotation
     * the offer started was abandoned or failed: the offer ends, said once, and is
     * dropped on this device, as a step-down request is once used.
     */
    suspend fun readyToPropose(database: GizaDatabase, localChatRoom: LocalChatRoom, me: HexKey, offer: MarmotInnerEvent): Boolean {
        val target = PromotionEvents.value(offer.tags, PromotionEvents.TARGET_TAG)
        val group = (if (localChatRoom.routings.isNotEmpty()) database.marmotEngine.groupFor(localChatRoom.routingId) else null)
            ?: localChatRoom.chatRoom.toMlsGroup()
            ?: return false
        val room = database.chatRoomDao().findChatRoomById(localChatRoom.chatRoom.id) ?: localChatRoom
        if (target == null || !isOfferValidForGroup(room, group, offer, target)) {
            announce(
                database, localChatRoom.chatRoom.id, me, ChatMessage.TYPE_CHANGE_NOT_APPLIED,
                "Couldn't make ${target?.let { nameOf(database, it) } ?: "them"} an admin: they are no longer in the group",
            )
            deleteOfferAndAcceptances(database, localChatRoom.chatRoom.id, offer.id)
            return false
        }
        if (target in group.currentAdminIdentities()) {
            deleteOfferAndAcceptances(database, localChatRoom.chatRoom.id, offer.id)
            return false
        }
        if (AdminGovernance.adminChangeHold(database, localChatRoom, me) != null) return false
        val key = FrostSigningManager.completedKey(database, localChatRoom.chatRoom.id, me) ?: return true
        if (ShareGenerations.active(database, key).generation >= 1) return true
        announce(
            database, localChatRoom.chatRoom.id, me, ChatMessage.TYPE_CHANGE_NOT_APPLIED,
            "Couldn't make ${nameOf(database, target)} an admin: the rotation it needed did not finish. Make them an admin again",
        )
        deleteOfferAndAcceptances(database, localChatRoom.chatRoom.id, offer.id)
        return false
    }

    /** This device's offers that have been accepted and not yet proposed, with their acceptance. */
    suspend fun acceptedOffers(database: GizaDatabase, me: HexKey): List<Pair<MarmotInnerEvent, MarmotInnerEvent>> {
        val events = database.marmotInnerEventDao().getByKinds(listOf(PromotionEvents.OFFER, PromotionEvents.ACCEPT))
        val proposed = database.governanceProposalDao().getAll()
            .filter { it.stage != GovernanceProposalStage.STALE }
            .mapNotNull { it.promotionOfferId }
            .toSet()
        val roomAndGroups = mutableMapOf<String, Pair<LocalChatRoom, MlsGroup>?>()
        return events.filter { it.kind == PromotionEvents.OFFER && it.publicKey == me && it.id !in proposed }.mapNotNull { offer ->
            val target = PromotionEvents.value(offer.tags, PromotionEvents.TARGET_TAG) ?: return@mapNotNull null
            val resolved = roomAndGroups.getOrPut(offer.chatRoomId) { resolveRoomAndGroupOrNull(database, offer.chatRoomId) }
                ?: return@mapNotNull null
            val (room, group) = resolved
            if (!isOfferValidForGroup(room, group, offer, target)) return@mapNotNull null
            val joinedEpoch = findActiveJoinedEpoch(room, target) ?: return@mapNotNull null
            val offerEpoch = PromotionEvents.value(offer.tags, PromotionEvents.OFFER_EPOCH_TAG)?.toLongOrNull()
                ?: return@mapNotNull null
            val acceptance = events.lastOrNull { accept ->
                if (accept.kind != PromotionEvents.ACCEPT || accept.chatRoomId != offer.chatRoomId || accept.publicKey != target) {
                    return@lastOrNull false
                }
                if (PromotionEvents.value(accept.tags, PromotionEvents.OFFER_TAG) != offer.id) return@lastOrNull false
                val acceptIncarnation = PromotionEvents.value(accept.tags, PromotionEvents.MEMBER_INCARNATION_TAG)
                if (!matchesCurrentIncarnation(group, target, joinedEpoch, acceptIncarnation)) {
                    return@lastOrNull false
                }
                val acceptEpoch = PromotionEvents.value(accept.tags, PromotionEvents.OFFER_EPOCH_TAG)?.toLongOrNull()
                acceptEpoch == offerEpoch
            } ?: return@mapNotNull null
            offer to acceptance
        }
    }

    /**
     * Proposes the promotion [offer] and [acceptance] agreed: one batch for the group
     * to sign, the change that makes the member an admin and the key state that binds
     * the next participant id to them, with that id's public share in the table.
     */
    suspend fun propose(
        database: GizaDatabase,
        localChatRoom: LocalChatRoom,
        me: HexKey,
        offer: MarmotInnerEvent,
        acceptance: MarmotInnerEvent,
    ): String {
        check(offer.kind == PromotionEvents.OFFER) { "Expected a promotion offer event" }
        check(offer.chatRoomId == localChatRoom.chatRoom.id) { "Promotion offer ${offer.id} does not belong to this room" }
        check(offer.publicKey == me) { "Only the admin who issued the promotion offer can propose it" }
        val target = checkNotNull(PromotionEvents.value(offer.tags, PromotionEvents.TARGET_TAG)) {
            "Promotion offer ${offer.id} names no target"
        }
        check(acceptance.kind == PromotionEvents.ACCEPT) { "Expected a promotion acceptance event" }
        check(acceptance.chatRoomId == localChatRoom.chatRoom.id) {
            "Promotion acceptance ${acceptance.id} does not belong to this room"
        }
        check(acceptance.publicKey == target) { "Promotion acceptance author does not match the offered target" }
        check(PromotionEvents.value(acceptance.tags, PromotionEvents.OFFER_TAG) == offer.id) {
            "Promotion acceptance does not reference this offer"
        }
        val host = requireNotNull(PromotionEvents.value(acceptance.tags, PromotionEvents.HOST_KEY_TAG)?.lowercase()?.takeIf { it.length == 66 }) {
            "The acceptance names no host key"
        }
        val group = (if (localChatRoom.routings.isNotEmpty()) database.marmotEngine.groupFor(localChatRoom.routingId) else null)
            ?: localChatRoom.chatRoom.toMlsGroup()
            ?: throw MarmotMissingChatGroupException("No live group for ${localChatRoom.chatRoom.id}")
        check(me in group.currentAdminIdentities()) { "Only an admin can make someone else one" }
        val room = database.chatRoomDao().findChatRoomById(localChatRoom.chatRoom.id) ?: localChatRoom
        val joinedEpoch = checkNotNull(findActiveJoinedEpoch(room, target)) {
            "This promotion offer lacks recorded membership epoch for the target member"
        }
        val currentIncarnation = memberIncarnation(group, target, joinedEpoch)
        check(currentIncarnation != null) { "They are not in the group any more" }
        check(isOfferValidForGroup(room, group, offer, target)) {
            "This promotion offer belongs to a prior membership of this member"
        }
        val acceptIncarnation = PromotionEvents.value(acceptance.tags, PromotionEvents.MEMBER_INCARNATION_TAG)
        check(matchesCurrentIncarnation(group, target, joinedEpoch, acceptIncarnation)) {
            "This promotion acceptance is missing or mismatched for the member's current MLS incarnation"
        }
        val offerEpoch = checkNotNull(PromotionEvents.value(offer.tags, PromotionEvents.OFFER_EPOCH_TAG)?.toLongOrNull()) {
            "This promotion offer carries a missing or malformed epoch tag"
        }
        val acceptEpoch = checkNotNull(PromotionEvents.value(acceptance.tags, PromotionEvents.OFFER_EPOCH_TAG)?.toLongOrNull()) {
            "This promotion acceptance carries a missing or malformed epoch tag"
        }
        check(acceptEpoch == offerEpoch) {
            "This promotion acceptance epoch does not match the offer"
        }
        check(target !in group.currentAdminIdentities()) { "They are already an admin" }
        val key = FrostSigningManager.completedKey(database, localChatRoom.chatRoom.id, me)
            ?: throw IllegalStateException("This device holds no share of the group's key")
        val shares = ShareGenerations.active(database, key)
        val table = requireNotNull(shares.publicShares) { "Generation ${shares.generation} has no public shares" }
        val binding = GroupKeyStateEvent.MemberBinding(table.size, target, host)
        val keyState = GroupKeyStateManager.generationTemplate(
            database, localChatRoom, key, refreshId = null, newBinding = binding, publicShares = extended(table, key.threshold),
        )
        val admins = group.currentAdminIdentities()
        return GovernanceManager.propose(
            database, localChatRoom, me,
            promotionOfferId = offer.id,
            alsoSign = listOf(keyState),
        ) { copy ->
            copy.proposeAppDataUpdate(AdminPolicyV1.COMPONENT_ID, AdminPolicyV1.ofHex(admins + target).encode())
        }
    }

    // ---- 4. the handover, once the change lands --------------------------------------------------------------------

    /** This device's promotions that have landed and not yet been handed over. */
    suspend fun handoversOwed(database: GizaDatabase): List<GovernanceProposal> =
        database.governanceProposalDao().getAll().filter { proposal ->
            proposal.promotionOfferId != null && (
                proposal.stage == GovernanceProposalStage.APPLIED ||
                    (proposal.stage == GovernanceProposalStage.PUBLISHED && (database.marmotEngine.groupFor(proposal.routingId)?.epoch ?: 0) > proposal.epoch)
                )
        }

    /**
     * Hands the new admin what they need to be enrolled: the table and roster of the
     * generation the group signs with, and the key state that binds their id, as the
     * group signed it. Marks [proposal] done.
     */
    suspend fun handover(database: GizaDatabase, proposal: GovernanceProposal, me: HexKey) {
        val offer = database.marmotInnerEventDao().getById(proposal.promotionOfferId ?: return) ?: return
        val target = PromotionEvents.value(offer.tags, PromotionEvents.TARGET_TAG) ?: return
        val content = handoverContent(database, proposal.chatRoomId, me) ?: return
        send(database, proposal.chatRoomId, me, PromotionEvents.HANDOVER, content, PromotionEvents.handoverTags(proposal.chatRoomId, target))
        database.governanceProposalDao().upsert(proposal.copy(stage = GovernanceProposalStage.DONE, updatedAt = Clock.System.now()))
    }

    /**
     * What a handover says about [chatRoomId]'s key, from this device: the table and
     * roster of the generation the group signs with, and the key state as the group
     * signed it. Null when this device holds no key for the room or no signed state.
     */
    suspend fun handoverContent(database: GizaDatabase, chatRoomId: String, me: HexKey): String? {
        val key = FrostSigningManager.completedKey(database, chatRoomId, me) ?: return null
        val shares = ShareGenerations.active(database, key)
        val table = shares.publicShares ?: return null
        val signedState = GroupKeyStateManager.signedEventFor(database, chatRoomId)?.toEvent() ?: return null
        return buildJsonObject {
            put("key", key.id)
            put("generation", shares.generation)
            put("threshold", key.threshold)
            put("thresholdPublicKey", requireNotNull(key.thresholdPublicKey))
            put("publicShares", buildJsonArray { table.forEach { add(JsonPrimitive(it.value.toHex())) } })
            put("roster", buildJsonArray {
                shares.roster.forEach { entry ->
                    add(buildJsonArray {
                        add(JsonPrimitive(entry.participantId)); add(JsonPrimitive(entry.memberPublicKey))
                        add(JsonPrimitive(entry.hostPublicKey)); add(JsonPrimitive(entry.standing.name))
                    })
                }
            })
            put("keyState", signedState.toJson())
        }.toString()
    }

    // ---- 5. the new admin's device ----------------------------------------------------------------------------------

    internal suspend fun ensureAdminsReady(database: GizaDatabase) {
        if (RoomAdmins.override == null) {
            runCatching { database.marmotEngine.ensureRestored() }
        }
    }

    internal suspend fun currentAdminsForHandover(database: GizaDatabase, chatRoomId: String): Set<HexKey>? {
        RoomAdmins.of(database, chatRoomId)?.let { return it.admins.map { k -> k.lowercase() }.toSet() }
        val group = resolveRoomAndGroupOrNull(database, chatRoomId)?.second ?: return null
        return group.currentAdminIdentities().map { it.lowercase() }.toSet()
    }

    /** Handovers to [me] this device has not acted on: no active enrollment of its own for that (key, generation, id) yet. */
    suspend fun handoversToMe(database: GizaDatabase, me: HexKey): List<MarmotInnerEvent> =
        database.marmotInnerEventDao().getByKinds(listOf(PromotionEvents.HANDOVER)).filter { handover ->
            val normalizedMe = me.lowercase()
            if (PromotionEvents.value(handover.tags, PromotionEvents.TARGET_TAG)?.lowercase() != normalizedMe ||
                handover.publicKey.equals(normalizedMe, ignoreCase = true)
            ) {
                return@filter false
            }
            val currentAdmins = currentAdminsForHandover(database, handover.chatRoomId) ?: return@filter false
            if (handover.publicKey.lowercase() !in currentAdmins || normalizedMe !in currentAdmins) {
                return@filter false
            }
            runCatching {
                val json = Json.parseToJsonElement(handover.content).jsonObject
                val keyId = json["key"]!!.jsonPrimitive.content
                val generation = json["generation"]!!.jsonPrimitive.int
                val newId = json["publicShares"]!!.jsonArray.size - 1
                keyId to (generation to newId)
            }.getOrNull()?.let { (keyId, genAndId) ->
                val (generation, newId) = genAndId
                database.shareRepairDao().getSessionsForKey(keyId, normalizedMe).none {
                    it.targetPublicKey.equals(normalizedMe, ignoreCase = true) &&
                        it.generation == generation &&
                        it.targetId == newId &&
                        it.stage != ShareRepairStage.FAILED
                }
            } == true
        }

    /**
     * Takes [handover] as the new admin: checks it against the room's own signature,
     * files what it says -- this device's record of the key, its table and roster,
     * and the signed key state -- and asks to be enrolled at its id. Nothing in it is
     * taken on the sender's word: the key state has to be one the room signed and
     * that derives the room, the table has to hash to what it names, and it has to
     * bind every roster entry (both established holders and the new id) from signed state.
     */
    suspend fun takeHandover(database: GizaDatabase, localChatRoom: LocalChatRoom, me: HexKey, nostrPrivateKey: ByteArray, handover: MarmotInnerEvent) {
        val normalizedMe = me.lowercase()
        if (handover.publicKey.equals(normalizedMe, ignoreCase = true)) {
            logger.w("Refusing a self-issued handover in ${localChatRoom.chatRoom.id}")
            announce(database, localChatRoom.chatRoom.id, me, ChatMessage.TYPE_CHANGE_NOT_APPLIED, "Couldn't take a share of the group's key: self-handover is not allowed")
            return
        }
        val currentAdmins = currentAdminsForHandover(database, localChatRoom.chatRoom.id)
        if (currentAdmins == null || handover.publicKey.lowercase() !in currentAdmins || normalizedMe !in currentAdmins) {
            logger.w("Refusing an unauthorized handover in ${localChatRoom.chatRoom.id}")
            announce(database, localChatRoom.chatRoom.id, me, ChatMessage.TYPE_CHANGE_NOT_APPLIED, "Couldn't take a share of the group's key: its sender or recipient is not a current admin")
            return
        }
        val json = Json.parseToJsonElement(handover.content).jsonObject
        val keyId = json["key"]!!.jsonPrimitive.content
        val generation = json["generation"]!!.jsonPrimitive.int
        val threshold = json["threshold"]!!.jsonPrimitive.int
        val thresholdPublicKey = json["thresholdPublicKey"]!!.jsonPrimitive.content
        val table = json["publicShares"]!!.jsonArray.map { PublicKey(ByteVector(it.jsonPrimitive.content.hexToByteArray())) }
        val roster = (json["roster"] as JsonArray).map { row ->
            val cells = row.jsonArray
            KeyShareMember(
                dkgSessionId = keyId,
                userPublicKey = me,
                generation = generation,
                participantId = cells[0].jsonPrimitive.int,
                memberPublicKey = cells[1].jsonPrimitive.content.lowercase(),
                hostPublicKey = cells[2].jsonPrimitive.content.lowercase(),
                standing = ShareStanding.valueOf(cells[3].jsonPrimitive.content),
            )
        }
        val keyStateEvent = Event.fromJson(json["keyState"]!!.jsonPrimitive.content)
        val myHost = ChillDkgRitualManager.deriveHostPublicKey(nostrPrivateKey).value.toHex()
        val newId = table.size - 1
        val newEntry = roster.getOrNull(newId)

        val state = GroupKeyStateManager.stateFrom(localChatRoom.chatRoom.id, keyStateEvent)?.keyState
        val signedGen = GroupKeyStateEvent.parseShareGeneration(keyStateEvent.tags).getOrNull()
        val signedBindings = signedGen?.bindings.orEmpty().associateBy { it.participantId }
        val signedRetired = signedGen?.retiredIds.orEmpty().toSet()
        val binding = signedBindings[newId]
        val existingGen = database.keyShareDao().getGeneration(keyId, me, generation)
        val establishedAuthenticated = existingGen != null || (0 until newId).all { id ->
            val entry = roster.getOrNull(id) ?: return@all false
            val signedBinding = signedBindings[id] ?: return@all false
            val standingValid = if (id in signedRetired) {
                entry.standing == ShareStanding.RETIRED
            } else {
                entry.standing == ShareStanding.LIVE || entry.standing == ShareStanding.STALE
            }
            entry.memberPublicKey.equals(signedBinding.memberPublicKey, ignoreCase = true) &&
                entry.hostPublicKey.equals(signedBinding.hostPublicKey, ignoreCase = true) &&
                standingValid
        }
        val refusal = when {
            state == null -> "its key state is not one this room signed"
            state.dkgSessionId != keyId || state.generation != generation -> "its key state is for another key or generation"
            !state.thresholdPublicKey.equals(thresholdPublicKey, ignoreCase = true) -> "its key is not the room's"
            ShareGenerations.publicSharesHash(table) != state.publicSharesHash -> "its table is not the one the group signed"
            binding == null || !binding.memberPublicKey.equals(normalizedMe, ignoreCase = true) ||
                !binding.hostPublicKey.equals(myHost, ignoreCase = true) -> "the group did not bind the new id to this device"
            roster.map { it.participantId } != table.indices.toList() -> "its roster does not match its table"
            newEntry == null || !newEntry.memberPublicKey.equals(binding.memberPublicKey, ignoreCase = true) ||
                !newEntry.hostPublicKey.equals(binding.hostPublicKey, ignoreCase = true) || newEntry.standing != ShareStanding.STALE ->
                "its new roster entry does not match the signed binding"
            !establishedAuthenticated -> "its established roster entries are not authenticated by the signed key state"
            else -> null
        }
        if (refusal != null) {
            logger.w("Refusing a handover in ${localChatRoom.chatRoom.id}: $refusal")
            announce(database, localChatRoom.chatRoom.id, me, ChatMessage.TYPE_CHANGE_NOT_APPLIED, "Couldn't take a share of the group's key: $refusal")
            return
        }

        val now = Clock.System.now()
        val repairSessionId = RandomInstance.bytes(32).toHex()
        val repairTargetLeadership = DeviceCeremonyLeadership.pinShareRepairTargetLeaderIfUnset(
            database = database,
            userPublicKey = me,
            keyId = keyId,
            repairSessionId = repairSessionId,
        )
        ensureAdminsReady(database)
        val accepted = database.marmotEngine.withStateTransition {
            val adminsNow = currentAdminsForHandover(database, localChatRoom.chatRoom.id)
            if (adminsNow == null || handover.publicKey.lowercase() !in adminsNow || normalizedMe !in adminsNow) {
                return@withStateTransition false
            }
            val key = database.withWriteTransaction {
                val key = database.dkgSessionDao().getSessionById(keyId, me) ?: DkgSession(
                    id = keyId,
                    chatRoomId = localChatRoom.chatRoom.id,
                    coordinatorPublicKey = handover.publicKey,
                    userPublicKey = me,
                    threshold = threshold,
                    participantCount = newId,
                    stage = DkgRitualStage.COMPLETE,
                    hostPublicKey = myHost,
                    round1Random = "00".repeat(32),
                    round2AuxRandom = "00".repeat(32),
                    thresholdPublicKey = thresholdPublicKey,
                ).also { database.dkgSessionDao().upsert(it) }
                val currentGen = database.keyShareDao().getGeneration(keyId, me, generation)
                if (currentGen == null) {
                    database.keyShareDao().upsert(
                        KeyShareGeneration(
                            dkgSessionId = keyId,
                            userPublicKey = me,
                            generation = generation,
                            secretShare = null,
                            publicShares = table.joinToString(",") { it.value.toHex() },
                            state = ShareGenerationState.ACTIVE,
                            activatedAt = now,
                        )
                    )
                    database.keyShareDao().insertIfAbsent(roster)
                } else {
                    val existingSize = currentGen.publicShares?.split(",")?.count { it.isNotBlank() } ?: 0
                    if (existingSize < table.size) {
                        database.keyShareDao().upsert(
                            currentGen.copy(
                                publicShares = table.joinToString(",") { it.value.toHex() },
                                updatedAt = now,
                            )
                        )
                    }
                    database.keyShareDao().insertIfAbsent(
                        listOf(
                            KeyShareMember(
                                dkgSessionId = keyId,
                                userPublicKey = me,
                                generation = generation,
                                participantId = newId,
                                memberPublicKey = me,
                                hostPublicKey = myHost,
                                standing = ShareStanding.STALE,
                            )
                        )
                    )
                }
                GroupKeyStateManager.record(database, localChatRoom.chatRoom.id, keyStateEvent)
                if (repairTargetLeadership.isLeader) {
                    ShareRepairManager.requestRepairLocked(
                        database = database,
                        localChatRoom = localChatRoom,
                        userPublicKey = me,
                        nostrPrivateKey = nostrPrivateKey,
                        key = key,
                        targetId = newId,
                        nParticipants = newId,
                        sessionId = repairSessionId,
                    )
                }
                key
            }
            key != null
        }
        if (!accepted) {
            logger.w("Refusing an unauthorized handover in ${localChatRoom.chatRoom.id}")
            announce(database, localChatRoom.chatRoom.id, me, ChatMessage.TYPE_CHANGE_NOT_APPLIED, "Couldn't take a share of the group's key: its sender or recipient is not a current admin")
            return
        }
    }

    /**
     * Defense-in-depth catch-up for existing admins: a [PromotionEvents.HANDOVER] carries
     * the group-signed [GroupKeyStateEvent] (`keyState`). If this device missed or dropped
     * the pre-commit `30324` signature for that key state, verify and record it from the
     * handover so this device's public-share table and roster include the newly enrolled id
     * and can answer their repair request.
     */
    suspend fun applyPeerHandoverKeyStates(database: GizaDatabase, me: HexKey) {
        database.marmotInnerEventDao().getByKinds(listOf(PromotionEvents.HANDOVER)).forEach { handover ->
            if (handover.publicKey == me) return@forEach
            if (PromotionEvents.value(handover.tags, PromotionEvents.TARGET_TAG) == me) return@forEach
            val keyStateJson = runCatching {
                Json.parseToJsonElement(handover.content).jsonObject["keyState"]?.jsonPrimitive?.content
            }.getOrNull() ?: return@forEach
            val keyStateEvent = Event.fromJsonOrNull(keyStateJson) ?: return@forEach
            val candidate = GroupKeyStateManager.stateFrom(handover.chatRoomId, keyStateEvent)?.keyState ?: return@forEach
            val known = database.groupKeyStateDao().getByChatRoomId(handover.chatRoomId)
            if (known != null) {
                val knownGen = known.generation ?: 0
                val newGen = candidate.generation ?: 0
                if (knownGen > newGen || (knownGen == newGen && known.announcedAt >= candidate.announcedAt)) {
                    return@forEach
                }
            }
            GroupKeyStateManager.record(database, handover.chatRoomId, keyStateEvent)
        }
    }

    // ---- plumbing ----------------------------------------------------------------------------------------------------

    /** Puts an inner event on the outbound queue, as every manager's messages go. Returns its id. */
    private suspend fun send(database: GizaDatabase, chatRoomId: String, me: HexKey, kind: Int, content: String, tags: Array<Array<String>>): HexKey {
        val createdAt = Clock.System.now().epochSeconds
        val id = EventHasher.hashId(pubKey = me, createdAt = createdAt, kind = kind, tags = tags, content = content)
        database.marmotInnerEventDao().upsert(
            MarmotInnerEvent(
                id = id, publicKey = me, kind = kind, createdAt = Instant.fromEpochSeconds(createdAt),
                tags = tags, content = content, chatRoomId = chatRoomId,
            )
        )
        return id
    }

    private suspend fun announce(database: GizaDatabase, chatRoomId: String, me: HexKey, type: String, content: String) {
        database.chatMessageDao().upsert(
            ChatMessage(
                content = content, messageType = type, chatRoomId = chatRoomId, senderPublicKey = me,
                isUserMessage = true, giftWrapPayloadId = null, marmotGroupEventId = null, marmotInnerEventId = null,
                createdAt = Clock.System.now(),
            )
        )
    }

    private suspend fun nameOf(database: GizaDatabase, publicKey: HexKey): String =
        database.profileDao().getProfileByPublicKey(publicKey)?.humanReadableNameOrPubkey() ?: publicKey.take(8)
}
