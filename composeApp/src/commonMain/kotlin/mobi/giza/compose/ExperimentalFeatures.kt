package mobi.giza.compose

/**
 * Features built but not shipped: on in a debug or development build, off in a
 * release one, and overridable in tests.
 *
 * Share rotation (docs/frost-share-refresh.md, D4) stays here until upstream
 * drops "experimental" from the secp256k1-zkp enrollment module and the
 * frost_refresh module has had independent review. Off, the app offers no
 * rotation or repair, and declines a rotation it is asked to take part in,
 * out loud.
 */
object ExperimentalFeatures {
    /** Set by a test that has to see the build a release would be. */
    var shareRefreshOverride: Boolean? = null

    val shareRefresh: Boolean
        get() = shareRefreshOverride ?: isDevelopmentBuild()

    /** Set by a test that has to see the build a release would be. */
    var storedSecretsOverride: Boolean? = null

    /**
     * A member storing a secret they hold with the group, by trusted dealer
     * (docs/group-stored-secrets.md, D14). Off in a release while the FROST module beneath it is
     * experimental: off, the app offers nothing and deals nothing, and a holder asked to take a
     * share declines out loud rather than dropping the deal.
     */
    val storedSecrets: Boolean
        get() = storedSecretsOverride ?: isDevelopmentBuild()

    /** Set by a test that has to see the build a release would be. */
    var confederationOverride: Boolean? = null

    /**
     * Groups agreeing in public to form a confederation (docs/confederation.md). Off in a
     * release while upstream calls the confederation module experimental: off, the app
     * offers nothing, listens for nothing and publishes nothing. A device still declines,
     * out loud, a confederation event it finds wrong -- that is a refusal, not a feature.
     */
    val confederation: Boolean
        get() = confederationOverride ?: isDevelopmentBuild()

    /** Set by a test that has to see the build a release would be. */
    var groupDirectMessagesOverride: Boolean? = null

    /**
     * A group sending and receiving NIP-17 at its own npub, through its admins' shares
     * (docs/group-threshold-ecdh.md, D15). Off in a release until the device run has passed:
     * off, nothing subscribes for the group's mail and no round is answered. The refusals --
     * a kind 13 or 10050 a device cannot check -- run whatever this says.
     */
    val groupDirectMessages: Boolean
        get() = groupDirectMessagesOverride ?: isDevelopmentBuild()

    /** Set by a test that has to see the build a release would be. */
    var groupInboxOverride: Boolean? = null

    /**
     * A group that can be written to privately (docs/group-inbox.md): an inbox key its admins
     * make together and the group announces, the messages sent to it, and replies the quorum
     * signs. Off in a release while NIP-4E is a draft: off, the app offers no inbox, starts no
     * ceremony and listens for nothing. A device still declines, out loud, an inbox
     * announcement or a reply it finds wrong -- that is a refusal, not a feature.
     */
    val groupInbox: Boolean
        get() = groupInboxOverride ?: isDevelopmentBuild()

    /** Set by a test that has to see the build a release would be. */
    var backgroundSyncOverride: Boolean? = null

    /**
     * Syncing while the app is off screen (docs/notifications-and-background-sync.md, D12): the
     * WorkManager worker, the iOS background tasks, Android's Stay connected and the desktop tray.
     * Off in a release until a device run says the pass behaves. Notifications while the app runs
     * are not behind it: they carry no protocol risk.
     */
    val backgroundSync: Boolean
        get() = backgroundSyncOverride ?: isDevelopmentBuild()

    /** Set by a test that has to see the build a release would be. */
    var hermesProfilesOverride: Boolean? = null

    /**
     * Provisioning and managing Hermes AI agents over NIP-98 HTTPS (`agents.civil.ist`).
     * Off in release builds until the Giza Marmot agent bridge (Milestone 2) ships.
     */
    val hermesProfiles: Boolean
        get() = hermesProfilesOverride ?: isDevelopmentBuild()

    /** Set only by internal device-group dogfooding. Off in every build unless explicitly enabled. */
    var deviceGroupsOverride: Boolean? = null

    val deviceGroups: Boolean
        get() = deviceGroupsOverride == true
}

/** Whether this is a debug or development build of the app, rather than a release. */
expect fun isDevelopmentBuild(): Boolean
