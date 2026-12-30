package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.crypto.confederation.ConfederationKeyState
import fr.acinq.bitcoin.crypto.confederation.ConfederationRoster
import fr.acinq.bitcoin.crypto.confederation.ConfederationTransition
import fr.acinq.bitcoin.utils.Either
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.Confederation
import mobi.giza.compose.database.model.ConfederationCeremony
import mobi.giza.compose.database.model.ConfederationMember
import mobi.giza.compose.nostr.confederation.ConfederationRosterBuilder.Plan
import kotlin.time.Clock

/**
 * What a finished key ceremony leaves on a device: the confederation, kept as upstream's canonical
 * descriptors and this device's recovery packages (docs/confederation.md, Phase 12).
 */
object ConfederationFormation {
    private val logger = Logger.withTag("ConfederationFormation")

    internal var afterConfederationWriteForTest: ((ConfederationCeremony) -> Unit)? = null

    /**
     * The id a confederation's key derives, which is the npub it signs as (D10): the same function as
     * every keyed room's id, though it names no room (docs/confederation-room-removal.md, D1).
     */
    fun idOf(publicKey: HexKey): HexKey = SharedKeyDerivation.marmotGroupId("02$publicKey")

    /**
     * Whether [id] is a confederation this device knows, by record or by a charter it signed: an id
     * nothing may make a room under, nor join one (docs/confederation-room-removal.md, D11).
     */
    suspend fun isConfederation(database: GizaDatabase, id: HexKey): Boolean =
        database.confederationCeremonyDao().getConfederation(id) != null ||
            database.confederationDao().getChartersOf(id).isNotEmpty()

    /**
     * Files the confederation a completed [ceremony] made, once. The genesis is checked against
     * the key state before anything is written -- `ConfederationTransition.fromData` verifies
     * every role's host signature over it -- so a row here is a confederation every role
     * certified, not one this device was told about.
     */
    suspend fun onComplete(database: GizaDatabase, ceremony: ConfederationCeremony, plan: Plan, roster: ConfederationRoster): Confederation? {
        val keyStateHex = ceremony.keyState ?: return null
        val genesisHex = ceremony.genesis ?: return null
        val packages = ceremony.recoveryPackages ?: return null
        val keyState = (ConfederationKeyState.fromData(ByteVector(keyStateHex), roster) as? Either.Right)?.value ?: return null
        val genesis = (ConfederationTransition.fromData(ByteVector(genesisHex), null, keyState) as? Either.Right)?.value ?: run {
            logger.e("Ceremony ${ceremony.id}: the genesis does not verify against its key state; not filing it")
            return null
        }
        val publicKey = keyState.publicKey.value.toHex()
        val confederation = Confederation(
            id = idOf(publicKey),
            publicKey = publicKey,
            proposalId = plan.proposal.id,
            ceremonyId = ceremony.id,
            name = plan.proposal.name,
            roster = roster.data.toHex(),
            keyState = keyStateHex,
            genesis = genesis.data.toHex(),
            configSeq = roster.configSeq.toLong(),
            rosterHash = roster.hash.toHex(),
            keyStateHash = keyState.hash.toHex(),
            recoveryPackages = packages,
        )
        val known = database.confederationCeremonyDao().getConfederation(confederation.id) != null
        database.confederationCeremonyDao().upsertConfederation(confederation)
        afterConfederationWriteForTest?.invoke(ceremony)
        database.confederationCeremonyDao().insertMembers(plan.groups.map { ConfederationMember(confederation.id, it) })

        if (!known) {
            // A line in each of this device's own member groups' rooms. Written here, by an admin's
            // device for itself: members who are not admins took no part, and hear of it only from
            // a confederation statement the confederation signs (Part C).
            plan.groups.forEach { group ->
                if (database.chatRoomDao().findChatRoomById(group) == null) return@forEach
                database.chatMessageDao().upsert(
                    ChatMessage(
                        senderPublicKey = plan.proposal.proposingGroup,
                        isUserMessage = false,
                        giftWrapPayloadId = null,
                        marmotGroupEventId = null,
                        marmotInnerEventId = null,
                        chatRoomId = group,
                        content = "This group is part of the confederation ${ConfederationName.display(plan.proposal.name)}, now formed",
                        messageType = ChatMessage.TYPE_CONFEDERATION_FORMED,
                        createdAt = Clock.System.now(),
                    )
                )
            }
        }
        logger.i("Filed confederation ${confederation.id.take(12)} (${plan.proposal.name})")
        return confederation
    }

    /**
     * Whether [confederation]'s stored descriptors still read and certify its own key, and its id
     * is the room that key derives: what a device checks before it takes the room for this
     * confederation's (Phase 13).
     */
    fun verifies(confederation: Confederation): Boolean = runCatching {
        val roster = (ConfederationRoster.fromData(ByteVector(confederation.roster)) as Either.Right).value
        val keyState = (ConfederationKeyState.fromData(ByteVector(confederation.keyState), roster) as Either.Right).value
        ConfederationTransition.fromData(ByteVector(confederation.genesis), null, keyState) is Either.Right &&
            keyState.publicKey.value.toHex() == confederation.publicKey &&
            idOf(confederation.publicKey) == confederation.id
    }.getOrDefault(false)
}
