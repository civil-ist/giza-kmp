package mobi.giza.compose.identity.remote

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.phoenix.data.WalletId
import fr.acinq.phoenix.security.JvmKeyStore
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import mobi.giza.compose.extensions.toNpub
import mobi.giza.compose.identity.CredentialProblem
import mobi.giza.compose.identity.IdentityWriter
import mobi.giza.compose.identity.SignInCredential
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.ui.view.model.SignInToProfileViewModel
import mobi.giza.compose.ui.view.state.SignInToProfileUIState

@OptIn(ExperimentalCoroutinesApi::class)
class Nip55SignerJvmTest {
    private lateinit var storeDir: File

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        storeDir = Files.createTempDirectory("giza-nip55-signer-store").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("correct horse battery staple".toCharArray(), storeDir)
    }

    @AfterTest
    fun tearDown() {
        JvmKeyStore.lock()
        storeDir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private val validUserKey: HexKey = "4ffb87a974bbb52fcac737b79c295c047d91aced8923b0b858df7cad2281157f"
    private val validRemoteKey: HexKey = "f7a2351282fc61df1b89d9325d7271ba5ea1c32791d57b36b40c1ee659571dbb"
    private val hostSeed = ByteArray(32) { (it + 1).toByte() }
    private val backupSeedHex = "ab".repeat(32)

    @Test
    fun `normalizeNip55PubkeyHexOrNull accepts hex and bech32 npub and rejects malformed input`() {
        val npub = validUserKey.hexToByteArray().toNpub()
        assertEquals(validUserKey, normalizeNip55PubkeyHexOrNull(validUserKey))
        assertEquals(validUserKey, normalizeNip55PubkeyHexOrNull("  ${validUserKey.uppercase()}  "))
        assertEquals(validUserKey, normalizeNip55PubkeyHexOrNull(npub))
        assertEquals(validUserKey, normalizeNip55PubkeyHexOrNull(" $npub "))
        assertNull(normalizeNip55PubkeyHexOrNull(""))
        assertNull(normalizeNip55PubkeyHexOrNull("not-a-key"))
        assertNull(normalizeNip55PubkeyHexOrNull("npub1invalid"))
    }

    @Test
    fun `RemoteSignerConfig nip55 enforces package name and round-trips through EncryptedRemoteSigners alongside NIP46`() {
        assertFailsWith<IllegalArgumentException> {
            RemoteSignerConfig.nip55(
                userPublicKey = validUserKey,
                signerPackageName = "   ",
                hostKeySeed = hostSeed,
            )
        }

        val nip55Config = RemoteSignerConfig.nip55(
            userPublicKey = validUserKey,
            signerPackageName = "com.greenart7c3.nostrsigner",
            hostKeySeed = hostSeed,
        )
        assertEquals(RemoteSignerKind.NIP55, nip55Config.signerKind)
        assertEquals("com.greenart7c3.nostrsigner", nip55Config.signerPackageName)
        assertTrue(nip55Config.relays.isEmpty())
        assertNull(nip55Config.clientPrivateKey)

        val nip46Config = RemoteSignerConfig(
            userPublicKey = validRemoteKey,
            remoteSignerPublicKey = validRemoteKey,
            relays = listOf("wss://relay.twentyone.ist"),
            clientPrivateKey = PrivateKey(ByteArray(32) { 7 }),
            hostKeySeed = ByteArray(32) { 9 },
        )

        val encrypted = EncryptedRemoteSigners.encrypt(
            mapOf(
                validUserKey to nip55Config,
                validRemoteKey to nip46Config,
            )
        )
        val roundTripped = EncryptedRemoteSigners.deserialize(encrypted.serialize()).decryptAndGetConfigs()
        assertEquals(nip55Config, roundTripped[validUserKey])
        assertEquals(nip46Config, roundTripped[validRemoteKey])

        // JVM platform reports NIP-55 unavailable.
        assertFalse(isNip55SignerAvailable())
    }

    @Test
    fun `canonical signed event kinds include kind 30443 KeyPackage and confederation kinds without stale kind 443`() {
        val kinds = RemoteSignerPool.DEFAULT_SIGNED_EVENT_KINDS.toSet()
        assertFalse(443 in kinds, "Giza publishes KeyPackages as kind 30443, not 443")
        val requiredKinds = setOf(
            0, 3, 13, 450, 10002, 10044, 10050, 10051, 22242, 27235, 30443,
            30381, 30382, 30384, 30385, 30387,
            30390, 30391, 30392, 30393, 30394, 30395, 30399,
        ) + mobi.giza.compose.nostr.call.CallSignals.KINDS
        assertTrue(kinds.containsAll(requiredKinds), "Missing kinds: ${requiredKinds - kinds}")
        val perms = RemoteSignerPool.DEFAULT_PERMISSIONS.split(",").toSet()
        for (kind in requiredKinds) {
            assertTrue("sign_event:$kind" in perms, "DEFAULT_PERMISSIONS missing sign_event:$kind")
        }
        assertTrue("nip44_encrypt" in perms)
        assertTrue("nip44_decrypt" in perms)
    }

    @Test
    fun `SignInToProfileViewModel startNip55Connect handles confirm with host backup, cancel, and error`(): Unit = runBlocking {
        val nip55Config = RemoteSignerConfig.nip55(
            userPublicKey = validUserKey,
            signerPackageName = "com.greenart7c3.nostrsigner",
            hostKeySeed = hostSeed,
        )
        var writtenConfig: RemoteSignerConfig? = null
        val targetWalletId = WalletId("nip55-wallet")
        val fakeNostr = object : NostrRepository by NostrRepository.NO_OP_NOSTR_REPOSITORY {
            override suspend fun signInToProfile(publicKey: HexKey) = Unit
        }

        // 1. Success -> Confirm -> apply host-key backup -> writeRemoteSigner
        val vmOk = SignInToProfileViewModel(
            nostrRepository = fakeNostr,
            writeNostrKey = { IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys },
            writeNostrPublicKey = { IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys },
            writeRecoveryPhrase = { _, _, _ -> },
            writeRecoveryCode = { IdentityWriter.WriteRecoveryCodeResult.CannotLoadKeys },
            writeRemoteSigner = { cfg ->
                writtenConfig = cfg
                IdentityWriter.WriteNostrCredentialResult.Written(targetWalletId)
            },
            connectNip55Signer = { nip55Config },
        )
        vmOk.startNip55Connect()
        withTimeout(5_000) { while (vmOk.uiState.value !is SignInToProfileUIState.Confirm) delay(10) }
        val confirm = assertIs<SignInToProfileUIState.Confirm>(vmOk.uiState.value)
        val cred = assertIs<SignInCredential.RemoteSigner>(confirm.credential)
        assertEquals(RemoteSignerKind.NIP55, cred.config.signerKind)

        vmOk.hostKeyBackup.value = backupSeedHex
        var signedInId: WalletId? = null
        vmOk.confirm(cred) { signedInId = it }
        withTimeout(5_000) { while (signedInId == null) delay(10) }
        assertEquals(targetWalletId, signedInId)
        assertEquals(RemoteSignerKind.NIP55, writtenConfig?.signerKind)
        assertEquals("com.greenart7c3.nostrsigner", writtenConfig?.signerPackageName)
        assertTrue(backupSeedHex.hexToByteArray().contentEquals(writtenConfig?.hostKeySeed))

        // 2. Cancellation returns cleanly to InputPrompt
        val vmCancel = SignInToProfileViewModel(
            nostrRepository = fakeNostr,
            writeNostrKey = { IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys },
            writeNostrPublicKey = { IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys },
            writeRecoveryPhrase = { _, _, _ -> },
            writeRecoveryCode = { IdentityWriter.WriteRecoveryCodeResult.CannotLoadKeys },
            connectNip55Signer = { throw CancellationException("User cancelled Amber") },
        )
        vmCancel.startNip55Connect()
        withTimeout(5_000) { while (vmCancel.uiState.value == SignInToProfileUIState.Connecting) delay(10) }
        assertIs<SignInToProfileUIState.InputPrompt>(vmCancel.uiState.value)

        // 3. Failure surfaces RemoteSignerFailed
        val vmErr = SignInToProfileViewModel(
            nostrRepository = fakeNostr,
            writeNostrKey = { IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys },
            writeNostrPublicKey = { IdentityWriter.WriteNostrCredentialResult.CannotLoadKeys },
            writeRecoveryPhrase = { _, _, _ -> },
            writeRecoveryCode = { IdentityWriter.WriteRecoveryCodeResult.CannotLoadKeys },
            connectNip55Signer = { throw IllegalStateException("Signer crash") },
        )
        vmErr.startNip55Connect()
        withTimeout(5_000) { while (vmErr.uiState.value !is SignInToProfileUIState.Error) delay(10) }
        val err = assertIs<SignInToProfileUIState.Error>(vmErr.uiState.value)
        assertEquals(CredentialProblem.RemoteSignerFailed, err.problem)
    }
}
