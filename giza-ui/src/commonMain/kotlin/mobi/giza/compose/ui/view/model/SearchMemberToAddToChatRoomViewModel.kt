package mobi.giza.compose.ui.view.model

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import co.touchlab.kermit.Logger
import com.vitorpamplona.marmot.groups.currentGroupState
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.SearchMemberToAddToChatRoomUIState

class SearchMemberToAddToChatRoomViewModel(
    val chatRoomId: String,
    val activeUserPublicKey: HexKey,
    val relayHint: String?,
    initialSearchMemberToAddToChatRoomUIState: SearchMemberToAddToChatRoomUIState,
    val nostrRepository: NostrRepository,
    val chatRepository: ChatRepository
) : ViewModel() {

    var searchMemberToAddToChatRoomUIState: SearchMemberToAddToChatRoomUIState by mutableStateOf(
        initialSearchMemberToAddToChatRoomUIState
    )
        private set

    var searchQuery by mutableStateOf("")
        private set

    var readyOnly by mutableStateOf(false)
        private set

    var searchResults by mutableStateOf<List<Profile>>(emptyList())
        private set

    private var directLookupKey: HexKey? = null
    private var excludedKeys: Set<HexKey> = setOf(activeUserPublicKey.lowercase())
    private var searchJob: Job? = null

    private val logger = Logger.withTag(TAG)

    val isActionPending: MutableState<Boolean> = mutableStateOf(false)

    fun toggleReadyOnly() {
        readyOnly = !readyOnly
    }

    fun clearReadyOnly() {
        readyOnly = false
    }

    fun visibleContacts(loaded: SearchMemberToAddToChatRoomUIState.Loaded): List<Profile> {
        val base = if (searchQuery.isNotBlank()) searchResults else loaded.contacts
        if (!readyOnly) return base
        val direct = directLookupKey
        return base.filter { profile ->
            val key = profile.publicKey.lowercase()
            key in loaded.keyPackagePublicKeys || (direct != null && key == direct)
        }
    }

    fun updateSearchQuery(query: String) {
        searchQuery = query
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            directLookupKey = null
            searchResults = emptyList()
            return
        }

        val loaded = searchMemberToAddToChatRoomUIState as? SearchMemberToAddToChatRoomUIState.Loaded
        val loadedContacts = loaded?.contacts.orEmpty()
        val recentKeys = loaded?.recentChatPublicKeys.orEmpty()
        val readyKeys = loaded?.keyPackagePublicKeys.orEmpty()
        val excluded = excludedKeys

        searchJob = viewModelScope.launch(Dispatchers.IO) {
            val found = linkedMapOf<HexKey, Profile>()
            var resolvedDirect: HexKey? = null

            val parsedHex = SelectChatRoomMembersViewModel.parsePubkeyHexOrNull(trimmed)?.lowercase()
            if (parsedHex != null && parsedHex !in excluded) {
                resolvedDirect = parsedHex
                val existing = runCatching { nostrRepository.getProfileWithPublicKey(parsedHex) }.getOrNull()
                val resolved = existing ?: Profile(
                    publicKey = parsedHex,
                    nostrEventId = "",
                )
                found[parsedHex] = resolved
                if (parsedHex !in readyKeys || existing == null) {
                    scheduleProfileAndKeyPackageSync(parsedHex, includeMetadata = existing == null)
                }
            }

            runCatching { nostrRepository.filterProfiles(trimmed) }
                .getOrNull()
                .orEmpty()
                .mapNotNull { it.profile }
                .filterNot { it.publicKey.lowercase() in excluded }
                .forEach { profile ->
                    val keyLower = profile.publicKey.lowercase()
                    if (keyLower !in found) {
                        found[keyLower] = profile
                    }
                }

            val lower = trimmed.lowercase()
            loadedContacts
                .filter { profile ->
                    val keyLower = profile.publicKey.lowercase()
                    if (keyLower in excluded) return@filter false
                    val npub = runCatching { profile.publicKey.hexToByteArray().toNpub().lowercase() }.getOrNull()
                    profile.displayName?.lowercase()?.contains(lower) == true ||
                        profile.userName?.lowercase()?.contains(lower) == true ||
                        profile.nip05?.lowercase()?.contains(lower) == true ||
                        profile.about?.lowercase()?.contains(lower) == true ||
                        keyLower.contains(lower) ||
                        (npub != null && npub.contains(lower))
                }
                .forEach { profile ->
                    val keyLower = profile.publicKey.lowercase()
                    if (keyLower !in found) {
                        found[keyLower] = profile
                    }
                }

            val directProfile = resolvedDirect?.let { found.remove(it) }
            val ranked = rankInviteCandidates(
                contacts = found.values.toList(),
                recentChatPublicKeys = recentKeys,
                keyPackagePublicKeys = readyKeys,
            )
            val ordered = if (directProfile != null) listOf(directProfile) + ranked else ranked

            if (!isActive) return@launch
            directLookupKey = resolvedDirect
            searchResults = ordered
        }
    }

    fun prepareInvite(publicKey: HexKey) {
        val loaded = searchMemberToAddToChatRoomUIState as? SearchMemberToAddToChatRoomUIState.Loaded
        val keyLower = publicKey.lowercase()
        if (loaded != null && keyLower in loaded.keyPackagePublicKeys) return
        viewModelScope.launch(Dispatchers.IO) {
            scheduleProfileAndKeyPackageSync(keyLower, includeMetadata = false)
        }
    }

    fun initiate() {
        logger.d("compressed (most likely chat room): $chatRoomId")
        viewModelScope.launch(Dispatchers.IO) {
            val localChatRoom = chatRepository.getChatRoomByIdentifier(chatRoomId)

            if (localChatRoom == null) {
                searchMemberToAddToChatRoomUIState =
                    SearchMemberToAddToChatRoomUIState.Error("Failed to load chat")
                return@launch
            }

            val excluded = buildSet {
                add(activeUserPublicKey.lowercase())
                localChatRoom.localParticipants
                    .filter { it.participant.deletedAt == null }
                    .forEach { add(it.participant.participantPublicKey.lowercase()) }
            }
            excludedKeys = excluded

            val roomProfile = runCatching { localChatRoom.chatRoom.toMlsGroup() }.getOrNull()
                ?.let { if (it.currentGroupState().isCurrentProfile) MarmotProfile.CURRENT else MarmotProfile.LEGACY }
                ?: MarmotProfile.LEGACY

            val readyKeys = runCatching {
                chatRepository.getPublicKeysWithMarmotKeyPackage(roomProfile)
            }.getOrDefault(emptySet())
                .map { it.lowercase() }
                .filterNot { it in excluded }
                .toSet()

            val byKey = linkedMapOf<HexKey, Profile>()
            val recentKeys = linkedSetOf<HexKey>()

            val existingRooms = runCatching {
                chatRepository.getChatRoomListByPublicKey(activeUserPublicKey)
            }.getOrDefault(emptyList())
            for (room in existingRooms) {
                for (member in room.localParticipants) {
                    if (member.participant.deletedAt != null) continue
                    val keyLower = member.participant.participantPublicKey.lowercase()
                    if (keyLower in excluded) continue
                    recentKeys.add(keyLower)
                    val profile = member.profile
                        ?: runCatching { nostrRepository.getProfileWithPublicKey(keyLower) }.getOrNull()
                        ?: Profile(publicKey = keyLower, nostrEventId = "")
                    if (keyLower !in byKey) {
                        byKey[keyLower] = profile
                    }
                }
            }

            val searchable = runCatching {
                nostrRepository.searchableProfiles(
                    excludingPublicKeys = excluded.toTypedArray()
                )
            }.getOrDefault(emptyList())
            for (profile in searchable) {
                val keyLower = profile.publicKey.lowercase()
                if (keyLower in excluded) continue
                val existing = byKey[keyLower]
                if (existing == null || existing.nostrEventId.isEmpty()) {
                    byKey[keyLower] = profile
                }
            }

            val rankedContacts = rankInviteCandidates(
                contacts = byKey.values.toList(),
                recentChatPublicKeys = recentKeys,
                keyPackagePublicKeys = readyKeys,
            )

            // Sync KeyPackages lazily on open only for recent Giza chat partners that do not
            // already have a compatible KeyPackage cached, instead of blasting all 200 profiles.
            val recentMissingKeyPackages = rankedContacts
                .filter {
                    val key = it.publicKey.lowercase()
                    key in recentKeys && key !in readyKeys
                }
            if (recentMissingKeyPackages.isNotEmpty()) {
                scheduleKeyPackageEventSynchronization(profiles = recentMissingKeyPackages)
            }

            searchMemberToAddToChatRoomUIState = SearchMemberToAddToChatRoomUIState.Loaded(
                localChatRoom = localChatRoom,
                contacts = rankedContacts,
                recentChatPublicKeys = recentKeys,
                keyPackagePublicKeys = readyKeys,
            )
        }
    }

    private suspend fun scheduleProfileAndKeyPackageSync(publicKey: HexKey, includeMetadata: Boolean) {
        val kinds = if (includeMetadata) {
            arrayOf(KeyPackageEvent.KIND, MetadataEvent.KIND)
        } else {
            arrayOf(KeyPackageEvent.KIND)
        }
        val filter = SynchronizationFilter(
            authors = arrayOf(publicKey),
            kinds = kinds,
        )
        runCatching {
            nostrRepository.queueNegentropySynchronizeRequest(
                Relays.DefaultDMRelayList.map { normalizedRelayUrl ->
                    NegentropySynchronizeRequest(
                        id = NegentropySynchronizeRequest.computeId(
                            relayURL = normalizedRelayUrl.url,
                            synchronizationFilter = filter,
                        ),
                        purpose = "key-packages",
                        synchronizationFilter = filter,
                        relayURL = normalizedRelayUrl.url,
                        level = 0,
                    )
                }
            )
        }
    }

    fun scheduleKeyPackageEventSynchronization(profiles: List<Profile>) {
        if (profiles.isEmpty()) return
        logger.d("scheduleKeyPackageEventSynchronization: ${profiles.size} profile(s)")

        viewModelScope.launch(Dispatchers.IO) {
            val synchronizationFilter = SynchronizationFilter(
                authors = profiles.map { it.publicKey }.toTypedArray(),
                kinds = arrayOf(KeyPackageEvent.KIND),
            )
            val negentropySynchronizeRequests = Relays.DefaultDMRelayList.map { normalizedRelayUrl ->
                NegentropySynchronizeRequest(
                    id = NegentropySynchronizeRequest.computeId(
                        relayURL = normalizedRelayUrl.url,
                        synchronizationFilter = synchronizationFilter
                    ),
                    purpose = "key-packages",
                    synchronizationFilter = synchronizationFilter,
                    relayURL = normalizedRelayUrl.url,
                    level = 0
                )
            }
            runCatching {
                nostrRepository.queueNegentropySynchronizeRequest(negentropySynchronizeRequests)
            }
        }
    }

    companion object {
        private const val TAG = "SearchMemberToAddToChatRoomViewModel"

        /**
         * Ranks invite candidates deterministically so existing Giza chat partners and
         * KeyPackage-ready peers appear first:
         *  - Tier 0: recent chat contact AND has a compatible Marmot KeyPackage
         *  - Tier 1: has a compatible Marmot KeyPackage
         *  - Tier 2: recent chat contact
         *  - Tier 3: general Nostr contact
         */
        internal fun rankInviteCandidates(
            contacts: List<Profile>,
            recentChatPublicKeys: Set<HexKey>,
            keyPackagePublicKeys: Set<HexKey>,
        ): List<Profile> {
            val recentLower = recentChatPublicKeys.map { it.lowercase() }.toSet()
            val readyLower = keyPackagePublicKeys.map { it.lowercase() }.toSet()
            return contacts.sortedWith(
                compareBy<Profile>(
                    { profile ->
                        val key = profile.publicKey.lowercase()
                        val isRecent = key in recentLower
                        val isReady = key in readyLower
                        when {
                            isRecent && isReady -> 0
                            isReady -> 1
                            isRecent -> 2
                            else -> 3
                        }
                    },
                    { it.humanReadableNameOrPubkey().lowercase() },
                    { it.publicKey.lowercase() },
                )
            )
        }

        fun factory(
            activeUserPublicKey: HexKey,
            chatRoomId: String,
            relayHint: String?,
            initialSearchMemberToAddToChatRoomUIState: SearchMemberToAddToChatRoomUIState = SearchMemberToAddToChatRoomUIState.Loading,
            nostrRepository: NostrRepository,
            chatRepository: ChatRepository
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SearchMemberToAddToChatRoomViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    chatRoomId = chatRoomId,
                    relayHint = relayHint,
                    initialSearchMemberToAddToChatRoomUIState = initialSearchMemberToAddToChatRoomUIState,
                    nostrRepository = nostrRepository,
                    chatRepository = chatRepository
                )
            }
        }
    }
}
