package mobi.giza.compose.ui.view.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.types.SynchronizationFilter
import mobi.giza.compose.managers.Quorum
import mobi.giza.compose.nostr.Relays
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.navigation.routes.SelectQuorumRoute
import mobi.giza.compose.ui.view.state.SelectChatRoomMembersUIState
import co.touchlab.kermit.Logger
import com.vitorpamplona.quartz.marmot.mip00KeyPackages.KeyPackageEvent
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.metadata.MetadataEvent
import com.vitorpamplona.quartz.nip19Bech32.Nip19Parser
import com.vitorpamplona.quartz.nip19Bech32.entities.NProfile
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Second step of group creation: who the group is for.
 *
 * Only profiles already in the local store are offered — this screen is a
 * picker, not a directory search. Nothing is persisted here; the picked keys
 * ride on to [SelectQuorumViewModel], which mints the group.
 *
 * It holds the floor every group is made on, [Quorum.MINIMUM_GROUP_SIZE]: the
 * creator plus [minimumOthers]. A smaller group cannot carry a quorum, and two
 * people who want to talk have a direct message. See
 * docs/remove-convenient-groups.md, D2.
 */
class SelectChatRoomMembersViewModel(
    val activeUserPublicKey: HexKey,
    val name: String,
    val description: String?,
    initialSelectChatRoomMembersUIState: SelectChatRoomMembersUIState,
    val nostrRepository: NostrRepository,
): ViewModel() {

    var selectChatRoomMembersUIState: SelectChatRoomMembersUIState by mutableStateOf(initialSelectChatRoomMembersUIState)
        private set

    private val logger = Logger.withTag(TAG)

    /** Public keys the user has ticked, in the order they were ticked. */
    val selectedPublicKeys = mutableStateListOf<HexKey>()

    var searchQuery by mutableStateOf("")
        private set

    var searchResults by mutableStateOf<List<Profile>>(emptyList())
        private set

    private val knownProfilesByKey = mutableMapOf<HexKey, Profile>()
    private var searchJob: Job? = null

    /**
     * Fewest people to pick. The creator counts toward the floor, as a subgroup's
     * coordinator does: asking for three *others* would quietly build a group of four.
     */
    val minimumOthers: Int = Quorum.MINIMUM_GROUP_SIZE - 1

    /** Whether enough people are picked for a group to be made. */
    fun canContinue(): Boolean = selectedPublicKeys.size >= minimumOthers

    /** How many more people have to be picked before the group can be made. */
    fun stillToPick(): Int = (minimumOthers - selectedPublicKeys.size).coerceAtLeast(0)

    /**
     * Whether the store holds enough people for a group at all. When it does not,
     * the screen says so up front rather than offering a list that can never get
     * past a disabled button.
     */
    fun canMakeAGroup(): Boolean {
        val loadedCount = (selectChatRoomMembersUIState as? SelectChatRoomMembersUIState.Loaded)
            ?.profiles?.size ?: 0
        return loadedCount >= minimumOthers || searchQuery.isNotBlank() || selectedPublicKeys.isNotEmpty()
    }

    fun visibleProfiles(loadedProfiles: List<Profile>): List<Profile> {
        if (searchQuery.isNotBlank()) {
            return searchResults
        }
        val byKey = LinkedHashMap<HexKey, Profile>()
        selectedPublicKeys.forEach { key ->
            knownProfilesByKey[key]?.let { byKey[key] = it }
        }
        loadedProfiles.forEach { profile ->
            if (profile.publicKey !in byKey) byKey[profile.publicKey] = profile
        }
        return byKey.values.toList()
    }

    fun updateSearchQuery(query: String) {
        searchQuery = query
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            searchResults = emptyList()
            return
        }

        val loadedProfiles = (selectChatRoomMembersUIState as? SelectChatRoomMembersUIState.Loaded)?.profiles.orEmpty()
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            val found = LinkedHashMap<HexKey, Profile>()

            val parsedHex = parsePubkeyHexOrNull(trimmed)
            if (parsedHex != null && !parsedHex.equals(activeUserPublicKey, ignoreCase = true)) {
                val existing = runCatching { nostrRepository.getProfileWithPublicKey(parsedHex) }.getOrNull()
                val resolved = existing ?: Profile(
                    publicKey = parsedHex,
                    nostrEventId = "",
                )
                found[resolved.publicKey] = resolved
                knownProfilesByKey[resolved.publicKey] = resolved
                scheduleProfileAndKeyPackageSync(resolved.publicKey, includeMetadata = existing == null)
            }

            runCatching { nostrRepository.filterProfiles(trimmed) }
                .getOrNull()
                .orEmpty()
                .mapNotNull { it.profile }
                .filterNot { it.publicKey.equals(activeUserPublicKey, ignoreCase = true) }
                .forEach { profile ->
                    if (profile.publicKey !in found) found[profile.publicKey] = profile
                    knownProfilesByKey[profile.publicKey] = profile
                }

            val lower = trimmed.lowercase()
            loadedProfiles
                .filter { profile ->
                    !profile.publicKey.equals(activeUserPublicKey, ignoreCase = true) && (
                        profile.displayName?.lowercase()?.contains(lower) == true ||
                            profile.userName?.lowercase()?.contains(lower) == true ||
                            profile.nip05?.lowercase()?.contains(lower) == true ||
                            profile.about?.lowercase()?.contains(lower) == true ||
                            profile.publicKey.lowercase().contains(lower)
                        )
                }
                .forEach { profile ->
                    if (profile.publicKey !in found) found[profile.publicKey] = profile
                    knownProfilesByKey[profile.publicKey] = profile
                }

            searchResults = found.values.toList()
        }
    }

    fun initiate() {
        viewModelScope.launch(Dispatchers.IO) {
            val profiles = nostrRepository.searchableProfiles(
                excludingPublicKeys = arrayOf(activeUserPublicKey)
            )
            profiles.forEach { knownProfilesByKey[it.publicKey] = it }

            selectChatRoomMembersUIState = SelectChatRoomMembersUIState.Loaded(
                profiles = profiles
            )

            // Ask for everybody's key package up front. The NIP-17 room the group starts
            // in needs none, but the admin room `MarmotGroupCreation` makes once the key
            // ceremony completes does -- and by then the relay round trip is usually
            // long done, so that step doesn't have to sit and wait for it.
            scheduleKeyPackageEventSynchronization(profiles)
        }
    }

    fun toggleMember(publicKey: HexKey) {
        if (!selectedPublicKeys.remove(publicKey)) {
            selectedPublicKeys.add(publicKey)
            viewModelScope.launch(Dispatchers.IO) {
                scheduleProfileAndKeyPackageSync(publicKey, includeMetadata = false)
            }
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

    fun isSelected(publicKey: HexKey): Boolean = selectedPublicKeys.contains(publicKey)

    fun selectQuorum(
        onNavigateToRoute: (Route) -> Unit
    ) {
        // Belt and braces alongside the disabled button: the next screen refuses a
        // group this small too, but it should never be asked.
        if (!canContinue()) return

        logger.d("selectQuorum with ${selectedPublicKeys.size} member(s)")

        onNavigateToRoute.invoke(
            SelectQuorumRoute(
                activeUserPublicKey = activeUserPublicKey,
                name = name,
                description = description,
                memberPublicKeys = selectedPublicKeys.toList()
            )
        )
    }

    private suspend fun scheduleKeyPackageEventSynchronization(profiles: List<Profile>) {
        if (profiles.isEmpty()) return

        // TODO: Sync from aggregated relays of profile KeyPackageRelays...
        val synchronizationFilter = SynchronizationFilter(
            authors = profiles.map { it.publicKey }.toTypedArray(),
            kinds = arrayOf(
                KeyPackageEvent.KIND
            )
        )

        nostrRepository.queueNegentropySynchronizeRequest(
            Relays.DefaultDMRelayList.map { normalizedRelayUrl ->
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
        )
    }

    companion object {
        private const val TAG = "SelectChatRoomMembersViewModel"
        private val HEX64_REGEX = Regex("^[0-9a-fA-F]{64}$")

        internal fun parsePubkeyHexOrNull(raw: String): HexKey? {
            val trimmed = raw.trim()
            if (HEX64_REGEX.matches(trimmed)) {
                return trimmed.lowercase()
            }
            val normalized = if (trimmed.startsWith("nostr:", ignoreCase = true)) {
                trimmed
            } else {
                "nostr:$trimmed"
            }
            return when (val entity = runCatching { Nip19Parser.uriToRoute(normalized)?.entity }.getOrNull()) {
                is NPub -> entity.hex.lowercase()
                is NProfile -> entity.hex.lowercase()
                else -> null
            }
        }

        fun factory(
            activeUserPublicKey: HexKey,
            name: String,
            description: String?,
            initialSelectChatRoomMembersUIState: SelectChatRoomMembersUIState = SelectChatRoomMembersUIState.Loading,
            nostrRepository: NostrRepository
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SelectChatRoomMembersViewModel(
                    activeUserPublicKey = activeUserPublicKey,
                    name = name,
                    description = description,
                    initialSelectChatRoomMembersUIState = initialSelectChatRoomMembersUIState,
                    nostrRepository = nostrRepository
                )
            }
        }
    }
}
