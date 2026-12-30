package mobi.giza.compose.database.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerInternal
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.utils.preferences.InternalPrefs
import fr.acinq.phoenix.utils.preferences.UserPrefs
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import mobi.giza.compose.database.model.types.DkgApprovalStep
import mobi.giza.compose.extensions.toHex
import mobi.giza.compose.identity.Identity
import mobi.giza.compose.identity.IdentityKind
import mobi.giza.compose.identity.remote.RemoteSignerConfig
import mobi.giza.compose.identity.toWalletId
import mobi.giza.compose.managers.CeremonyNetwork
import mobi.giza.compose.managers.ChillDkgRitualManager
import okio.Path.Companion.toPath

/**
 * Approving a ceremony from the screen approves the active profile's row
 * (docs/two-profiles-in-one-group.md, D3).
 *
 * The screen hands the repository the identity's host-key seed, which is the
 * profile's own secret only for a local identity that kept it. A remote signer's
 * seed is a device-local one, and a local identity that was once remote keeps
 * that seed, so neither derives the profile's public key. The owner of the row
 * has to come from the identity, or the approval looks up a row nobody has, does
 * nothing, and the screen goes on as if it had.
 */
class DkgApprovalAsTheProfileJvmTest {

    private fun prefs(): Pair<UserPrefs, InternalPrefs> {
        val directory = createTempDirectory("giza-dkg-approval").toFile().apply { deleteOnExit() }
        fun store(name: String) = PreferenceDataStoreFactory.createWithPath {
            directory.resolve(name).apply { deleteOnExit() }.path.toPath()
        }
        return UserPrefs(store("user.preferences_pb")) to InternalPrefs(store("internal.preferences_pb"))
    }

    private fun localWithKeptSeed(member: CeremonyNetwork.Device): Identity {
        val (user, internal) = prefs()
        val secret = PrivateKey(ByteVector32(member.privateKey))
        return Identity.signing(
            id = secret.publicKey().xOnly().toWalletId(),
            kind = IdentityKind.NostrSecret,
            nostrPrivateKey = secret,
            userPrefs = user,
            internalPrefs = internal,
            hostKeySeed = ByteArray(32) { 5 },
        )
    }

    private fun remoteSigner(member: CeremonyNetwork.Device): Identity {
        val (user, internal) = prefs()
        val client = PrivateKey(ByteVector32(ByteArray(32) { 9 }))
        return Identity.remoteSigner(
            id = client.publicKey().xOnly().toWalletId(),
            config = RemoteSignerConfig(
                userPublicKey = member.publicKey,
                remoteSignerPublicKey = member.publicKey,
                relays = listOf("wss://relay.invalid"),
                clientPrivateKey = client,
                hostKeySeed = ByteArray(32) { 7 },
            ),
            signer = NostrSignerInternal(member.keys),
            userPrefs = user,
            internalPrefs = internal,
        )
    }

    /** A member approves the host key of a ceremony another opened, through the repository, as [identity]. */
    private suspend fun approvesAs(identityOf: (CeremonyNetwork.Device) -> Identity) {
        CeremonyNetwork.nip17(3).use { network ->
            val member = network.devices[1]
            val identity = identityOf(member)
            val seed = assertNotNull(identity.hostKeySeed)
            // The app files what arrives under the same seed it approves with.
            member.hostKeySeed = seed
            val opened = network.propose(threshold = 2)
            network.deliverUntilQuiet()
            assertNotEquals(
                member.publicKey,
                KeyPair(seed).pubKey.toHex(),
                "the seed must not derive the profile's key, or this test proves nothing",
            )
            assertEquals(DkgApprovalStep.HOST_KEY, network.pendingApproval(member, opened.id))

            runBlocking {
                DatabaseDkgRepository(member.db, this, MutableStateFlow(identity))
                    .approve(network.room(member), opened.id, DkgApprovalStep.HOST_KEY, seed)
            }

            val row = assertNotNull(network.session(member, opened.id), "the member's row")
            assertNotNull(row.hostKeyApprovedAt, "the profile's row records the approval")
            assertEquals(ChillDkgRitualManager.deriveHostPublicKey(seed).value.toHex(), row.hostPublicKey, "under the seed it was given")
            assertEquals(1, network.sent(member, mobi.giza.compose.nostr.dkg.DkgRitualEvents.HOST_KEY).size, "and its host key goes out")
        }
    }

    @Test
    fun `a local identity that kept a host seed of its own approves its own row`() = runBlocking {
        approvesAs(::localWithKeptSeed)
    }

    @Test
    fun `a remote signer approves its own row`() = runBlocking {
        approvesAs(::remoteSigner)
    }
}
