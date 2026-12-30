package mobi.giza.compose.mesh.identity

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.Kind
import com.vitorpamplona.quartz.nip01Core.crypto.verify
import com.vitorpamplona.quartz.nip01Core.signers.EventTemplate
import com.vitorpamplona.quartz.nip01Core.signers.NostrSigner
import mobi.giza.compose.mesh.wire.toLowerHex

/**
 * The mesh binding (docs/bluetooth-mesh.md, D4 step 3): "this npub is reachable at this Noise key
 * until then", signed by the npub. It travels only inside a Noise session, after a presence tag has
 * matched, and is never published to a relay.
 *
 * ```
 * kind 30436, content "", tags [["noise", <32-byte static key hex>], ["expiration", <unix seconds>]]
 * ```
 *
 * A receiver accepts one only when it verifies, names the session's own remote static key (so a
 * binding copied into another session is worthless), has not expired, does not claim more than
 * [MAX_LIFETIME_SECONDS], and is signed by the npub the tag matched.
 */
object MeshBinding {
    const val KIND: Kind = 30436
    const val NOISE_TAG = "noise"

    /** A day's key, or one of seven pre-signed for a remote signer, plus a day's slack. */
    const val MAX_LIFETIME_SECONDS: Long = 8 * 24 * 60 * 60

    /** How far ahead of this device's clock a binding's `created_at` may be. */
    const val MAX_CLOCK_SKEW_SECONDS: Long = 10 * 60

    fun template(noiseStatic: ByteArray, createdAt: Long, expiresAt: Long): EventTemplate<Event> {
        require(noiseStatic.size == 32) { "a Noise static key is 32 bytes" }
        require(expiresAt > createdAt && expiresAt - createdAt <= MAX_LIFETIME_SECONDS) { "a binding lives at most eight days" }
        return EventTemplate(
            createdAt = createdAt,
            kind = KIND,
            tags = arrayOf(arrayOf(NOISE_TAG, noiseStatic.toLowerHex()), arrayOf("expiration", expiresAt.toString())),
            content = "",
        )
    }

    suspend fun sign(signer: NostrSigner, noiseStatic: ByteArray, createdAt: Long, expiresAt: Long): Event =
        signer.sign(template(noiseStatic, createdAt, expiresAt))

    /**
     * The npub [event] binds to [remoteStatic], when it is one of [acceptable] and every check passes;
     * null otherwise. [acceptable] is the matched contact, or the matched group's members.
     */
    fun verify(event: Event, remoteStatic: ByteArray, acceptable: Set<HexKey>, nowSeconds: Long): HexKey? {
        if (event.kind != KIND) return null
        if (event.pubKey !in acceptable) return null
        val noise = event.tags.singleOrNull { it.size >= 2 && it[0] == NOISE_TAG }?.get(1) ?: return null
        if (noise != remoteStatic.toLowerHex()) return null
        val expiresAt = event.tags.singleOrNull { it.size >= 2 && it[0] == "expiration" }?.get(1)?.toLongOrNull() ?: return null
        if (expiresAt <= nowSeconds) return null
        if (event.createdAt > nowSeconds + MAX_CLOCK_SKEW_SECONDS) return null
        if (expiresAt - event.createdAt > MAX_LIFETIME_SECONDS) return null
        if (!runCatching { event.verify() }.getOrDefault(false)) return null
        return event.pubKey
    }

    fun expiresAt(event: Event): Long? =
        event.tags.singleOrNull { it.size >= 2 && it[0] == "expiration" }?.get(1)?.toLongOrNull()
}
