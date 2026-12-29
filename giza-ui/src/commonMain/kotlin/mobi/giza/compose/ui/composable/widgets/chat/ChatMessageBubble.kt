package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.outlined.SentimentSatisfied
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import mobi.giza.compose.database.model.ChatMessage
import mobi.giza.compose.database.model.intermdiate.LocalChatMessage
import mobi.giza.compose.extensions.toFormattedTimeAndDateString
import mobi.giza.compose.nostr.ChatMarkdown
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.private_to
import mobi.giza.compose.resources.private_to_you
import mobi.giza.compose.resources.view_reactions
import mobi.giza.compose.ui.composable.DisappearsIcon
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import mobi.giza.compose.ui.platform.rememberLocalNetworkPermission
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.ui.view.model.ChatMessageListViewModel
import org.jetbrains.compose.resources.stringResource

/**
 * One chat message as a bubble: the reader's own on the right, with the rest of the row left as
 * space, and everyone else's on the left (docs/thread-message-rendering.md, D4). The room's
 * transcript and a thread both draw their messages with it, so a change to how a message looks
 * is a change in both.
 *
 * What differs between the two places comes in as parameters: whether the message continues
 * its sender's run, a quote above the body, which hover actions it offers and the menu items
 * after the reactions. [below] is drawn under the bubble, on the bubble's side -- the room puts
 * a thread's reply count there.
 */
@Composable
internal fun ChatMessageBubble(
    localChatMessage: LocalChatMessage,
    viewModel: ChatMessageListViewModel,
    isGroupedContinuation: Boolean,
    isActionsMenuOpen: Boolean,
    /** Opens the message's menu, or null where it has nothing to offer. */
    onOpenActions: (() -> Unit)?,
    /**
     * Closes the menu. The bubble calls it before each action of its own, so a caller that
     * keeps the menu's state locally, as a thread does, need not repeat it.
     */
    onDismissActions: () -> Unit,
    onReactionError: () -> Unit,
    modifier: Modifier = Modifier,
    isHighlighted: Boolean = false,
    onReply: (() -> Unit)? = null,
    onReplyInThread: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    quote: (@Composable () -> Unit)? = null,
    /** The menu's items after the quick reactions and "View reactions". */
    menuItems: @Composable ColumnScope.() -> Unit = {},
    below: @Composable ColumnScope.() -> Unit = {},
) {
    val chatMessage = localChatMessage.chatMessage
    val isUserMessage = chatMessage.isUserMessage
    val clipboardManager = LocalClipboardManager.current
    val canReact = viewModel.canReactTo(chatMessage)
    val reactionTallies = viewModel.reactionTalliesFor(chatMessage)
    val selectedReactionEmojis = remember(reactionTallies) {
        reactionTallies.filter { it.mine }.mapTo(mutableSetOf()) { it.emoji }
    }
    val isRichMarkdown = remember(chatMessage.content) {
        ChatMarkdown.hasRichBlockFormatting(chatMessage.content)
    }
    val sideAlignment = if (isUserMessage) Alignment.End else Alignment.Start

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val rowWidth = maxWidth
        val rowInteractionSource = remember { MutableInteractionSource() }
        val isRowHovered by rowInteractionSource.collectIsHoveredAsState()

        Column(
            modifier = Modifier.fillMaxWidth().then(
                if (!isGroupedContinuation) {
                    Modifier.padding(top = MaterialTheme.spacing.space100)
                } else {
                    Modifier
                }
            ),
            horizontalAlignment = sideAlignment,
        ) {
            MessageBubbleWithHoverActions(
                isUserMessage = isUserMessage,
                isHovered = isRowHovered,
                isActionsMenuOpen = isActionsMenuOpen,
                interactionSource = rowInteractionSource,
                onReact = if (canReact) {
                    { viewModel.openReactionEmojiPicker(chatMessage) }
                } else {
                    null
                },
                onReply = onReply,
                onReplyInThread = onReplyInThread,
                onCopy = onCopy,
            ) {
                Card(
                    modifier = Modifier.widthIn(
                        max = if (!isUserMessage && isRichMarkdown) rowWidth * 0.92f else rowWidth * 0.8f
                    ).wrapContentWidth().testTag(UiTestTags.CHAT_MESSAGE_BUBBLE),
                    border = if (isHighlighted) {
                        BorderStroke(MaterialTheme.spacing.space25, MaterialTheme.colorScheme.primary)
                    } else {
                        null
                    },
                    colors = if (!isUserMessage && isRichMarkdown) {
                        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                    } else {
                        CardDefaults.cardColors()
                    },
                    onClick = { onOpenActions?.invoke() },
                ) {
                    Column(
                        modifier = Modifier.padding(MaterialTheme.spacing.space125),
                        horizontalAlignment = sideAlignment,
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                    ) {
                        if (!isUserMessage && !isGroupedContinuation) {
                            Text(
                                text = localChatMessage.profile?.humanReadableNameOrPubkey() ?: chatMessage.senderPublicKey,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                                color = ProfileColor.fromPublicKey(chatMessage.senderPublicKey),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }

                        // A readable direct message must never pass for a public one. The label
                        // says who the other party is, since that is the thing a reader would
                        // otherwise assume was the whole room.
                        if (chatMessage.messageType == ChatMessage.TYPE_DIRECT_MESSAGE) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.relatedGap),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Default.Lock,
                                    contentDescription = Decorative,
                                    modifier = Modifier.size(12.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = if (isUserMessage) {
                                        stringResource(Res.string.private_to, viewModel.nameFor(chatMessage.directMessageRecipientPublicKey))
                                    } else {
                                        stringResource(Res.string.private_to_you)
                                    },
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }

                        quote?.invoke()

                        // The message's files (docs/p2p-media-webtorrent.md, Phase 8), keyed as
                        // its reactions are: the inner event id, or the rumor's.
                        val messageAttachments = viewModel.attachmentsOf(localChatMessage)
                        if (messageAttachments.isNotEmpty()) {
                            val localNetworkPermission = rememberLocalNetworkPermission()
                            MessageAttachments(
                                attachments = messageAttachments,
                                progress = viewModel.transferProgress,
                                read = viewModel::readAttachment,
                                onRetry = { attachment ->
                                    if (!localNetworkPermission.granted) localNetworkPermission.request()
                                    viewModel.retryAttachment(attachment)
                                },
                                transfersRun = viewModel.canSendFiles,
                            )
                        }

                        // A file message with no caption has no words of its own to show.
                        if (messageAttachments.isEmpty() || chatMessage.content.isNotBlank()) {
                            ChatMessageBody(
                                content = chatMessage.content,
                                resolveName = viewModel::nameFor,
                                isNotesToSelf = viewModel.localChatRoom.isNotesToSelf,
                                onCopyText = { text ->
                                    copyChatText(
                                        clipboardManager = clipboardManager,
                                        text = text,
                                        isNotesToSelf = viewModel.localChatRoom.isNotesToSelf,
                                    )
                                },
                            )
                        }
                        // docs/link-previews.md, Phase 4: the preview its sender carried, never fetched here.
                        localChatMessage.linkPreview?.let { preview ->
                            val uriHandler = LocalUriHandler.current
                            LinkPreviewCard(preview = preview, onOpen = { uriHandler.openUri(preview.url) })
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = chatMessage.createdAt.toFormattedTimeAndDateString(),
                                style = MaterialTheme.typography.labelSmall,
                            )
                            chatMessage.expiresAt?.let { DisappearsIcon(it) }
                            if (isUserMessage) {
                                DeliveryStatusIcon(
                                    localChatMessage.deliveryStatus,
                                    isNotesToSelf = viewModel.localChatRoom.isNotesToSelf,
                                )
                            }
                        }
                    }
                }

                DropdownMenu(
                    expanded = isActionsMenuOpen,
                    onDismissRequest = onDismissActions,
                ) {
                    if (canReact) {
                        QuickReactionBar(
                            selectedEmojis = selectedReactionEmojis,
                            onSelectEmoji = { emoji ->
                                onDismissActions()
                                viewModel.toggleReaction(
                                    message = chatMessage,
                                    emoji = emoji,
                                    onError = { onReactionError() },
                                )
                            },
                            onOpenMore = {
                                onDismissActions()
                                viewModel.openReactionEmojiPicker(chatMessage)
                            },
                        )
                        HorizontalDivider()
                    }
                    if (reactionTallies.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(Res.string.view_reactions)) },
                            leadingIcon = {
                                Icon(Icons.Outlined.SentimentSatisfied, contentDescription = Decorative)
                            },
                            onClick = {
                                onDismissActions()
                                viewModel.openReactionDetails(chatMessage, null)
                            },
                        )
                    }
                    menuItems()
                }
            }

            if (reactionTallies.isNotEmpty()) {
                ReactionPillsRow(
                    tallies = reactionTallies,
                    onPillClick = { initialEmoji -> viewModel.openReactionDetails(chatMessage, initialEmoji) },
                    modifier = Modifier.padding(top = MaterialTheme.spacing.space25),
                    onAddReaction = if (canReact) {
                        { viewModel.openReactionEmojiPicker(chatMessage) }
                    } else {
                        null
                    },
                )
            }

            below()
        }
    }
}
