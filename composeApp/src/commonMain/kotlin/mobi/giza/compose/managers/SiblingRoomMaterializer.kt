package mobi.giza.compose.managers

import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.appComponents.DeviceRosterRules
import com.vitorpamplona.marmot.groups.MarmotGroupPolicy
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageRelayListEvent
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip17Dm.settings.DmRelayListEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import kotlin.time.Clock
import mobi.giza.compose.database.GENESIS_AT
import mobi.giza.compose.database.GizaDatabase
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.MarmotRouting
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.NostrEvent
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.nostr.DmRelayRouting
import mobi.giza.compose.nostr.MemberProfileSync
import mobi.giza.compose.nostr.Relays

/**
 * Materializes a sibling-Welcome-joined current-profile chat room into Giza's ordinary room tables
 * before [RoutedMlsGroupStateStore] finishes persisting it, keeping ordinary rooms out of
 * [mobi.giza.compose.database.model.MarmotDeviceGroupState].
 */
object SiblingRoomMaterializer {
    private val logger = Logger.withTag("SiblingRoomMaterializer")
    private const val SYNTHETIC_ANCHOR_KIND = -1
    private val SYNTHETIC_ANCHOR_PUBKEY = "0".repeat(64)

    internal fun isDeviceGroupMlsState(stateBytes: ByteArray): Boolean = runCatching {
        val state = MlsGroupState.decodeTls(stateBytes)
        DeviceRosterRules.rosterOf(state.groupContext.extensions) != null
    }.getOrDefault(false)

    suspend fun materialize(
        database: GizaDatabase,
        ownerPublicKey: String,
        routingId: String,
        stateBytes: ByteArray,
    ): Boolean {
        val normalizedOwner = ownerPublicKey.lowercase()
        val normalizedRoutingId = routingId.lowercase()
        val mlsState = MlsGroupState.decodeTls(stateBytes)
        val group = MlsGroup.restore(mlsState, MarmotGroupPolicy)
        if (DeviceRosterRules.rosterOf(group.view().extensions) != null) {
            return false
        }
        val currentState = group.currentGroupState()
        if (currentState == null || !currentState.isCurrentProfile) {
            logger.w("Refusing sibling room $normalizedRoutingId: not a current-profile group")
            return false
        }
        val actualRoutingId = group.routingId().lowercase()
        if (actualRoutingId != normalizedRoutingId) {
            logger.w("Refusing sibling room: routing id mismatch ($actualRoutingId vs $normalizedRoutingId)")
            return false
        }
        val roomId = group.roomId()
        if (ConfederationFormation.isConfederation(database, roomId)) {
            logger.w("Refusing sibling room $roomId: confederations have no chat room")
            return false
        }

        val ownerProfile = database.profileDao().getProfileByPublicKey(normalizedOwner)
        val anchorEventId = EventHasher.hashId(
            pubKey = SYNTHETIC_ANCHOR_PUBKEY,
            createdAt = GENESIS_AT.epochSeconds,
            kind = SYNTHETIC_ANCHOR_KIND,
            tags = emptyArray(),
            content = "giza:placeholder-profile-anchor:$normalizedOwner",
        )

        val existingRoom = database.chatRoomDao().findChatRoomById(roomId)
        if (existingRoom != null && !existingRoom.chatRoom.userPublicKey.equals(normalizedOwner, ignoreCase = true)) {
            logger.w("Refusing sibling room $roomId: owned by another profile")
            return false
        }

        val relayHint = group.roomRelays().firstOrNull()
        val rawParticipants = Participant.fromMlsGroup(
            mlsGroup = group,
            nostrGroupId = roomId,
            relayHint = relayHint,
        )
        val deduplicatedParticipants = rawParticipants.distinctBy { it.participantPublicKey.lowercase() }
        val now = Clock.System.now()
        val profileKeysToSync = linkedSetOf<String>()
        var anchorEnsured = false

        suspend fun ensureSyntheticAnchor() {
            if (anchorEnsured) return
            database.nostrEventDao().insert(
                NostrEvent(
                    id = anchorEventId,
                    pubKey = SYNTHETIC_ANCHOR_PUBKEY,
                    kind = SYNTHETIC_ANCHOR_KIND,
                    tags = emptyArray(),
                    content = "{}",
                    sig = "",
                    createdAt = GENESIS_AT,
                ),
            )
            anchorEnsured = true
        }

        database.withMonotonicStateAdvance {
            if (ownerProfile == null) {
                ensureSyntheticAnchor()
                database.profileDao().insertPlaceholderProfile(
                    Profile(
                        displayName = "LOADING...",
                        publicKey = normalizedOwner,
                        createdAt = GENESIS_AT,
                        nostrEventId = anchorEventId,
                    ),
                )
            } else if (ownerProfile.createdAt == GENESIS_AT && ownerProfile.nostrEventId != anchorEventId) {
                ensureSyntheticAnchor()
                database.profileDao().reanchorPlaceholderProfile(
                    publicKey = ownerProfile.publicKey,
                    genesisAt = GENESIS_AT,
                    anchorEventId = anchorEventId,
                )
            }

            if (existingRoom == null) {
                database.chatRoomDao().upsert(
                    ChatRoom(
                        id = roomId,
                        userPublicKey = normalizedOwner,
                        subject = group.roomName()?.let(MarmotGroupName::bare),
                        description = group.roomDescription(),
                        initialGiftWrapPayloadId = null,
                        createdAt = now,
                        joinedGroupAt = now,
                        mlsGroupState = stateBytes.toHex(),
                    ),
                )
            } else {
                database.chatRoomDao().updateMlsGroupState(roomId, stateBytes.toHex())
            }

            database.marmotRoutingDao().upsert(
                MarmotRouting(
                    routingId = normalizedRoutingId,
                    chatRoomId = roomId,
                ),
            )

            val existingActiveKeys = existingRoom?.localParticipants
                ?.filter { it.participant.deletedAt == null }
                ?.mapTo(hashSetOf()) { it.participant.participantPublicKey.lowercase() }
                .orEmpty()

            val newParticipants = mutableListOf<Participant>()
            for (participant in deduplicatedParticipants) {
                val key = participant.participantPublicKey.lowercase()
                val existingProfile = database.profileDao().getProfileByPublicKey(participant.participantPublicKey)
                if (existingProfile == null || existingProfile.createdAt == GENESIS_AT) {
                    if (existingProfile == null) {
                        ensureSyntheticAnchor()
                        database.profileDao().insertPlaceholderProfile(
                            Profile(
                                displayName = "LOADING...",
                                publicKey = participant.participantPublicKey,
                                createdAt = GENESIS_AT,
                                nostrEventId = anchorEventId,
                            ),
                        )
                    } else if (existingProfile.nostrEventId != anchorEventId) {
                        ensureSyntheticAnchor()
                        database.profileDao().reanchorPlaceholderProfile(
                            publicKey = existingProfile.publicKey,
                            genesisAt = GENESIS_AT,
                            anchorEventId = anchorEventId,
                        )
                    }
                    profileKeysToSync += participant.participantPublicKey
                } else if (!key.equals(normalizedOwner, ignoreCase = true)) {
                    val candidates = database.nostrEventDao().getNostrEventsByPublicKeyAndKind(
                        publicKey = key,
                        kind = DmRelayListEvent.KIND,
                    )
                    if (DmRelayRouting.extractVerifiedEvent(candidates, key) == null) {
                        profileKeysToSync += participant.participantPublicKey
                    }
                }
                if (key !in existingActiveKeys) {
                    newParticipants += participant
                }
            }

            if (newParticipants.isNotEmpty()) {
                database.participantDao().upsert(newParticipants)
            }
            AdminFlags.reconcile(database = database, chatRoomId = roomId, mlsGroup = group)
            GroupKeyStateManager.adopt(database = database, chatRoomId = roomId)
        }

        if (profileKeysToSync.isNotEmpty()) {
            val relayUrls = (Relays.DefaultDMRelayList.map { it.url } + group.roomRelays())
                .distinct()
            profileKeysToSync.forEach { pubkey ->
                val filter = SynchronizationFilter(
                    authors = arrayOf(pubkey),
                    kinds = arrayOf(
                        MetadataEvent.KIND,
                        DmRelayListEvent.KIND,
                        KeyPackageEvent.KIND,
                        AdvertisedRelayListEvent.KIND,
                        KeyPackageRelayListEvent.KIND,
                    ),
                )
                database.negentropySynchronizeRequestDao().insert(
                    relayUrls.map { relayUrl ->
                        NegentropySynchronizeRequest(
                            id = NegentropySynchronizeRequest.computeId(relayUrl, filter),
                            purpose = "synchronization",
                            synchronizationFilter = filter,
                            relayURL = relayUrl,
                            level = 0,
                        )
                    },
                )
            }
            database.synchronizeNostrEventRequestDao().insert(
                MemberProfileSync.profileRequests(profileKeysToSync.toList()),
            )
        }

        return true
    }
}
