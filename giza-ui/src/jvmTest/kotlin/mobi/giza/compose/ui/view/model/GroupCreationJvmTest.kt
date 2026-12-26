package mobi.giza.compose.ui.view.model

import kotlin.test.assertFalse
import mobi.giza.compose.database.model.types.DkgRitualStage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.managers.nostrPublicKeyHex
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.database.model.ChatRoom
import mobi.giza.compose.database.model.DkgSession
import mobi.giza.compose.database.model.MarmotKeyPackage
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.database.model.intermdiate.LocalChatRoom
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.Quorum
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.SelectQuorumUIState
import okio.Path.Companion.toPath
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every group a member makes is robust: a NIP-17 room and the key ceremony that
 * gives it a t-of-n key, on the quorum the member picked. Nothing on this path
 * mints a Marmot room, invites anybody into one, or waits on a key package.
 * See docs/remove-convenient-groups.md.
 *
 * A jvm test because [Identity] derives its public key on construction, which
 * takes the secp256k1 natives.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupCreationJvmTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val privateKey = PrivateKey(ByteVector32("01".repeat(32)))
    private val creator: HexKey = privateKey.nostrPublicKeyHex()

    private val bob = "b".repeat(64)
    private val cleo = "c".repeat(64)
    private val dora = "d".repeat(64)

    private fun prefsStore(name: String) = PreferenceDataStoreFactory.createWithPath {
        temporaryFolder.newFolder().resolve("$name.preferences_pb").path.toPath()
    }

    private fun identity() = Identity.signing(
        id = privateKey.publicKey().xOnly().toWalletId(),
        kind = IdentityKind.NostrSecret,
        nostrPrivateKey = privateKey,
        userPrefs = UserPrefs(prefsStore("user")),
        internalPrefs = InternalPrefs(prefsStore("internal")),
    )

    /** Everything the creation path reaches for, written down as it is reached. */
    private class Recorder {
        val nip17Rooms = mutableListOf<List<HexKey>>()
        val thresholds = mutableListOf<Int>()
        val subjects = mutableListOf<String?>()
        val askedAmong = mutableListOf<Set<HexKey>>()
        var existing: List<DkgSession> = emptyList()
        var addMembersCalls = 0
        var keyPackageLookups = 0

        val chatRepository = object : ChatRepository by ChatRepository.NO_OP_CHAT_REPOSITORY {
            override suspend fun createNip17ChatRoom(
                userPublicKey: HexKey,
                participantPublicKeys: List<HexKey>,
                subject: String?,
                description: String?,
            ): LocalChatRoom {
                nip17Rooms += participantPublicKeys
                return LocalChatRoom(
                    chatRoom = ChatRoom(
                        id = "a1".repeat(32),
                        userPublicKey = userPublicKey,
                        subject = subject,
                        description = description,
                        mlsGroupState = null,
                    ),
                    localParticipants = emptyList(),
                )
            }

            override suspend fun addMembers(
                localChatRoom: LocalChatRoom,
                peers: List<Pair<HexKey, MarmotKeyPackage>>,
            ): List<HexKey> {
                addMembersCalls++
                return emptyList()
            }

            override suspend fun observeMarmotKeyPackageForPublicKey(
                publicKey: HexKey,
                roomProfile: MarmotProfile,
            ): Flow<MarmotKeyPackage?> {
                keyPackageLookups++
                return emptyFlow()
            }
        }

        val dkgRepository = object : DkgRepository by DkgRepository.NO_OP_DKG_REPOSITORY {
            override suspend fun proposeRitual(
                localChatRoom: LocalChatRoom,
                userPublicKey: HexKey,
                nostrPrivateKey: ByteArray,
                threshold: Int,
                parentChatRoomId: HexKey?,
                participantPublicKeys: Set<HexKey>?,
                subject: String?,
            ): DkgSession? {
                thresholds += threshold
                subjects += subject
                // No session: the screen then stays put and says the ceremony did
                // not start, which keeps navigation out of the test.
                return null
            }

            override suspend fun getOwnSessionsAmong(memberPublicKeys: Set<HexKey>): List<DkgSession> {
                askedAmong += memberPublicKeys
                return existing
            }
        }

        val nostrRepository = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun getProfileWithPublicKey(publicKey: HexKey): Profile? = null
        }
    }

    private fun viewModel(recorder: Recorder, members: List<HexKey>) = SelectQuorumViewModel(
        activeUserPublicKey = creator,
        name = "Checkers",
        description = null,
        memberPublicKeys = members,
        initialSelectQuorumUIState = SelectQuorumUIState.Loading,
        activeIdentityStateFlow = MutableStateFlow(identity()),
        nostrRepository = recorder.nostrRepository,
        chatRepository = recorder.chatRepository,
        dkgRepository = recorder.dkgRepository,
    )

    private suspend fun SelectQuorumViewModel.awaitSettled() = withTimeout(5_000) {
        while (isActionPending.value) delay(10)
        delay(50)
    }

    @Test
    fun `creating a group opens a NIP-17 room and its key ceremony`(): Unit = runBlocking {
        val recorder = Recorder()
        val viewModel = viewModel(recorder, listOf(bob, cleo, dora))

        viewModel.createGroup(onNavigateToRoute = {})
        viewModel.awaitSettled()

        assertEquals(listOf(listOf(bob, cleo, dora)), recorder.nip17Rooms)
        assertEquals(listOf(Quorum.default(4)), recorder.thresholds)
        assertEquals(0, recorder.addMembersCalls, "nobody is invited into a Marmot room at creation")
        assertEquals(0, recorder.keyPackageLookups, "a NIP-17 room waits on no key package")
    }

    @Test
    fun `the quorum picked is the quorum asked for`(): Unit = runBlocking {
        val recorder = Recorder()
        val viewModel = viewModel(recorder, listOf(bob, cleo, dora))

        viewModel.setQuorum(4)
        viewModel.createGroup(onNavigateToRoute = {})
        viewModel.awaitSettled()

        assertEquals(listOf(4), recorder.thresholds)
        assertTrue(viewModel.keyCeremonyNotStarted.value)
    }

    /**
     * The same people making a second group land in the first group's room, which
     * keeps the first group's name. The group being made is called what was typed,
     * so the ceremony carries that name rather than leaving it to the room.
     * docs/nip17-multiple-ceremonies.md, Phase 2.
     */
    @Test
    fun `the ceremony is named after the group, not left to the room`(): Unit = runBlocking {
        val recorder = Recorder()
        val viewModel = viewModel(recorder, listOf(bob, cleo, dora))

        viewModel.createGroup(onNavigateToRoute = {})
        viewModel.awaitSettled()

        assertEquals(listOf<String?>("Checkers"), recorder.subjects)
    }

    /** Said, not refused: the user may mean to make another, or to open one of these. */
    @Test
    fun `the groups these people already have are named before another is made`(): Unit = runBlocking {
        val recorder = Recorder()
        recorder.existing = listOf(session("one", subject = "Chess"), session("two", subject = "checkers "))
        val viewModel = viewModel(recorder, listOf(bob, cleo, dora))

        viewModel.initiate()
        val loaded = withTimeout(5_000) {
            while (viewModel.selectQuorumUIState !is SelectQuorumUIState.Loaded) delay(10)
            viewModel.selectQuorumUIState as SelectQuorumUIState.Loaded
        }

        assertEquals(listOf(setOf(creator, bob, cleo, dora)), recorder.askedAmong, "asked about everybody, the creator too")
        assertEquals(
            listOf(SelectQuorumUIState.ExistingGroup("Chess"), SelectQuorumUIState.ExistingGroup("checkers ")),
            loaded.existingGroups,
        )
        assertTrue(loaded.sharesNameWith("Checkers"), "a namesake is flagged, however it was typed")
        assertFalse(loaded.sharesNameWith("Draughts"))
    }

    @Test
    fun `people who have made nothing together are told nothing`(): Unit = runBlocking {
        val recorder = Recorder()
        val viewModel = viewModel(recorder, listOf(bob, cleo, dora))

        viewModel.initiate()
        val loaded = withTimeout(5_000) {
            while (viewModel.selectQuorumUIState !is SelectQuorumUIState.Loaded) delay(10)
            viewModel.selectQuorumUIState as SelectQuorumUIState.Loaded
        }

        assertEquals(emptyList(), loaded.existingGroups)
    }

    private fun session(id: String, subject: String?) = DkgSession(
        id = id,
        chatRoomId = "a1".repeat(32),
        coordinatorPublicKey = creator,
        userPublicKey = creator,
        threshold = 2,
        participantCount = 4,
        subject = subject,
        hostPublicKey = "02" + "11".repeat(32),
        round1Random = "22".repeat(32),
        round2AuxRandom = "33".repeat(32),
        stage = DkgRitualStage.COMPLETE,
    )

    @Test
    fun `creating a 2-of-2 group opens a NIP-17 room and a 2-of-2 ceremony`(): Unit = runBlocking {
        val recorder = Recorder()
        val viewModel = viewModel(recorder, listOf(bob))

        assertEquals(2, viewModel.adminCount)
        assertTrue(viewModel.isPossible)
        assertEquals(2..2, viewModel.quorumRange)
        assertEquals(2, viewModel.quorum.value)
        assertTrue("Every admin has to agree" in viewModel.quorumExplanation(), viewModel.quorumExplanation())

        viewModel.createGroup(onNavigateToRoute = {})
        viewModel.awaitSettled()

        assertEquals(listOf(listOf(bob)), recorder.nip17Rooms)
        assertEquals(listOf(2), recorder.thresholds)
    }

    @Test
    fun `a group below the floor is never created`(): Unit = runBlocking {
        val recorder = Recorder()
        val viewModel = viewModel(recorder, emptyList())

        viewModel.initiate()
        withTimeout(5_000) {
            while (viewModel.selectQuorumUIState is SelectQuorumUIState.Loading) delay(10)
        }
        viewModel.createGroup(onNavigateToRoute = {})
        viewModel.awaitSettled()

        assertEquals(SelectQuorumUIState.TooFewPeople, viewModel.selectQuorumUIState)
        assertEquals(emptyList(), recorder.nip17Rooms)
        assertEquals(emptyList(), recorder.thresholds)
    }
}
