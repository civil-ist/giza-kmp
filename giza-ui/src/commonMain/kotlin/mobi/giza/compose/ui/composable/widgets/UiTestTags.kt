package mobi.giza.compose.ui.composable.widgets

/**
 * Stable semantic `Modifier.testTag` identifiers shared across Android, iOS, and Desktop UI
 * automation. Keep values lowercase kebab-case and additive so external harnesses do not break.
 */
object UiTestTags {
    const val PASSPHRASE_INPUT = "passphrase-input"
    const val PASSPHRASE_UNLOCK = "passphrase-unlock"
    const val PASSPHRASE_ERROR = "passphrase-error"

    const val NAVIGATE_BACK = "navigate-back"

    fun navDestination(name: String): String = "nav-${name.lowercase()}"

    const val HOME_NEW_CHAT = "home-new-chat"

    fun homeTab(name: String): String = "home-tab-${name.lowercase()}"

    fun chatRoomItem(chatRoomId: String): String = "chat-room-$chatRoomId"

    const val CHAT_COMPOSER_INPUT = "chat-composer-input"
    const val CHAT_SEND_BUTTON = "chat-send-button"
    const val CHAT_EMOJI_BUTTON = "chat-emoji-button"

    const val THREAD_COMPOSER_INPUT = "thread-composer-input"
    /** A message's bubble, in the room or in a thread (docs/thread-message-rendering.md). */
    const val CHAT_MESSAGE_BUBBLE = "chat-message-bubble"
    const val THREAD_SEND_BUTTON = "thread-send-button"
    const val THREAD_EMOJI_BUTTON = "thread-emoji-button"

    const val LANDING_SIGN_IN = "landing-sign-in"
    const val LANDING_CREATE_PROFILE = "landing-create-profile"
    const val LANDING_LEARN_MORE = "landing-learn-more"

    const val DKG_APPROVE_BUTTON = "dkg-approve-button"
    const val DKG_NOT_NOW_BUTTON = "dkg-not-now-button"

    const val FROST_APPROVE_BUTTON = "frost-approve-button"
    const val FROST_DECLINE_BUTTON = "frost-decline-button"

    const val LINKED_DEVICES_ENTRY = "linked-devices-entry"
    const val DEVICE_OPT_IN_SWITCH = "device-opt-in-switch"
    const val START_LINKING_BUTTON = "start-linking-button"
    const val RETRY_DEVICES_BUTTON = "retry-devices-button"
    const val COMPLETE_LOCAL_UNLINK_BUTTON = "complete-local-unlink-button"
    const val LINK_CONSENT_CHECKBOX = "link-consent-checkbox"
    const val CHAT_ROOM_MULTI_DEVICE_ROW = "chat-room-multi-device-row"
    const val LINK_CONFIRM_BUTTON = "link-confirm-button"
    const val LINK_MISMATCH_BUTTON = "link-mismatch-button"
    const val LINK_CANCEL_BUTTON = "link-cancel-button"
    const val DEVICE_AUTH_PASSPHRASE_FIELD = "device-auth-passphrase-field"
    const val DEVICE_AUTH_CONFIRM_BUTTON = "device-auth-confirm-button"
    const val DEVICE_RENAME_INPUT = "device-rename-input"
    const val DEVICE_RENAME_SAVE_BUTTON = "device-rename-save-button"
    const val DEVICE_KEEP_INACTIVE_SWITCH = "device-keep-inactive-switch"
    const val DEVICE_BRING_HISTORY_SWITCH = "device-bring-history-switch"
    const val DEVICE_CHAT_SYNC_CARD = "device-chat-sync-card"
    const val DEVICE_HISTORY_SYNC_CARD = "device-history-sync-card"
    const val DEVICE_HISTORY_SYNC_RETRY_BUTTON = "device-history-sync-retry-button"
    const val DEVICE_REMOVE_BUTTON = "device-remove-button"
    const val DEVICE_REMOVE_CONFIRM_BUTTON = "device-remove-confirm-button"
    const val DEVICE_REMOVE_RETIRED_BUTTON = "device-remove-retired-button"
    const val DEVICE_REMOVE_COMPROMISED_BUTTON = "device-remove-compromised-button"
    const val DEVICE_ALLOW_REMOTE_APPROVAL_SWITCH = "device-allow-remote-approval-switch"
    const val DEVICE_SHARE_ROTATION_QUEUE_CARD = "device-share-rotation-queue-card"
    const val DEVICE_PENDING_REMOTE_SIGNING_CARD = "device-pending-remote-signing-card"
    const val DEVICE_OUTBOUND_REMOTE_SIGNING_CARD = "device-outbound-remote-signing-card"
    const val FROST_REMOTE_SIGNING_CARD = "frost-remote-signing-card"
    const val FROST_REMOTE_APPROVE_BUTTON = "frost-remote-approve-button"
    const val FROST_REMOTE_DECLINE_BUTTON = "frost-remote-decline-button"
    const val FROST_ANCHOR_PENDING_REMOTE_CARD = "frost-anchor-pending-remote-card"
    const val FROST_ANCHOR_CONFIRM_REMOTE_BUTTON = "frost-anchor-confirm-remote-button"
    const val FROST_ANCHOR_REJECT_REMOTE_BUTTON = "frost-anchor-reject-remote-button"

    fun deviceRotateRoomSharesButton(chatRoomId: String): String = "device-rotate-shares-$chatRoomId"

    fun deviceDismissRotationButton(dkgSessionId: String): String = "device-dismiss-rotation-$dkgSessionId"

    fun deviceReviewRemoteSigningButton(requestId: String): String = "device-review-remote-sign-$requestId"

    fun deviceConfirmRemoteSigningButton(requestId: String): String = "device-confirm-remote-sign-$requestId"

    fun deviceRejectRemoteSigningButton(requestId: String): String = "device-reject-remote-sign-$requestId"
}
