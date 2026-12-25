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
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test
import kotlin.test.assertTrue
import mobi.giza.compose.managers.DeviceGroupReadError
import mobi.giza.compose.managers.DeviceGroupSnapshot
import mobi.giza.compose.managers.DeviceRosterStatus
import mobi.giza.compose.managers.IncomingLinkRequestItem
import mobi.giza.compose.managers.IncomingLinkRequestState
import mobi.giza.compose.managers.LinkedDeviceItem
import mobi.giza.compose.managers.NewDevicePairingPhase
import mobi.giza.compose.managers.SasEmojiSymbol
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

            // Phase 3 actions must not exist
            onNodeWithText("Add to chats").assertDoesNotExist()
            onNodeWithText("Bring history").assertDoesNotExist()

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
}
