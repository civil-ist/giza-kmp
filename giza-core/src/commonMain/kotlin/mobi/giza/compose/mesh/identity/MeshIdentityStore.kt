package mobi.giza.compose.mesh.identity

import co.touchlab.kermit.Logger
import com.vitorpamplona.crypto.random.RandomInstance
import fr.acinq.bitcoin.crypto.Digest
import fr.acinq.bitcoin.crypto.hmac
import fr.acinq.phoenix.PhoenixGlobal
import fr.acinq.phoenix.managers.SeedManager
import fr.acinq.phoenix.security.KeyStoreNames
import fr.acinq.phoenix.security.keyStoreDecryption
import fr.acinq.phoenix.security.keyStoreEncryption
import fr.acinq.phoenix.utils.AtomicFileWrite
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mobi.giza.compose.mesh.engine.MeshIdentity
import mobi.giza.compose.mesh.noise.NoiseKeyPair
import mobi.giza.compose.mesh.wire.MeshSigningKey
import mobi.giza.compose.mesh.wire.hexToBytesOrNull
import mobi.giza.compose.mesh.wire.toLowerHex
import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.SYSTEM
import okio.buffer
import okio.use

/** One day's mesh keys: the Noise static key and the announce key. */
@Serializable
data class StoredMeshKey(val day: Long, val noisePrivate: String, val signingSeed: String) {
    fun toIdentity(nickname: String, giza: Boolean = true): MeshIdentity = MeshIdentity(
        NoiseKeyPair.fromPrivate(noisePrivate.hexToBytesOrNull() ?: error("stored Noise key is not hex")),
        MeshSigningKey.fromSeed(signingSeed.hexToBytesOrNull() ?: error("stored signing seed is not hex")),
        nickname,
        giza,
    )

    override fun toString(): String = "StoredMeshKey(day=$day)"

    companion object {
        fun generate(day: Long): StoredMeshKey {
            val noise = NoiseKeyPair.generate()
            return StoredMeshKey(day, noise.privateKey().toLowerHex(), MeshSigningKey.generate().seed().toLowerHex())
        }
    }
}

/**
 * Everything the mesh keeps on this device (D4 step 1):
 *
 * - [keys]: today's keys, and up to a week ahead for a profile whose signer is remote, so its
 *   bindings can be signed in one go while the signer is reachable;
 * - [bindings]: those pre-signed bindings, as event JSON, filed by day;
 * - [stable]: true while talking to bitchat users is on (D14), which keeps one key indefinitely;
 * - [nickname]: the announce's nickname, a random label unless the person set a Nearby name.
 */
@Serializable
data class MeshKeyState(
    val version: Int = 1,
    val nickname: String,
    val stable: Boolean = false,
    val keys: List<StoredMeshKey> = emptyList(),
    val bindings: Map<Long, String> = emptyMap(),
    /** Whether the current key has been in a public `0x53` (D13): turning that off rotates it. */
    val announcedPublicly: Boolean = false,
    /**
     * The device's nearby Nostr key, hex (D14): what bitchat favourites know this phone by. One per
     * device, never a profile's key, and kept when the mesh keys rotate.
     */
    val nearbySecret: String? = null,
) {
    override fun toString(): String = "MeshKeyState(nickname=$nickname, stable=$stable, keys=${keys.map { it.day }})"
}

/**
 * Daily rotation, pure: what the state is today, and which key to use. A rotating identity drops
 * past days' keys and their bindings; a stable one keeps its single key whatever the day.
 */
object MeshKeyRotation {
    /** Seven days ahead of today, for pre-signed bindings (D4). */
    const val DAYS_AHEAD: Int = 7

    fun current(state: MeshKeyState, nowSeconds: Long): Pair<MeshKeyState, StoredMeshKey> {
        if (state.stable) {
            val key = state.keys.firstOrNull() ?: StoredMeshKey.generate(PresenceTags.utcDay(nowSeconds))
            return state.copy(keys = listOf(key)) to key
        }
        val today = PresenceTags.utcDay(nowSeconds)
        val kept = state.keys.filter { it.day >= today }
        val key = kept.firstOrNull { it.day == today } ?: StoredMeshKey.generate(today)
        val keys = (kept.filter { it.day != today } + key).sortedBy { it.day }
        return state.copy(keys = keys, bindings = state.bindings.filterKeys { it >= today }) to key
    }

    /** Keys for today and the next [DAYS_AHEAD] days, generating the missing ones. */
    fun ahead(state: MeshKeyState, nowSeconds: Long): MeshKeyState {
        val (base, _) = current(state, nowSeconds)
        if (base.stable) return base
        val today = PresenceTags.utcDay(nowSeconds)
        val have = base.keys.associateBy { it.day }
        return base.copy(keys = (today..today + DAYS_AHEAD).map { have[it] ?: StoredMeshKey.generate(it) })
    }

    /** A fresh key now: on the person's request, and when "anyone nearby" is turned off (D13). */
    fun rotateNow(state: MeshKeyState, nowSeconds: Long): MeshKeyState {
        val today = PresenceTags.utcDay(nowSeconds)
        return state.copy(keys = listOf(StoredMeshKey.generate(today)), bindings = emptyMap(), announcedPublicly = false)
    }

    /** Making the identity stable keeps today's key; making it rotate again starts a fresh one. */
    fun withStable(state: MeshKeyState, stable: Boolean, nowSeconds: Long): MeshKeyState = when {
        stable == state.stable -> state
        stable -> current(state, nowSeconds).let { (s, key) -> s.copy(stable = true, keys = listOf(key), bindings = emptyMap()) }
        else -> rotateNow(state.copy(stable = false), nowSeconds)
    }

    /** The state with a nearby key, made the first time talking with bitchat users is on (D14). */
    fun withNearbyKey(state: MeshKeyState): MeshKeyState =
        if (state.nearbySecret != null) state
        else state.copy(nearbySecret = fr.acinq.bitcoin.PrivateKey(RandomInstance.bytes(32)).value.toByteArray().toLowerHex())

    /** A short random label, never a display name (D4). */
    fun randomNickname(): String {
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        return "peer-" + RandomInstance.bytes(5).joinToString("") { alphabet[(it.toInt() and 0xFF) % alphabet.length].toString() }
    }
}

/**
 * `mesh-identity.dat`: [MeshKeyState] encrypted under the platform keystore and authenticated with a
 * keystore-wrapped HMAC key, the envelope [mobi.giza.compose.identity.remote.HostKeySeedStore] uses
 * (docs/storage-security.md).
 */
object MeshIdentityStore {
    private const val FILE_NAME = "mesh-identity.dat"
    private const val TEMPORARY_FILE_NAME = "temporary_mesh_identity.dat"
    private const val VERSION: Byte = 1
    private const val IV_LENGTH = 16
    private const val HMAC_KEY_LENGTH = 32
    private const val TAG_LENGTH = 32
    private val json = Json { ignoreUnknownKeys = true }
    private val log = Logger.withTag("MeshIdentityStore")

    fun load(phoenixGlobal: PhoenixGlobal): MeshKeyState? = load(SeedManager.getDatadir(phoenixGlobal.ctx))

    fun write(phoenixGlobal: PhoenixGlobal, state: MeshKeyState) = write(SeedManager.getDatadir(phoenixGlobal.ctx), state)

    /** The stored state, or null when there is none yet. Throws when a file exists but cannot be read. */
    internal fun load(dir: Path): MeshKeyState? {
        val file = dir.resolve(FILE_NAME)
        if (!FileSystem.SYSTEM.exists(file)) return null
        val bytes = FileSystem.SYSTEM.source(file).buffer().use { it.readByteArray() }
        return try {
            decrypt(bytes)
        } catch (e: Exception) {
            log.e("failed to read the mesh identity: ${e::class.simpleName}")
            throw e
        }
    }

    internal fun write(dir: Path, state: MeshKeyState) {
        val bytes = encrypt(state)
        AtomicFileWrite.writeVerified(
            dir = dir,
            fileName = FILE_NAME,
            temporaryFileName = TEMPORARY_FILE_NAME,
            bytes = bytes,
            check = { readBack -> readBack.contentEquals(bytes) },
            onMismatch = { IllegalStateException("failed to write the mesh identity: read-back mismatch") },
        )
    }

    /** Forgets every mesh key: the privacy teardown. */
    internal fun delete(dir: Path) {
        FileSystem.SYSTEM.delete(dir.resolve(FILE_NAME), mustExist = false)
    }

    private fun encrypt(state: MeshKeyState): ByteArray {
        val payload = json.encodeToString(MeshKeyState.serializer(), state).encodeToByteArray()
        val (iv, ciphertext) = keyStoreEncryption(KeyStoreNames.KEY_NO_AUTH, payload)
        val hmacKey = RandomInstance.bytes(HMAC_KEY_LENGTH)
        val (wrappedKeyIv, wrappedKey) = keyStoreEncryption(KeyStoreNames.KEY_NO_AUTH, hmacKey)
        return Buffer().writeByte(VERSION.toInt()).write(iv).write(wrappedKeyIv)
            .writeInt(ciphertext.size).writeInt(wrappedKey.size)
            .write(ciphertext).write(wrappedKey).write(tag(hmacKey, iv, ciphertext))
            .readByteArray()
    }

    private fun decrypt(bytes: ByteArray): MeshKeyState {
        val s = Buffer().write(bytes)
        require(s.readByte() == VERSION) { "unhandled mesh identity version" }
        require(s.size >= 2 * IV_LENGTH + 8 + TAG_LENGTH) { "mesh identity file is truncated" }
        val iv = s.readByteArray(IV_LENGTH.toLong())
        val wrappedKeyIv = s.readByteArray(IV_LENGTH.toLong())
        val ciphertextLength = s.readInt()
        val wrappedKeyLength = s.readInt()
        require(ciphertextLength >= 0 && wrappedKeyLength >= 0) { "mesh identity has a negative length" }
        require(s.size == ciphertextLength.toLong() + wrappedKeyLength + TAG_LENGTH) { "mesh identity has inconsistent lengths" }
        val ciphertext = s.readByteArray(ciphertextLength.toLong())
        val wrappedKey = s.readByteArray(wrappedKeyLength.toLong())
        val storedTag = s.readByteArray(TAG_LENGTH.toLong())
        val hmacKey = keyStoreDecryption(KeyStoreNames.KEY_NO_AUTH, wrappedKeyIv, wrappedKey)
        require(hmacKey.size == HMAC_KEY_LENGTH) { "mesh identity HMAC key has the wrong length" }
        val expected = tag(hmacKey, iv, ciphertext)
        var difference = 0
        for (i in expected.indices) difference = difference or (expected[i].toInt() xor storedTag[i].toInt())
        require(difference == 0) { "mesh identity authentication failed" }
        val payload = keyStoreDecryption(KeyStoreNames.KEY_NO_AUTH, iv, ciphertext).decodeToString()
        return json.decodeFromString(MeshKeyState.serializer(), payload)
    }

    private fun tag(key: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray =
        Digest.sha256().hmac(key, Buffer().writeByte(VERSION.toInt()).write(iv).write(ciphertext).readByteArray(), 64)
}
