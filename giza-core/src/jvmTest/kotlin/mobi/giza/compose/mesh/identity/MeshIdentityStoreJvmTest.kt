package mobi.giza.compose.mesh.identity

import fr.acinq.phoenix.security.JvmKeyStore
import okio.Path.Companion.toPath
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertNotNull

/** `mesh-identity.dat` round-trips under the keystore and refuses a tampered file (Phase 3). */
class MeshIdentityStoreJvmTest {
    private lateinit var storeDir: File
    private lateinit var dataDir: File

    @BeforeTest
    fun setUp() {
        storeDir = Files.createTempDirectory("giza-mesh-keystore").toFile()
        dataDir = Files.createTempDirectory("giza-mesh-identity").toFile()
        JvmKeyStore.lock()
        JvmKeyStore.unlock("correct horse battery staple".toCharArray(), storeDir)
    }

    @AfterTest
    fun tearDown() {
        JvmKeyStore.lock()
        storeDir.deleteRecursively()
        dataDir.deleteRecursively()
    }

    @Test
    fun `the state round-trips and its keys rebuild the same identity`() {
        val dir = dataDir.absolutePath.toPath()
        assertNull(MeshIdentityStore.load(dir))
        val (state, key) = MeshKeyRotation.current(MeshKeyState(nickname = "peer-abcde"), 1_767_000_000)
        MeshIdentityStore.write(dir, state.copy(bindings = mapOf(key.day to "{}")))
        val loaded = MeshIdentityStore.load(dir)!!
        assertEquals(state.keys, loaded.keys)
        assertEquals("{}", loaded.bindings[key.day])
        assertContentEquals(key.toIdentity("x").noise.publicKey, loaded.keys.single().toIdentity("x").noise.publicKey)
        assertEquals(key.toIdentity("x").peerId, loaded.keys.single().toIdentity("x").peerId)
        MeshIdentityStore.delete(dir)
        assertNull(MeshIdentityStore.load(dir))
    }

    @Test
    fun `the nearby key is made once, survives rotation and is written with the mesh keys`() {
        val dir = dataDir.absolutePath.toPath()
        val first = MeshKeyRotation.withNearbyKey(MeshKeyState(nickname = "peer-abcde"))
        val secret = assertNotNull(first.nearbySecret)
        assertEquals(secret, MeshKeyRotation.withNearbyKey(first).nearbySecret)
        assertEquals(secret, MeshKeyRotation.rotateNow(first, 1_767_000_000).nearbySecret)
        assertEquals(secret, MeshKeyRotation.withStable(first, true, 1_767_000_000).nearbySecret)
        assertTrue(secret !in first.toString(), "the key never reaches a log line")
        MeshIdentityStore.write(dir, first)
        assertEquals(secret, MeshIdentityStore.load(dir)?.nearbySecret)
    }

    @Test
    fun `a tampered file is refused rather than read`() {
        val dir = dataDir.absolutePath.toPath()
        MeshIdentityStore.write(dir, MeshKeyRotation.current(MeshKeyState(nickname = "n"), 1_767_000_000).first)
        val file = File(dataDir, "mesh-identity.dat")
        val bytes = file.readBytes()
        bytes[20] = (bytes[20].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertFails { MeshIdentityStore.load(dir) }
    }
}
