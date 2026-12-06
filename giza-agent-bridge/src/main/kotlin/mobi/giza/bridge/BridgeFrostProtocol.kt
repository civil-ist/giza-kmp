package mobi.giza.bridge

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip01Core.core.toHexKey
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.XonlyPublicKey
import fr.acinq.bitcoin.crypto.dkg.chill.ChillDKG
import fr.acinq.bitcoin.crypto.frost.TweakCache
import fr.acinq.bitcoin.utils.Either
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import mobi.giza.compose.extensions.parseEventQuietlyOrNull

/**
 * Wire-compatible ChillDKG + FROST constants, tag parsers, and key derivation matching
 * Giza's `DkgRitualEvents`, `FrostSigningEvents`, `ChillDkgRitualManager`, and `SharedKeyDerivation`.
 */
object BridgeFrostProtocol {
    // Domain separators (must match Giza byte-for-byte — renaming breaks interoperability).
    private const val HOST_KEY_DERIVATION_TAG = "mantra/chilldkg/host-key/v1"
    private const val TWEAK_TAG = "mantra/shared-key/tweak/v1"

    val MARMOT_ADMIN_GROUP_PATH: List<Long> = listOf(9420L, 0L, 0L)

    // ChillDKG rumor kinds (30310..30316)
    const val DKG_PROPOSAL: Kind = 30310
    const val DKG_HOST_KEY: Kind = 30311
    const val DKG_ROUND_1: Kind = 30312
    const val DKG_COORDINATOR_ROUND_1: Kind = 30313
    const val DKG_ROUND_2: Kind = 30314
    const val DKG_CERTIFICATE: Kind = 30315
    const val DKG_FAILURE: Kind = 30316

    val DKG_KINDS: Set<Kind> = setOf(
        DKG_PROPOSAL,
        DKG_HOST_KEY,
        DKG_ROUND_1,
        DKG_COORDINATOR_ROUND_1,
        DKG_ROUND_2,
        DKG_CERTIFICATE,
        DKG_FAILURE,
    )

    // FROST signing rumor kinds (30320..30325, 30330)
    const val FROST_PROPOSAL: Kind = 30320
    const val FROST_NONCE: Kind = 30321
    const val FROST_SIGNER_SET: Kind = 30322
    const val FROST_PARTIAL_SIGNATURE: Kind = 30323
    const val FROST_SIGNATURE: Kind = 30324
    const val FROST_FAILURE: Kind = 30325
    const val GROUP_KEY_STATE_KIND: Kind = 30326
    const val FROST_DECLINE: Kind = 30330
    const val PR_APPROVAL_KIND: Kind = 31980

    /**
     * Completed FROST-signed event kinds that are intended to be published publicly to
     * Nostr relays by the session coordinator upon `COMPLETE` (e.g., `kind:31980` PR
     * quorum attestations for CI / NIP-34 verification). Internal Giza governance kinds
     * such as `30326` stay strictly private inside NIP-17/Marmot.
     */
    val PUBLIC_PUBLISH_KINDS: Set<Kind> = setOf(PR_APPROVAL_KIND)

    val FROST_KINDS: Set<Kind> = setOf(
        FROST_PROPOSAL,
        FROST_NONCE,
        FROST_SIGNER_SET,
        FROST_PARTIAL_SIGNATURE,
        FROST_SIGNATURE,
        FROST_FAILURE,
        FROST_DECLINE,
    )

    const val TAG_DKG_SESSION = "dkg_session"
    const val TAG_DKG_THRESHOLD = "dkg_threshold"
    const val TAG_SUBGROUP_PARENT = "subgroup_parent"
    const val TAG_SUBJECT = "subject"

    const val TAG_FROST_SESSION = "frost_session"
    const val TAG_FROST_KEY = "frost_key"
    const val TAG_FROST_SIGNERS = "frost_signers"
    const val TAG_FROST_GENERATION = "frost_generation"
    const val TAG_FROST_SILENT = "frost_silent"
    const val TAG_FROST_PATH = "frost_path"

    const val MAX_BATCH_SIZE = 64

    private val json = Json { ignoreUnknownKeys = true }

    fun isDkgKind(kind: Kind): Boolean = kind in DKG_KINDS
    fun isFrostKind(kind: Kind): Boolean = kind in FROST_KINDS

    fun deriveHostSecretKey(nostrPrivateKey: ByteArray): PrivateKey =
        PrivateKey(Crypto.sha256(HOST_KEY_DERIVATION_TAG.encodeToByteArray() + nostrPrivateKey))

    fun deriveHostPublicKey(nostrPrivateKey: ByteArray): PublicKey =
        ChillDKG.hostPublicKey(deriveHostSecretKey(nostrPrivateKey))

    data class DerivedSharedKey(
        val cache: TweakCache,
        val publicKey: XonlyPublicKey,
    ) {
        val hex: HexKey get() = publicKey.value.toByteArray().toHexKey()
    }

    fun deriveSharedKey(
        thresholdPublicKeyHex: HexKey,
        path: List<Long> = MARMOT_ADMIN_GROUP_PATH,
    ): DerivedSharedKey {
        val root = PublicKey(ByteVector(thresholdPublicKeyHex.hexToByteArray()))
        var cache = TweakCache.create(root)
        var current = cache.tweakedPublicKey
        for (index in path) {
            val scalar = tweakScalar(current, index)
            when (val tweaked = cache.tweak(scalar, isXonly = true)) {
                is Either.Left -> throw IllegalArgumentException(
                    "Could not derive $path at index $index",
                    tweaked.value,
                )
                is Either.Right -> {
                    cache = tweaked.value.first
                    current = tweaked.value.second
                }
            }
        }
        return DerivedSharedKey(cache = cache, publicKey = current)
    }

    fun marmotGroupId(
        thresholdPublicKeyHex: HexKey,
        path: List<Long> = MARMOT_ADMIN_GROUP_PATH,
    ): HexKey = deriveSharedKey(thresholdPublicKeyHex, path).hex

    fun formatPath(path: List<Long>): String = path.joinToString(separator = "/", prefix = "m/")

    private fun tweakScalar(parent: XonlyPublicKey, index: Long): ByteVector32 =
        ByteVector32(
            Crypto.sha256(
                TWEAK_TAG.encodeToByteArray() +
                    parent.value.toByteArray() +
                    byteArrayOf(
                        (index ushr 24).toByte(),
                        (index ushr 16).toByte(),
                        (index ushr 8).toByte(),
                        index.toByte(),
                    ),
            ),
        )

    fun tagValue(tags: Array<Array<String>>, name: String): String? =
        tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)

    fun parseDkgSessionId(tags: Array<Array<String>>): String? = tagValue(tags, TAG_DKG_SESSION)
    fun parseDkgThreshold(tags: Array<Array<String>>): Int? = tagValue(tags, TAG_DKG_THRESHOLD)?.toIntOrNull()
    fun parseSubgroupParent(tags: Array<Array<String>>): String? = tagValue(tags, TAG_SUBGROUP_PARENT)?.lowercase()
    fun parseSubject(tags: Array<Array<String>>): String? = tagValue(tags, TAG_SUBJECT)

    fun parseFrostSessionId(tags: Array<Array<String>>): String? = tagValue(tags, TAG_FROST_SESSION)
    fun parseFrostKey(tags: Array<Array<String>>): String? = tagValue(tags, TAG_FROST_KEY)
    fun parseFrostGeneration(tags: Array<Array<String>>): Int? {
        val raw = tagValue(tags, TAG_FROST_GENERATION) ?: return 0
        return raw.toIntOrNull()
    }

    fun parseFrostSignerIds(tags: Array<Array<String>>): List<Int>? {
        val raw = tagValue(tags, TAG_FROST_SIGNERS) ?: return null
        val ids = raw.split(",").map { it.trim().toIntOrNull() ?: return null }
        return ids.takeIf { it.isNotEmpty() }
    }

    fun parseParticipantsFromPTags(event: Event): Set<HexKey> =
        event.tags
            .filter { it.size >= 2 && it[0] == "p" && it[1].length == 64 }
            .mapTo(LinkedHashSet()) { it[1].lowercase() }
            .apply { add(event.pubKey.lowercase()) }

    fun assembleDkgTags(
        sessionId: String,
        recipients: List<HexKey>,
        threshold: Int? = null,
        parentChatRoomId: String? = null,
        subject: String? = null,
    ): Array<Array<String>> = buildList {
        recipients.sorted().forEach { add(arrayOf("p", it.lowercase())) }
        add(arrayOf(TAG_DKG_SESSION, sessionId))
        threshold?.let { add(arrayOf(TAG_DKG_THRESHOLD, it.toString())) }
        parentChatRoomId?.let { add(arrayOf(TAG_SUBGROUP_PARENT, it.lowercase())) }
        subject?.ifBlank { null }?.let { add(arrayOf(TAG_SUBJECT, it)) }
    }.toTypedArray()

    fun assembleFrostTags(
        sessionId: String,
        recipients: List<HexKey> = emptyList(),
        dkgSessionId: String? = null,
        signerIds: List<Int>? = null,
        generation: Int? = null,
    ): Array<Array<String>> = buildList {
        recipients.sorted().forEach { add(arrayOf("p", it.lowercase())) }
        add(arrayOf(TAG_FROST_SESSION, sessionId))
        dkgSessionId?.let { add(arrayOf(TAG_FROST_KEY, it)) }
        if (dkgSessionId != null && generation != null && generation > 0) {
            add(arrayOf(TAG_FROST_GENERATION, generation.toString()))
        }
        signerIds?.let { add(arrayOf(TAG_FROST_SIGNERS, it.joinToString(","))) }
    }.toTypedArray()

    fun encodeProposal(events: List<Event>): String =
        events.singleOrNull()?.toJson()
            ?: events.joinToString(separator = ",", prefix = "[", postfix = "]") { it.toJson() }

    fun decodeProposal(content: String): List<Event>? {
        val trimmed = content.trimStart()
        if (!trimmed.startsWith("[")) {
            return parseEventQuietlyOrNull(content)?.let { listOf(it) }
        }
        val elements = runCatching { json.parseToJsonElement(content).jsonArray }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return elements.map { el -> parseEventQuietlyOrNull(el.toString()) ?: return null }
    }

    fun joinPayload(parts: List<String>): String = parts.joinToString(",")

    fun splitPayload(content: String, expectedSize: Int): List<String>? {
        val parts = content.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return parts.takeIf { it.size == expectedSize }
    }

    fun unsignedEventOf(
        groupPubKeyHex: HexKey,
        kind: Kind,
        tags: Array<Array<String>>,
        content: String,
        createdAt: Long,
    ): Event {
        val pub = groupPubKeyHex.lowercase()
        return Event(
            id = EventHasher.hashId(
                pubKey = pub,
                createdAt = createdAt,
                kind = kind,
                tags = tags,
                content = content,
            ),
            pubKey = pub,
            createdAt = createdAt,
            kind = kind,
            tags = tags,
            content = content,
            sig = "",
        )
    }

    /**
     * Checks whether an unsigned `kind:30326` (`GroupKeyStateEvent`) is the exact generation-0
     * birth statement for a completed DKG ceremony held by this bridge.
     *
     * Strictly requires the exact three birth tags (`d`, `frost_key`, `frost_path`) with no
     * duplicates and no extra/augmented tags (such as generation, member-binding, retirement,
     * or subgroup parentage claims). Anything outside this exact birth statement requires
     * explicit owner review.
     */
    fun isSelfVerifiedGroupKeyState(
        events: List<Event>,
        dkgSessionId: String,
        thresholdPublicKeyHex: HexKey,
        derivedRoomIdHex: HexKey,
    ): Boolean {
        val single = events.singleOrNull() ?: return false
        if (single.kind != GROUP_KEY_STATE_KIND) return false
        if (single.tags.size != 3) return false
        if (single.tags.any { it.size != 2 }) return false

        val tagsByName = LinkedHashMap<String, String>(3)
        for (tag in single.tags) {
            val name = tag[0]
            if (name in tagsByName) return false
            tagsByName[name] = tag[1]
        }
        if (tagsByName.keys != BIRTH_KEY_STATE_TAGS) return false

        val dTag = tagsByName["d"]?.lowercase() ?: return false
        val keyTag = tagsByName[TAG_FROST_KEY] ?: return false
        val pathTag = tagsByName[TAG_FROST_PATH] ?: return false
        return single.content.equals(thresholdPublicKeyHex, ignoreCase = true) &&
            keyTag == dkgSessionId &&
            dTag == derivedRoomIdHex.lowercase() &&
            pathTag == formatPath(MARMOT_ADMIN_GROUP_PATH) &&
            single.pubKey.equals(derivedRoomIdHex, ignoreCase = true)
    }

    private val BIRTH_KEY_STATE_TAGS = setOf("d", TAG_FROST_KEY, TAG_FROST_PATH)
}
