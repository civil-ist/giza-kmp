package mobi.giza.compose.ui.composable

import mobi.giza.compose.setHostedContent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import mobi.giza.compose.managers.DeviceChatSyncSummary
import mobi.giza.compose.managers.DeviceGroupHistoryStatus
import mobi.giza.compose.managers.DeviceGroupReadError
import mobi.giza.compose.managers.DeviceGroupSnapshot
import mobi.giza.compose.managers.DeviceRosterStatus
import mobi.giza.compose.managers.IncomingLinkRequestItem
import mobi.giza.compose.managers.IncomingLinkRequestState
import mobi.giza.compose.managers.LinkedDeviceItem
import mobi.giza.compose.managers.NewDevicePairingPhase
import mobi.giza.compose.managers.SasEmojiSymbol
import mobi.giza.compose.managers.UnsyncedChatReason
import mobi.giza.compose.managers.UnsyncedChatSyncItem
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.state.DevicesUIState

@OptIn(ExperimentalTestApi::class)
class DevicesScreensJvmTest {
    private val owner = "a".repeat(64)
    private val sampleEmojis = listOf(
        SasEmojiSymbol(0, "🐶", "Dog"),
        SasEmojiSymbol(1, "🐱", "Cat"),
        SasEmojiSymbol(2, "🦁", "Lion"),
        SasEmojiSymbol(3, "🐎", "Horse"),
        SasEmojiSymbol(4, "🦄", "Unicorn"),
        SasEmojiSymbol(5, "🐷", "Pig"),
        SasEmojiSymbol(6, "🐘", "Elephant"),
    )

    @Test
    fun devicesScreenOptInOffHidesRosterAndStartLinking() = runDesktopComposeUiTest(width = 600, height = 1000) {
        val state = DevicesUIState(
            profilePublicKey = owner,
            isEligibleForDeviceGroups = true,
            isOptedIn = false,
            snapshot = null,
        )
        setHostedContent {
            GizaTheme {
                DevicesScreenContent(
                    uiState = state,
                    onToggleOptIn = {},
                    onRetryRefresh = {},
                    onOpenLinkDevice = {},
                    onOpenIncomingRequest = {},
                    onDeclineIncomingRequest = {},
                    onDismissIncomingRequest = {},
                    onSelectDevice = {},
                    onRenameDevice = { _, _ -> },
                    onSetKeepWhileInactive = { _, _ -> },
                    onRemoveDevice = { _, _, _ -> },
                    onCompleteLocalUnlink = {},
                    onClearFeedback = {},
                    onNavigateBack = {},
                )
            }
        }
        onNodeWithTag(UiTestTags.DEVICE_OPT_IN_SWITCH).assertIsDisplayed()
        onNodeWithTag(UiTestTags.START_LINKING_BUTTON).assertDoesNotExist()
        onNodeWithText("This device").assertDoesNotExist()
    }

    @Test
    fun devicesScreenShowsGroupedRosterOmitsPhase3AndShowsTruthfulRemovalCopy() =
        runDesktopComposeUiTest(width = 600, height = 1200) {
            val thisDevice = LinkedDeviceItem(
                slot = "slot-this",
                label = "Desktop Linux",
                client = "Giza",
                platform = "Linux",
                linkedAt = 1_700_000_000L,
                lastActiveAt = 1_700_000_500L,
                status = DeviceRosterStatus.ACTIVE,
                keepWhileInactive = false,
                isThisDevice = true,
                canRemove = false,
            )
            val otherDevice = LinkedDeviceItem(
                slot = "slot-other",
                label = "Field Phone",
                client = "Giza",
                platform = "Android",
                linkedAt = 1_700_000_100L,
                lastActiveAt = 1_700_000_600L,
                status = DeviceRosterStatus.ACTIVE,
                keepWhileInactive = true,
                isThisDevice = false,
                canRemove = true,
            )
            val removingDevice = LinkedDeviceItem(
                slot = "slot-removing",
                label = "Old Tablet",
                client = "Giza",
                platform = "iOS",
                linkedAt = 1_700_000_200L,
                lastActiveAt = 1_700_000_300L,
                status = DeviceRosterStatus.BEING_REMOVED,
                keepWhileInactive = false,
                isThisDevice = false,
                canRemove = false,
            )
            val state = DevicesUIState(
                profilePublicKey = owner,
                isEligibleForDeviceGroups = true,
                isOptedIn = true,
                selectedDeviceSlot = "slot-other",
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    ownSlot = "slot-this",
                    isLinked = true,
                    thisDevice = thisDevice,
                    otherDevices = listOf(otherDevice),
                    beingRemovedDevices = listOf(removingDevice),
                    hasLoadedSuccessfully = true,
                ),
            )
            var removeConfirmedCalled = false
            setHostedContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = state,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> removeConfirmedCalled = true },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }

            onNodeWithText("This device").assertIsDisplayed()
            onNodeWithText("Other devices").assertIsDisplayed()
            onNodeWithText("Being removed").assertIsDisplayed()
            onNodeWithText("Desktop Linux").assertIsDisplayed()
            onAllNodesWithText("Field Phone").assertCountEquals(2)
            onNodeWithText("Old Tablet").assertIsDisplayed()

            // Legacy superseded Phase 3a "Add to chats" action must not exist; "Bring chat history" does exist.
            onNodeWithText("Add to chats").assertDoesNotExist()
            onNodeWithTag(UiTestTags.DEVICE_BRING_HISTORY_SWITCH).assertIsDisplayed()

            // Remove flow shows truthful non-revocation & non-erasure copy
            onNodeWithTag(UiTestTags.DEVICE_REMOVE_BUTTON).performClick()
            onNodeWithText(
                "Removing a device removes its slot from the device group. It does not revoke your nsec secret key and does not erase local history already stored on the removed device.",
            ).assertIsDisplayed()
            onNodeWithTag(UiTestTags.DEVICE_REMOVE_CONFIRM_BUTTON).performClick()
            assertTrue(removeConfirmedCalled)
        }

    @Test
    fun linkDeviceScreenRequiresConsentDisplays7EmojisAndDoesNotShowLinkedBeforeFirstCommit() =
        runDesktopComposeUiTest(width = 600, height = 1000) {
            // 1. Consent gate on idle new device
            val idleState = DevicesUIState(
                profilePublicKey = owner,
                isEligibleForDeviceGroups = true,
                isOptedIn = true,
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    newDevicePairing = NewDevicePairingPhase.Idle,
                    hasLoadedSuccessfully = true,
                ),
            )
            setHostedContent {
                GizaTheme {
                    LinkDeviceScreenContent(
                        uiState = idleState,
                        incomingSessionId = null,
                        onStartLinking = { _, _ -> },
                        onConfirmNewDevice = {},
                        onRejectNewDevice = {},
                        onCancelNewDevice = {},
                        onFinishNewDevice = {},
                        onApproveIncoming = { _, _, _, _ -> },
                        onRejectIncoming = {},
                        onDeclineIncoming = {},
                        onFinishIncoming = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                    )
                }
            }
            onNodeWithTag(UiTestTags.START_LINKING_BUTTON).assertIsNotEnabled()
            onNodeWithTag(UiTestTags.LINK_CONSENT_CHECKBOX).performClick()
            onNodeWithTag(UiTestTags.START_LINKING_BUTTON).assertIsEnabled()

            // 2. Comparing 7-emoji SAS
            val comparingState = idleState.copy(
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    newDevicePairing = NewDevicePairingPhase.Comparing("s1", sampleEmojis),
                ),
            )
            setHostedContent {
                GizaTheme {
                    LinkDeviceScreenContent(
                        uiState = comparingState,
                        incomingSessionId = null,
                        onStartLinking = { _, _ -> },
                        onConfirmNewDevice = {},
                        onRejectNewDevice = {},
                        onCancelNewDevice = {},
                        onFinishNewDevice = {},
                        onApproveIncoming = { _, _, _, _ -> },
                        onRejectIncoming = {},
                        onDeclineIncoming = {},
                        onFinishIncoming = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                    )
                }
            }
            sampleEmojis.forEach { symbol ->
                onNodeWithText(symbol.description).assertIsDisplayed()
            }
            onNodeWithText("Linked").assertDoesNotExist()

            // 3. Incoming WaitingForFirstCommit must NOT display "Linked"
            val incomingWaitingCommit = idleState.copy(
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    incomingRequests = listOf(
                        IncomingLinkRequestItem(
                            sessionId = "s-in",
                            slot = "slot-new",
                            requestedAt = 1_700_000_000L,
                            state = IncomingLinkRequestState.WaitingForFirstCommit,
                        ),
                    ),
                ),
            )
            setHostedContent {
                GizaTheme {
                    LinkDeviceScreenContent(
                        uiState = incomingWaitingCommit,
                        incomingSessionId = "s-in",
                        onStartLinking = { _, _ -> },
                        onConfirmNewDevice = {},
                        onRejectNewDevice = {},
                        onCancelNewDevice = {},
                        onFinishNewDevice = {},
                        onApproveIncoming = { _, _, _, _ -> },
                        onRejectIncoming = {},
                        onDeclineIncoming = {},
                        onFinishIncoming = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                    )
                }
            }
            onNodeWithText("Linked").assertDoesNotExist()
            onNodeWithText("Waiting for the new device's first commit before marking it linked…").assertIsDisplayed()
        }

    @Test
    fun uninitializedAndReadErrorStatesDoNotRenderEmptyOrLinkableRoster() =
        runDesktopComposeUiTest(width = 600, height = 1000) {
            val loadingState = DevicesUIState(
                profilePublicKey = owner,
                isEligibleForDeviceGroups = true,
                isOptedIn = true,
                snapshot = null,
            )
            setHostedContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = loadingState,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                    )
                }
            }
            onNodeWithText("Loading").assertIsDisplayed()
            onNodeWithText("No device group is active yet. Link another Test app device or approve an incoming request to start.").assertDoesNotExist()
            onNodeWithTag(UiTestTags.START_LINKING_BUTTON).assertDoesNotExist()

            val failedState = loadingState.copy(
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    hasLoadedSuccessfully = false,
                    readError = DeviceGroupReadError.STATE_READ_FAILED,
                ),
            )
            setHostedContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = failedState,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                    )
                }
            }
            onNodeWithTag(UiTestTags.RETRY_DEVICES_BUTTON).assertIsDisplayed()
            onNodeWithText("No device group is active yet. Link another Test app device or approve an incoming request to start.").assertDoesNotExist()
            onNodeWithTag(UiTestTags.START_LINKING_BUTTON).assertDoesNotExist()

            setHostedContent {
                GizaTheme {
                    LinkDeviceScreenContent(
                        uiState = failedState,
                        incomingSessionId = null,
                        onStartLinking = { _, _ -> },
                        onConfirmNewDevice = {},
                        onRejectNewDevice = {},
                        onCancelNewDevice = {},
                        onFinishNewDevice = {},
                        onApproveIncoming = { _, _, _, _ -> },
                        onRejectIncoming = {},
                        onDeclineIncoming = {},
                        onFinishIncoming = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                    )
                }
            }
            onNodeWithText("Couldn't refresh device state").assertIsDisplayed()
            onNodeWithTag(UiTestTags.START_LINKING_BUTTON).assertDoesNotExist()
        }

    @Test
    fun linkedSuccessCopyDistinguishesRolesAndIncomingLabelStartsEmpty() =
        runDesktopComposeUiTest(width = 600, height = 1000) {
            val baseState = DevicesUIState(
                profilePublicKey = owner,
                isEligibleForDeviceGroups = true,
                isOptedIn = true,
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    newDevicePairing = NewDevicePairingPhase.Linked("s-new"),
                    hasLoadedSuccessfully = true,
                ),
            )
            setHostedContent {
                GizaTheme {
                    LinkDeviceScreenContent(
                        uiState = baseState,
                        incomingSessionId = null,
                        onStartLinking = { _, _ -> },
                        onConfirmNewDevice = {},
                        onRejectNewDevice = {},
                        onCancelNewDevice = {},
                        onFinishNewDevice = {},
                        onApproveIncoming = { _, _, _, _ -> },
                        onRejectIncoming = {},
                        onDeclineIncoming = {},
                        onFinishIncoming = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                    )
                }
            }
            onNodeWithText("First device-group commit succeeded. This device is now linked in the group.").assertIsDisplayed()

            val existingLinked = baseState.copy(
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    incomingRequests = listOf(
                        IncomingLinkRequestItem(
                            sessionId = "s-in",
                            slot = "slot-new",
                            requestedAt = 1_700_000_000L,
                            state = IncomingLinkRequestState.Linked,
                        ),
                    ),
                    hasLoadedSuccessfully = true,
                ),
            )
            setHostedContent {
                GizaTheme {
                    LinkDeviceScreenContent(
                        uiState = existingLinked,
                        incomingSessionId = "s-in",
                        onStartLinking = { _, _ -> },
                        onConfirmNewDevice = {},
                        onRejectNewDevice = {},
                        onCancelNewDevice = {},
                        onFinishNewDevice = {},
                        onApproveIncoming = { _, _, _, _ -> },
                        onRejectIncoming = {},
                        onDeclineIncoming = {},
                        onFinishIncoming = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                    )
                }
            }
            onNodeWithText("First device-group commit succeeded. The new device is now linked in the group.").assertIsDisplayed()

            var approvedLabel: String? = null
            val incomingComparing = baseState.copy(
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    incomingRequests = listOf(
                        IncomingLinkRequestItem(
                            sessionId = "s-in",
                            slot = "slot-new",
                            requestedAt = 1_700_000_000L,
                            state = IncomingLinkRequestState.Comparing(sampleEmojis, canApprove = true),
                        ),
                    ),
                    hasLoadedSuccessfully = true,
                ),
            )
            setHostedContent {
                GizaTheme {
                    LinkDeviceScreenContent(
                        uiState = incomingComparing,
                        incomingSessionId = "s-in",
                        onStartLinking = { _, _ -> },
                        onConfirmNewDevice = {},
                        onRejectNewDevice = {},
                        onCancelNewDevice = {},
                        onFinishNewDevice = {},
                        onApproveIncoming = { _, label, _, _ -> approvedLabel = label },
                        onRejectIncoming = {},
                        onDeclineIncoming = {},
                        onFinishIncoming = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                    )
                }
            }
            onNodeWithText("Desktop").assertDoesNotExist()
            onNodeWithText("Label for new device").assertIsDisplayed()
            onNodeWithTag(UiTestTags.LINK_CONSENT_CHECKBOX).performClick()
            onNodeWithTag(UiTestTags.LINK_CONFIRM_BUTTON).performClick()
            assertTrue(approvedLabel == "")
        }

    @Test
    fun devicesScreenRendersTruthfulChatSyncSummary() =
        runDesktopComposeUiTest(width = 600, height = 1400) {
            val thisDevice = LinkedDeviceItem(
                slot = "slot-this",
                label = "Desktop Linux",
                client = "Giza",
                platform = "Linux",
                linkedAt = 1_700_000_000L,
                lastActiveAt = 1_700_000_500L,
                status = DeviceRosterStatus.ACTIVE,
                keepWhileInactive = false,
                isThisDevice = true,
                canRemove = false,
            )

            // 1. Unlinked state hides ChatSyncSummaryCard
            val unlinkedState = DevicesUIState(
                profilePublicKey = owner,
                isEligibleForDeviceGroups = true,
                isOptedIn = true,
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    isLinked = false,
                    hasLoadedSuccessfully = true,
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = unlinkedState,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_CHAT_SYNC_CARD).assertDoesNotExist()

            // 2. Linked state with zero synced chats and singular remaining chat
            val singleRemainingState = DevicesUIState(
                profilePublicKey = owner,
                isEligibleForDeviceGroups = true,
                isOptedIn = true,
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    ownSlot = "slot-this",
                    isLinked = true,
                    thisDevice = thisDevice,
                    chatSyncSummary = DeviceChatSyncSummary(
                        syncedChatCount = 0,
                        remainingExpectedChats = 1L,
                    ),
                    hasLoadedSuccessfully = true,
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = singleRemainingState,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_CHAT_SYNC_CARD).performScrollTo().assertIsDisplayed()
            onNodeWithText("No chats enabled for multi-device sync yet").assertIsDisplayed()
            onNodeWithText("Waiting for 1 more multi-device chat from your other device…").assertIsDisplayed()

            // 3. Linked state with singular enabled chat and Notes to self
            val singularSummaryState = singleRemainingState.copy(
                snapshot = singleRemainingState.snapshot!!.copy(
                    chatSyncSummary = DeviceChatSyncSummary(
                        syncedChatCount = 1,
                        remainingExpectedChats = 0L,
                        unsyncedChats = listOf(
                            UnsyncedChatSyncItem(
                                chatRoomId = "notes",
                                name = "",
                                reason = UnsyncedChatReason.NON_MLS_NIP17,
                                isNotesToSelf = true,
                            ),
                        ),
                    ),
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = singularSummaryState,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_CHAT_SYNC_CARD).performScrollTo().assertIsDisplayed()
            onNodeWithText("1 chat enabled for multi-device sync").assertIsDisplayed()
            onNodeWithText("Notes to self — NIP-17 chat").assertIsDisplayed()

            // 4. Linked state with plural enabled chats, plural remaining, and all 4 unsynced reasons
            val fullSummaryState = DevicesUIState(
                profilePublicKey = owner,
                isEligibleForDeviceGroups = true,
                isOptedIn = true,
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    ownSlot = "slot-this",
                    isLinked = true,
                    thisDevice = thisDevice,
                    chatSyncSummary = DeviceChatSyncSummary(
                        syncedChatCount = 2,
                        remainingExpectedChats = 3L,
                        unsyncedChats = listOf(
                            UnsyncedChatSyncItem("r1", "Old Group", UnsyncedChatReason.LEGACY_PROFILE),
                            UnsyncedChatSyncItem("r2", "Team Room", UnsyncedChatReason.ACCOUNT_DEVICES_NOT_ENABLED),
                            UnsyncedChatSyncItem("r3", "Archived", UnsyncedChatReason.CLOSED_OR_LEFT),
                            UnsyncedChatSyncItem("r4", "Secret DM", UnsyncedChatReason.NON_MLS_NIP17),
                        ),
                    ),
                    hasLoadedSuccessfully = true,
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = fullSummaryState,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_CHAT_SYNC_CARD).performScrollTo().assertIsDisplayed()
            onNodeWithText("Chat sync").assertIsDisplayed()
            onNodeWithText("2 chats enabled for multi-device sync").assertIsDisplayed()
            onNodeWithText("Waiting for 3 more multi-device chats from your other device…").assertIsDisplayed()
            onNodeWithText("Old Group — Legacy Marmot profile").assertIsDisplayed()
            onNodeWithText("Team Room — Multi-device sync not enabled by an admin").assertIsDisplayed()
            onNodeWithText("Archived — Closed or left group").assertIsDisplayed()
            onNodeWithText("Secret DM — NIP-17 chat").assertIsDisplayed()
        }

    @Test
    fun devicesScreenRendersBringHistorySwitchAndTruthfulHistorySyncStatus() =
        runDesktopComposeUiTest(width = 600, height = 1400) {
            val thisDevice = LinkedDeviceItem(
                slot = "slot-this",
                label = "Desktop Linux",
                client = "Giza",
                platform = "Linux",
                linkedAt = 1_700_000_000L,
                lastActiveAt = 1_700_000_500L,
                status = DeviceRosterStatus.ACTIVE,
                keepWhileInactive = false,
                isThisDevice = true,
                canRemove = false,
                bringHistory = true,
            )

            // 1. Idle history sync + Bring chat history toggle
            val idleState = DevicesUIState(
                profilePublicKey = owner,
                isEligibleForDeviceGroups = true,
                isOptedIn = true,
                selectedDeviceSlot = "slot-this",
                snapshot = DeviceGroupSnapshot(
                    ownerPublicKey = owner,
                    ownSlot = "slot-this",
                    isLinked = true,
                    thisDevice = thisDevice,
                    historyStatus = DeviceGroupHistoryStatus(),
                    hasLoadedSuccessfully = true,
                ),
            )
            var toggled: Pair<String, Boolean>? = null
            var retryClicks = 0
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = idleState,
                        onToggleOptIn = {},
                        onRetryRefresh = { retryClicks++ },
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { slot, bring -> toggled = slot to bring },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_CARD).performScrollTo().assertIsDisplayed()
            onNodeWithText("History sync").assertIsDisplayed()
            onNodeWithText("No pending history transfers").assertIsDisplayed()

            onNodeWithTag(UiTestTags.DEVICE_BRING_HISTORY_SWITCH).assertIsDisplayed()
            onNodeWithText("Bring chat history").performClick()
            assertEquals("slot-this" to false, toggled)

            // 2. Active syncing + singular counts + incomplete history
            val syncingSingleState = idleState.copy(
                selectedDeviceSlot = null,
                snapshot = idleState.snapshot!!.copy(
                    historyStatus = DeviceGroupHistoryStatus(
                        owedHistoryCount = 1,
                        keptDeliveryCount = 1,
                        pendingOutboundDeliveryCount = 1,
                        incompleteHistoryChatIds = setOf("chat-1"),
                        hasRecoveryError = false,
                    ),
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = syncingSingleState,
                        onToggleOptIn = {},
                        onRetryRefresh = { retryClicks++ },
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_CARD).performScrollTo().assertIsDisplayed()
            onNodeWithText("Syncing chat history between linked devices…").assertIsDisplayed()
            onNodeWithText("1 history export waiting to send to a linked device").assertIsDisplayed()
            onNodeWithText("1 history delivery waiting for relay confirmation").assertIsDisplayed()
            onNodeWithText("1 incoming history delivery waiting to import").assertIsDisplayed()
            onNodeWithText("History is incomplete for 1 chat").assertIsDisplayed()
            onNodeWithText("Older messages may stay only on the device where they were first received.").assertIsDisplayed()

            // 3. Plural counts + recovery error + retry button
            val errorPluralState = idleState.copy(
                selectedDeviceSlot = null,
                snapshot = idleState.snapshot!!.copy(
                    historyStatus = DeviceGroupHistoryStatus(
                        owedHistoryCount = 2,
                        keptDeliveryCount = 3,
                        pendingOutboundDeliveryCount = 4,
                        incompleteHistoryChatIds = setOf("chat-1", "chat-2"),
                        hasRecoveryError = true,
                    ),
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = errorPluralState,
                        onToggleOptIn = {},
                        onRetryRefresh = { retryClicks++ },
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_CARD).performScrollTo().assertIsDisplayed()
            onNodeWithText("Couldn't read local history sync state. Retry to check again.").assertIsDisplayed()
            onNodeWithText("2 history exports waiting to send to linked devices").assertIsDisplayed()
            onNodeWithText("4 history deliveries waiting for relay confirmation").assertIsDisplayed()
            onNodeWithText("3 incoming history deliveries waiting to import").assertIsDisplayed()
            onNodeWithText("History is incomplete for 2 chats").assertIsDisplayed()
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_RETRY_BUTTON).performClick()
            assertEquals(1, retryClicks)

            // 4. Bring chat history switch is disabled when actionInProgress or FINISHING_LINK / BEING_REMOVED
            val finishingDevice = thisDevice.copy(status = DeviceRosterStatus.FINISHING_LINK)
            var disabledClickCount = 0
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = idleState.copy(
                            snapshot = idleState.snapshot!!.copy(thisDevice = finishingDevice),
                        ),
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> disabledClickCount++ },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithText("Bring chat history").performClick()
            assertEquals(0, disabledClickCount)

            // 5. Bring chat history switch disabled for BEING_REMOVED and actionInProgress
            val removingDevice = thisDevice.copy(status = DeviceRosterStatus.BEING_REMOVED)
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = idleState.copy(
                            snapshot = idleState.snapshot!!.copy(
                                thisDevice = null,
                                beingRemovedDevices = listOf(removingDevice),
                            ),
                        ),
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> disabledClickCount++ },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithText("Bring chat history").performClick()
            assertEquals(0, disabledClickCount)

            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = idleState.copy(actionInProgress = true),
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> disabledClickCount++ },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithText("Bring chat history").performClick()
            assertEquals(0, disabledClickCount)

            // 6. Retry button disabled when actionInProgress = true
            var disabledRetryClicks = 0
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = errorPluralState.copy(actionInProgress = true),
                        onToggleOptIn = {},
                        onRetryRefresh = { disabledRetryClicks++ },
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_RETRY_BUTTON).performScrollTo().performClick()
            assertEquals(0, disabledRetryClicks)

            // 7. Non-STABLE / non-linked visibility rules for HistorySyncStatusCard
            val nonLinkedPendingError = idleState.copy(
                selectedDeviceSlot = null,
                snapshot = idleState.snapshot!!.copy(
                    isLinked = false,
                    isFirstCommitPending = true,
                    historyStatus = DeviceGroupHistoryStatus(hasRecoveryError = true),
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = nonLinkedPendingError,
                        onToggleOptIn = {},
                        onRetryRefresh = { retryClicks++ },
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_CARD).performScrollTo().assertIsDisplayed()
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_RETRY_BUTTON).performClick()
            assertEquals(2, retryClicks)

            val nonLinkedSyncing = nonLinkedPendingError.copy(
                snapshot = nonLinkedPendingError.snapshot!!.copy(
                    historyStatus = DeviceGroupHistoryStatus(owedHistoryCount = 1),
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = nonLinkedSyncing,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_CARD).performScrollTo().assertIsDisplayed()

            val unlinkedWithError = nonLinkedPendingError.copy(
                snapshot = nonLinkedPendingError.snapshot!!.copy(
                    isUnlinked = true,
                    isFirstCommitPending = false,
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = unlinkedWithError,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_CARD).assertDoesNotExist()

            val nonLinkedIncompleteOnly = nonLinkedPendingError.copy(
                snapshot = nonLinkedPendingError.snapshot!!.copy(
                    historyStatus = DeviceGroupHistoryStatus(incompleteHistoryChatIds = setOf("chat-1")),
                ),
            )
            assertFalse(nonLinkedIncompleteOnly.snapshot!!.historyStatus.hasPendingWork)
            assertTrue(nonLinkedIncompleteOnly.snapshot!!.historyStatus.hasIncompleteHistory)
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = nonLinkedIncompleteOnly,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_CARD).performScrollTo().assertIsDisplayed()
            onNodeWithText("History is incomplete for 1 chat").assertIsDisplayed()

            val nonLinkedIdle = nonLinkedPendingError.copy(
                snapshot = nonLinkedPendingError.snapshot!!.copy(
                    historyStatus = DeviceGroupHistoryStatus(),
                ),
            )
            setContent {
                GizaTheme {
                    DevicesScreenContent(
                        uiState = nonLinkedIdle,
                        onToggleOptIn = {},
                        onRetryRefresh = {},
                        onOpenLinkDevice = {},
                        onOpenIncomingRequest = {},
                        onDeclineIncomingRequest = {},
                        onDismissIncomingRequest = {},
                        onSelectDevice = {},
                        onRenameDevice = { _, _ -> },
                        onSetKeepWhileInactive = { _, _ -> },
                        onSetBringHistory = { _, _ -> },
                        onRemoveDevice = { _, _, _ -> },
                        onCompleteLocalUnlink = {},
                        onClearFeedback = {},
                        onNavigateBack = {},
                        nowSeconds = { 1_700_001_000L },
                    )
                }
            }
            onNodeWithTag(UiTestTags.DEVICE_HISTORY_SYNC_CARD).assertDoesNotExist()
        }
}
