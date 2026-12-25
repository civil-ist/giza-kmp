package mobi.giza.compose.nostr.media

import com.vitorpamplona.marmot.appComponents.EncryptedMediaPolicyV2

/**
 * "Allow peer-to-peer files", as a group's signed state says it. docs/p2p-media-webtorrent.md,
 * D6 and Phase 7.
 *
 * The setting is not a column anyone's device keeps: it is whether `webtorrent-v1` is on the
 * group's media policy (`0x800b`), which lives in the MLS GroupContext, so every member reads
 * the same answer from the same epoch and a change to it is a commit. In a governed room that
 * commit carries the group's signature, like every other change to the room.
 *
 * On by default: a new group starts with it on. Blossom stays on the policy beside it, because
 * the component needs a default endpoint and an endpoint's kind has to be allowed, and because
 * White Noise and any client that does not know `webtorrent-v1` fetch from there.
 */
object GroupMediaPolicy {
    /** A new group's policy: peer-to-peer files first, the spec's reference Blossom endpoint behind them. */
    val NEW_GROUP: EncryptedMediaPolicyV2 = withPeerToPeerFiles(null, allowed = true)

    /**
     * What [mobi.giza.compose.managers.MarmotGroupFactory] gives a new current-profile group:
     * [NEW_GROUP]. Putting the component in epoch 0 makes it required, so a joiner's KeyPackage
     * has to advertise `0x800b`; Giza's and marmot-kmp's do.
     */
    fun forNewGroups(): EncryptedMediaPolicyV2 = NEW_GROUP

    /** Whether [policy] allows peer-to-peer files. A group with no media policy does not. */
    fun allowsPeerToPeerFiles(policy: EncryptedMediaPolicyV2?): Boolean =
        policy?.allowedLocatorKinds?.contains(MediaLocators.WEBTORRENT_V1) == true

    /**
     * The new value of the media component that sets peer-to-peer files to [allowed] in a group
     * whose policy is [current], or null when it already says so and there is nothing to commit.
     */
    fun change(current: EncryptedMediaPolicyV2?, allowed: Boolean): ByteArray? =
        if (allowsPeerToPeerFiles(current) == allowed) null else withPeerToPeerFiles(current, allowed).encode()

    /**
     * [policy] with peer-to-peer files [allowed], everything else kept: the other kinds in their
     * order, and the endpoints, whose order is the group's upload priority. Turned on, the kind
     * goes first, as the locators in a message do (D3). A group with no policy starts from the
     * spec's reference one. Unchanged when it already says [allowed].
     */
    fun withPeerToPeerFiles(policy: EncryptedMediaPolicyV2?, allowed: Boolean): EncryptedMediaPolicyV2 {
        if (policy != null && allowsPeerToPeerFiles(policy) == allowed) return policy
        val base = policy ?: EncryptedMediaPolicyV2.REFERENCE
        val others = base.allowedLocatorKinds - MediaLocators.WEBTORRENT_V1
        return base.copy(allowedLocatorKinds = if (allowed) listOf(MediaLocators.WEBTORRENT_V1) + others else others)
    }
}
