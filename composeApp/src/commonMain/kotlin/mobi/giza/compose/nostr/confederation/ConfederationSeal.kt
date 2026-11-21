package mobi.giza.compose.nostr.confederation

import com.vitorpamplona.quartz.nip01Core.core.HexKey
import com.vitorpamplona.quartz.nip01Core.core.hexToByteArray
import com.vitorpamplona.quartz.nip44Encryption.Nip44v2
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.PrivateKey
import mobi.giza.compose.extensions.toHex

/**
 * Sealing a group's admin list so that only the coordinator can read it, and so that every member
 * of the group can check the seal holds what the group agreed to (docs/confederation.md, D5).
 *
 * Nobody holds a group's secret key, so the seal cannot be NIP-44 *from* the group. It is from an
 * ephemeral secret `e` that the member proposing the acceptance chooses and hands to the group
 * inside its own encryption ([mobi.giza.compose.nostr.confederation.tags.ConfederationSealTag]).
 * With `e` fixed, and the nonce derived from it, NIP-44 v2 is a function: the same list seals to
 * the same bytes on every device, and a member who sees a different admin list in the group
 * gets different bytes and declines.
 *
 * The coordinator opens it with `ECDH(coordinator secret, E)`. Any member of the group could
 * too, since they were given `e` -- and they already know the list. Nobody else can.
 */
object ConfederationSeal {
    /** A protocol tag, spelled the house way: a hash input, not a brand. */
    const val NONCE_TAG = "mantra/confederation/seal-nonce/v1"

    private val nip44 = Nip44v2()

    data class Sealed(val content: String, val ephemeralPublicKey: HexKey)

    /** `E = e·G`, x-only, as it goes in the acceptance's `epk` tag. */
    fun ephemeralPublicKey(ephemeralSecret: ByteArray): HexKey =
        PrivateKey(ephemeralSecret).publicKey().xOnly().value.toHex()

    /** The NIP-44 nonce: bound to `e` and to the proposal, so one `e` never seals twice under one nonce for two proposals. */
    fun nonce(ephemeralSecret: ByteArray, proposalId: HexKey): ByteArray =
        Crypto.taggedHash(ephemeralSecret + proposalId.hexToByteArray(), NONCE_TAG).toByteArray()

    fun seal(ephemeralSecret: ByteArray, coordinator: HexKey, adminList: ConfederationAdminList): Sealed {
        val conversationKey = nip44.computeConversationKey(ephemeralSecret, coordinator.hexToByteArray())
        val content = nip44.encryptWithNonce(
            adminList.encode(),
            conversationKey,
            nonce(ephemeralSecret, adminList.proposalId),
        ).encodePayload()
        return Sealed(content = content, ephemeralPublicKey = ephemeralPublicKey(ephemeralSecret))
    }

    /**
     * Whether [content] and [ephemeralPublicKey] are exactly what sealing [expected] to
     * [coordinator] under [ephemeralSecret] gives. What every signer of an acceptance checks.
     */
    fun reproduces(
        ephemeralSecret: ByteArray,
        coordinator: HexKey,
        expected: ConfederationAdminList,
        content: String,
        ephemeralPublicKey: HexKey,
    ): Boolean = runCatching {
        val sealed = seal(ephemeralSecret, coordinator, expected)
        sealed.content == content && sealed.ephemeralPublicKey == ephemeralPublicKey
    }.getOrDefault(false)

    /**
     * The conversation key one acceptance was sealed under, as the coordinator computes it. It
     * opens that acceptance and nothing else, which is why the coordinator can hand it to the
     * ceremony's participants (D7).
     */
    fun conversationKey(coordinatorSecret: ByteArray, ephemeralPublicKey: HexKey): ByteArray =
        nip44.computeConversationKey(coordinatorSecret, ephemeralPublicKey.hexToByteArray())

    /** The admin list sealed in [content], or null if [conversationKey] does not open it or it is not one. */
    fun open(conversationKey: ByteArray, content: String): ConfederationAdminList? = runCatching {
        ConfederationAdminList.decode(nip44.decrypt(content, conversationKey))
    }.getOrNull()
}
