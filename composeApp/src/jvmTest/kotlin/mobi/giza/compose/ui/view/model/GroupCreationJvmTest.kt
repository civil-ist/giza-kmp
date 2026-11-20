package mobi.giza.compose.ui.view.model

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
import mobi.giza.compose.database.model.types.ChatRoomType
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.Quorum
import mobi.giza.compose.nostr.MarmotProfile
import mobi.giza.compose.repository.ChatRepository
import mobi.giza.compose.repository.DkgRepository
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.state.SelectChatRoomTypeUIState
import okio.Path.Companion.toPath
import org.junit.Ignore
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
                // No session: the screen then stays put and says the ceremony did
                // not start, which keeps navigation out of the test.
                return null
            }
        }

        val nostrRepository = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun getProfileWithPublicKey(publicKey: HexKey): Profile? = null
        }
    }

    private fun viewModel(recorder: Recorder, members: List<HexKey>) = SelectChatRoomTypeViewModel(
        activeUserPublicKey = creator,
        name = "Checkers",
        description = null,
        memberPublicKeys = members,
        initialSelectChatRoomTypeUIState = SelectChatRoomTypeUIState.Loading,
        activeIdentityStateFlow = MutableStateFlow(identity()),
        nostrRepository = recorder.nostrRepository,
        chatRepository = recorder.chatRepository,
        dkgRepository = recorder.dkgRepository,
    )

    private suspend fun SelectChatRoomTypeViewModel.awaitSettled() = withTimeout(5_000) {
        while (isActionPending.value) delay(10)
        delay(50)
    }

    @Ignore("Phase 2: the screen still starts on a convenient group")
    @Test
    fun `creating a group opens a NIP-17 room and its key ceremony`(): Unit = runBlocking {
        val recorder = Recorder()
        val viewModel = viewModel(recorder, listOf(bob, cleo, dora))

        viewModel.createChatRoom(onNavigateToRoute = {})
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

        viewModel.selectChatRoomType(ChatRoomType.ROBUST)
        viewModel.setQuorum(4)
        viewModel.createChatRoom(onNavigateToRoute = {})
        viewModel.awaitSettled()

        assertEquals(listOf(4), recorder.thresholds)
        assertTrue(viewModel.keyCeremonyNotStarted.value)
    }

    @Ignore("Phase 2: a group of two still becomes a convenient one")
    @Test
    fun `a group below the floor is never created`(): Unit = runBlocking {
        val recorder = Recorder()
        val viewModel = viewModel(recorder, listOf(bob))

        viewModel.initiate()
        withTimeout(5_000) {
            while (viewModel.selectChatRoomTypeUIState is SelectChatRoomTypeUIState.Loading) delay(10)
        }
        viewModel.createChatRoom(onNavigateToRoute = {})
        viewModel.awaitSettled()

        assertIs<SelectChatRoomTypeUIState.Error>(viewModel.selectChatRoomTypeUIState)
        assertEquals(emptyList(), recorder.nip17Rooms)
        assertEquals(emptyList(), recorder.thresholds)
    }
}
