package mobi.giza.compose.ui.view.model

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.NegentropySynchronizeRequest
import mobi.giza.compose.database.model.Participant
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.database.model.intermdiate.LocalParticipant
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.composable.inviteContactSubtitle
import mobi.giza.compose.ui.view.state.SearchMemberToAddToChatRoomUIState
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SearchMemberToAddToChatRoomViewModelJvmTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val selfKey = "1".repeat(64)
    private val alreadyInRoomKey = "2".repeat(64)
    private val kgKey = "f7a2351282fc61df1b89d9325d7271ba5ea1c32791d57b36b40c1ee659571dbb"
    private val readyStrangerKey = "3".repeat(64)
    private val recentNoKpKey = "4".repeat(64)
    private val generalContactKey = "5".repeat(64)

    private fun profile(
        key: HexKey,
        name: String? = null,
        nip05: String? = null,
        about: String? = null,
    ) = Profile(
        publicKey = key,
        displayName = name,
        nip05 = nip05,
        about = about,
        nostrEventId = "ev-$key",
    )

    private fun localParticipant(key: HexKey, profile: Profile? = null) = LocalParticipant(
        participant = Participant(
            participantPublicKey = key,
            chatRoomId = "room",
            relayHint = null,
        ),
        profile = profile,
    )

    private class FakeNostrRepo(
        private val profiles: List<Profile>,
    ) : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
        val syncedAuthors = mutableListOf<List<HexKey>>()

        override suspend fun searchableProfiles(excludingPublicKeys: Array<HexKey>): List<Profile> {
            val excluded = excludingPublicKeys.map { it.lowercase() }.toSet()
            return profiles.filterNot { it.publicKey.lowercase() in excluded }
        }

        override suspend fun getProfileWithPublicKey(publicKey: HexKey): Profile? =
            profiles.firstOrNull { it.publicKey.equals(publicKey, ignoreCase = true) }

        override suspend fun queueNegentropySynchronizeRequest(
            negentropySynchronizeRequests: List<NegentropySynchronizeRequest>,
        ) {
            negentropySynchronizeRequests.firstOrNull()?.synchronizationFilter?.authors?.let { authors ->
                syncedAuthors.add(authors.toList())
            }
        }
    }

    private class FakeChatRepo(
        private val targetRoom: LocalChatRoom,
        private val allRooms: List<LocalChatRoom>,
        private val readyKeys: Set<HexKey>,
    ) : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
        override suspend fun getChatRoomByIdentifier(id: HexKey): LocalChatRoom? =
            if (id == targetRoom.chatRoom.id) targetRoom else null

        override suspend fun getChatRoomSummaryListByPublicKey(publicKey: String): List<LocalChatRoom> = getChatRoomListByPublicKey(publicKey)

        override suspend fun getChatRoomListByPublicKey(publicKey: String): List<LocalChatRoom> = allRooms

        override suspend fun getPublicKeysWithMarmotKeyPackage(roomProfile: MarmotProfile): Set<HexKey> = readyKeys
    }

    @Test
    fun `rankInviteCandidates prioritizes recent+ready, ready, recent, then alphabetical`() {
        val kg = profile(kgKey, name = "Kgothatso", nip05 = "kgothatso@8333.mobi")
        val ready = profile(readyStrangerKey, name = "Zoe")
        val recent = profile(recentNoKpKey, name = "Aaron")
        val generalA = profile(generalContactKey, name = "Alpha")
        val generalB = profile("6".repeat(64), name = "Beta")

        val ranked = SearchMemberToAddToChatRoomViewModel.rankInviteCandidates(
            contacts = listOf(generalB, generalA, recent, ready, kg),
            recentChatPublicKeys = setOf(kgKey, recentNoKpKey),
            keyPackagePublicKeys = setOf(kgKey, readyStrangerKey),
        )
        assertEquals(
            listOf(kgKey, readyStrangerKey, recentNoKpKey, generalContactKey, "6".repeat(64)),
            ranked.map { it.publicKey },
        )
    }

    @Test
    fun `initiate ranks recent chat partners first, excludes existing members, and only syncs missing recent KeyPackages`(): Unit = runBlocking {
        val kgProfile = profile(kgKey, name = "Kgothatso", nip05 = "kgothatso@8333.mobi")
        val recentNoKpProfile = profile(recentNoKpKey, name = "Bob")
        val generalProfile = profile(generalContactKey, name = "Fariah", about = "Nostr user")

        val targetRoom = LocalChatRoom(
            chatRoom = ChatRoom(
                id = "target-room",
                userPublicKey = selfKey,
                subject = "Civilist PR Review",
                description = null,
                initialGiftWrapPayloadId = null,
                mlsGroupState = null,
            ),
            localParticipants = listOf(
                localParticipant(selfKey),
                localParticipant(alreadyInRoomKey),
            ),
        )
        val dmWithKg = LocalChatRoom(
            chatRoom = ChatRoom(
                id = "dm-kg",
                userPublicKey = selfKey,
                subject = null,
                description = null,
                initialGiftWrapPayloadId = null,
                mlsGroupState = null,
            ),
            localParticipants = listOf(
                localParticipant(selfKey),
                localParticipant(kgKey, kgProfile),
            ),
        )
        val dmWithBob = LocalChatRoom(
            chatRoom = ChatRoom(
                id = "dm-bob",
                userPublicKey = selfKey,
                subject = null,
                description = null,
                initialGiftWrapPayloadId = null,
                mlsGroupState = null,
            ),
            localParticipants = listOf(
                localParticipant(selfKey),
                localParticipant(recentNoKpKey, recentNoKpProfile),
            ),
        )

        // Note: kgProfile is intentionally NOT in searchableProfiles to verify recent chat contacts are still included!
        val nostrRepo = FakeNostrRepo(
            listOf(
                profile(selfKey, name = "Self"),
                profile(alreadyInRoomKey, name = "Already Here"),
                generalProfile,
            )
        )
        val chatRepo = FakeChatRepo(
            targetRoom = targetRoom,
            allRooms = listOf(targetRoom, dmWithKg, dmWithBob),
            readyKeys = setOf(kgKey),
        )

        val vm = SearchMemberToAddToChatRoomViewModel(
            chatRoomId = "target-room",
            activeUserPublicKey = selfKey,
            relayHint = null,
            initialSearchMemberToAddToChatRoomUIState = SearchMemberToAddToChatRoomUIState.Loading,
            nostrRepository = nostrRepo,
            chatRepository = chatRepo,
        )
        vm.initiate()
        withTimeout(5_000) {
            while (vm.searchMemberToAddToChatRoomUIState !is SearchMemberToAddToChatRoomUIState.Loaded) delay(10)
        }

        val loaded = vm.searchMemberToAddToChatRoomUIState as SearchMemberToAddToChatRoomUIState.Loaded
        assertEquals(listOf(kgKey, recentNoKpKey, generalContactKey), loaded.contacts.map { it.publicKey })

        // Only Bob (recent chat contact missing a KeyPackage) should be synced, not KG (ready) or Fariah (general).
        withTimeout(5_000) {
            while (nostrRepo.syncedAuthors.isEmpty()) delay(10)
        }
        assertEquals(listOf(recentNoKpKey), nostrRepo.syncedAuthors.single())

        // Ready-only filter narrows strictly to KG
        vm.toggleReadyOnly()
        assertEquals(listOf(kgKey), vm.visibleContacts(loaded).map { it.publicKey })

        // Direct npub search for an external key works even while readyOnly is active,
        // while an existing member's npub stays excluded.
        val externalHex = "7".repeat(64)
        val externalNpub = externalHex.hexToByteArray().toNpub()
        vm.updateSearchQuery(externalNpub)
        withTimeout(5_000) {
            while (vm.searchResults.isEmpty()) delay(10)
        }
        assertEquals(listOf(externalHex), vm.visibleContacts(loaded).map { it.publicKey })

        val existingNpub = alreadyInRoomKey.hexToByteArray().toNpub()
        vm.updateSearchQuery(existingNpub)
        delay(50)
        assertTrue(vm.searchResults.isEmpty(), "existing room member must not appear even via direct npub paste")

        // Search by NIP-05 finds KG
        vm.updateSearchQuery("8333.mobi")
        withTimeout(5_000) {
            while (vm.searchResults.isEmpty()) delay(10)
        }
        assertEquals(listOf(kgKey), vm.visibleContacts(loaded).map { it.publicKey })
    }

    @Test
    fun `inviteContactSubtitle prefers nip05, then about, then shortened npub`() {
        assertEquals(
            "kgothatso@8333.mobi",
            inviteContactSubtitle(profile(kgKey, nip05 = "kgothatso@8333.mobi", about = "Builder")),
        )
        assertEquals(
            "Builder",
            inviteContactSubtitle(profile(kgKey, nip05 = "  ", about = "Builder")),
        )
        val fallback = inviteContactSubtitle(profile(kgKey))
        assertTrue(fallback != null && fallback.startsWith("npub1") && fallback.contains("…"))
    }
}
