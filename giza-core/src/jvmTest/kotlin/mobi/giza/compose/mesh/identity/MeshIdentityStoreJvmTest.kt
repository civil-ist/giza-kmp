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

/** `mesh-identity.dat` round-trips under the keystore, per profile, and refuses a tampered file (Phase 3). */
class MeshIdentityStoreJvmTest {
    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)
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
        assertNull(MeshIdentityStore.load(dir, alice))
        val (state, key) = MeshKeyRotation.current(MeshKeyState(nickname = "peer-abcde"), 1_767_000_000)
        MeshIdentityStore.write(dir, alice, state.copy(bindings = mapOf(key.day to "{}")))
        val loaded = MeshIdentityStore.load(dir, alice)!!
        assertEquals(state.keys, loaded.keys)
        assertEquals("{}", loaded.bindings[key.day])
        assertContentEquals(key.toIdentity("x").noise.publicKey, loaded.keys.single().toIdentity("x").noise.publicKey)
        assertEquals(key.toIdentity("x").peerId, loaded.keys.single().toIdentity("x").peerId)
        MeshIdentityStore.delete(dir)
        assertNull(MeshIdentityStore.load(dir, alice))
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
        MeshIdentityStore.write(dir, alice, first)
        assertEquals(secret, MeshIdentityStore.load(dir, alice)?.nearbySecret)
    }

    @Test
    fun `a tampered file is refused rather than read`() {
        val dir = dataDir.absolutePath.toPath()
        MeshIdentityStore.write(dir, alice, MeshKeyRotation.current(MeshKeyState(nickname = "n"), 1_767_000_000).first)
        val file = File(dataDir, "mesh-identity.dat")
        val bytes = file.readBytes()
        bytes[20] = (bytes[20].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertFails { MeshIdentityStore.load(dir, alice) }
    }

    @Test
    fun `each profile keeps its own keys, and writing one leaves the other's alone`() {
        val dir = dataDir.absolutePath.toPath()
        val now = 1_767_000_000L
        val a = MeshKeyRotation.withNearbyKey(MeshKeyRotation.current(MeshKeyState(nickname = "peer-aaaaa"), now).first)
        val b = MeshKeyRotation.withNearbyKey(MeshKeyRotation.current(MeshKeyState(nickname = "peer-bbbbb"), now).first)
        MeshIdentityStore.write(dir, alice, a)
        MeshIdentityStore.write(dir, bob.uppercase(), b) // an npub is one profile whatever its case
        assertEquals(a, MeshIdentityStore.load(dir, alice))
        assertEquals(b, MeshIdentityStore.load(dir, bob))
        assertTrue(a.keys.single().noisePrivate != b.keys.single().noisePrivate)
        assertTrue(a.nearbySecret != b.nearbySecret)
        MeshIdentityStore.write(dir, alice, a.copy(nickname = "renamed"))
        assertEquals(b, MeshIdentityStore.load(dir, bob))
    }

    @Test
    fun `a device-wide file from before is set aside, not handed to whichever profile asks`() {
        val dir = dataDir.absolutePath.toPath()
        File(dataDir, "mesh-identity.dat").writeBytes(byteArrayOf(1) + ByteArray(120))
        assertNull(MeshIdentityStore.load(dir, alice))
        MeshIdentityStore.write(dir, alice, MeshKeyState(nickname = "fresh"))
        assertEquals("fresh", MeshIdentityStore.load(dir, alice)?.nickname)
    }

    @Test
    fun `a file that cannot be read is never written over`() {
        val dir = dataDir.absolutePath.toPath()
        val a = MeshKeyRotation.current(MeshKeyState(nickname = "peer-aaaaa"), 1_767_000_000).first
        MeshIdentityStore.write(dir, alice, a)
        val file = File(dataDir, "mesh-identity.dat")
        val good = file.readBytes()
        // A keystore that is locked for now: the file is fine, but nothing can read it.
        JvmKeyStore.lock()
        assertFails { MeshIdentityStore.write(dir, bob, MeshKeyState(nickname = "bob")) }
        assertContentEquals(good, file.readBytes(), "bob's save replaced alice's keys")
        JvmKeyStore.unlock("correct horse battery staple".toCharArray(), storeDir)
        assertEquals(a, MeshIdentityStore.load(dir, alice))
        // A damaged file is refused too, and left for whoever can repair it.
        val damaged = good.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
        file.writeBytes(damaged)
        assertFails { MeshIdentityStore.write(dir, bob, MeshKeyState(nickname = "bob")) }
        assertContentEquals(damaged, file.readBytes())
    }
}
