package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.AddReaction
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vitorpamplona.quartz.nip01Core.core.HexKey
import mobi.giza.compose.database.model.Profile
import mobi.giza.compose.nostr.ChatReactions
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.add_reaction
import mobi.giza.compose.resources.filter_all_count
import mobi.giza.compose.resources.more_reactions_description
import mobi.giza.compose.resources.react_with
import mobi.giza.compose.resources.reaction_count_description
import mobi.giza.compose.resources.reactions
import mobi.giza.compose.resources.tap_to_remove
import mobi.giza.compose.resources.you
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.dialogs.ModalBottomSheet
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.emoji.EmojiCatalog
import mobi.giza.compose.ui.emoji.EmojiFontFamily
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * Horizontal bar of quick reaction emojis plus a "+" button to open the full emoji picker.
 */
@Composable
internal fun QuickReactionBar(
    selectedEmojis: Set<String>,
    onSelectEmoji: (String) -> Unit,
    onOpenMore: () -> Unit,
    modifier: Modifier = Modifier,
    quickEmojis: List<String> = ChatReactions.DEFAULT_QUICK_REACTIONS,
) {
    val selectedKeys = remember(selectedEmojis) {
        selectedEmojis.map { ChatReactions.emojiKey(it) }.toSet()
    }
    Row(
        modifier = modifier.padding(
            horizontal = MaterialTheme.spacing.space100,
            vertical = MaterialTheme.spacing.space25,
        ),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        quickEmojis.forEach { emoji ->
            val isSelected = ChatReactions.emojiKey(emoji) in selectedKeys
            val description = stringResource(Res.string.react_with, EmojiCatalog.labelFor(emoji))
            Surface(
                onClick = { onSelectEmoji(emoji) },
                shape = CircleShape,
                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                border = if (isSelected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .semantics {
                        contentDescription = description
                        selected = isSelected
                    },
            ) {
                Box(
                    modifier = Modifier.size(36.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = emoji,
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = EmojiFontFamily,
                    )
                }
            }
        }
        IconButton(onClick = onOpenMore) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = stringResource(Res.string.add_reaction),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Wrapping row of aggregated reaction pills under a message card.
 * Tapping a pill opens the reactor details sheet filtered to that emoji (or All for the `+N` pill).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReactionPillsRow(
    tallies: List<ChatReactions.ReactionTally>,
    onPillClick: (String?) -> Unit,
    modifier: Modifier = Modifier,
    onAddReaction: (() -> Unit)? = null,
) {
    if (tallies.isEmpty()) return
    val pills = remember(tallies) { ChatReactions.buildPills(tallies) }
    val addReactionLabel = stringResource(Res.string.add_reaction)
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
    ) {
        pills.forEach { pill ->
            val emoji = pill.emoji
            val description = if (emoji != null) {
                stringResource(Res.string.reaction_count_description, EmojiCatalog.labelFor(emoji), pill.count)
            } else {
                stringResource(Res.string.more_reactions_description, pill.omittedTypes)
            }
            val containerColor = if (pill.selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            }
            val contentColor = if (pill.selected) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            }
            val borderColor = if (pill.selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
            Surface(
                onClick = { onPillClick(pill.emoji) },
                shape = CircleShape,
                color = containerColor,
                contentColor = contentColor,
                border = BorderStroke(1.dp, borderColor),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 28.dp)
                    .semantics {
                        contentDescription = description
                        selected = pill.selected
                    },
            ) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = MaterialTheme.spacing.space100,
                        vertical = MaterialTheme.spacing.space25,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (emoji != null) {
                        Text(
                            text = emoji,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = EmojiFontFamily,
                        )
                        if (pill.count > 1) {
                            Text(
                                text = pill.count.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor,
                            )
                        }
                    } else {
                        Text(
                            text = "+${pill.omittedTypes}",
                            style = MaterialTheme.typography.labelSmall,
                            color = contentColor,
                        )
                    }
                }
            }
        }
        if (onAddReaction != null) {
            Surface(
                onClick = onAddReaction,
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 28.dp)
                    .semantics { contentDescription = addReactionLabel },
            ) {
                Box(
                    modifier = Modifier.padding(
                        horizontal = MaterialTheme.spacing.space75,
                        vertical = MaterialTheme.spacing.space25,
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AddReaction,
                        contentDescription = Decorative,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/**
 * Modal bottom sheet listing every reactor on a message, with emoji filter chips and
 * tap-to-remove for the viewer's own reactions.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReactionDetailsSheet(
    entries: List<ChatReactions.ReactionEntry>,
    viewerPublicKey: HexKey,
    canReact: Boolean,
    nameFor: (HexKey) -> String,
    profileFor: (HexKey) -> Profile?,
    onToggleReaction: (String) -> Unit,
    onDismiss: () -> Unit,
    initialEmoji: String? = null,
) {
    LaunchedEffect(entries.isEmpty()) {
        if (entries.isEmpty()) {
            onDismiss()
        }
    }
    var selectedEmoji by remember(initialEmoji) { mutableStateOf(initialEmoji) }
    LaunchedEffect(entries, selectedEmoji) {
        val filter = selectedEmoji ?: return@LaunchedEffect
        val key = ChatReactions.emojiKey(filter)
        if (entries.none { ChatReactions.emojiKey(it.emoji) == key }) {
            selectedEmoji = null
        }
    }
    val tallies = remember(entries, viewerPublicKey) {
        ChatReactions.tallyReactions(entries, viewerPublicKey)
    }
    val visibleEntries = remember(entries, selectedEmoji) {
        val filter = selectedEmoji
        if (filter == null) {
            entries
        } else {
            val key = ChatReactions.emojiKey(filter)
            entries.filter { ChatReactions.emojiKey(it.emoji) == key }
        }
    }
    val viewerLower = viewerPublicKey.lowercase()
    val canAddFilteredEmoji = canReact &&
        selectedEmoji != null &&
        visibleEntries.none { it.reactorPublicKey.equals(viewerLower, ignoreCase = true) }

    ModalBottomSheet(
        onDismiss = onDismiss,
        isContentScrollable = false,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
        ) {
            Text(
                text = stringResource(Res.string.reactions),
                style = MaterialTheme.typography.titleMedium,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space75),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space50),
            ) {
                FilterChip(
                    selected = selectedEmoji == null,
                    onClick = { selectedEmoji = null },
                    label = {
                        Text(stringResource(Res.string.filter_all_count, entries.size))
                    },
                )
                tallies.forEach { tally ->
                    val isSelected = selectedEmoji != null &&
                        ChatReactions.emojiKey(selectedEmoji!!) == ChatReactions.emojiKey(tally.emoji)
                    FilterChip(
                        selected = isSelected,
                        onClick = { selectedEmoji = tally.emoji },
                        label = {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space25),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = tally.emoji,
                                    fontFamily = EmojiFontFamily,
                                )
                                Text(tally.count.toString())
                            }
                        },
                    )
                }
            }

            if (canAddFilteredEmoji) {
                val filteredEmoji = selectedEmoji!!
                FilledTonalButton(
                    onClick = { onToggleReaction(filteredEmoji) },
                ) {
                    Text(stringResource(Res.string.react_with, filteredEmoji))
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp),
            ) {
                items(
                    items = visibleEntries,
                    key = { it.eventId },
                ) { entry ->
                    val isMine = entry.reactorPublicKey.equals(viewerLower, ignoreCase = true)
                    val rowContent: @Composable () -> Unit = {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            leadingContent = {
                                ProfileAvatar(
                                    size = 40.dp,
                                    publicKey = entry.reactorPublicKey,
                                    profile = profileFor(entry.reactorPublicKey),
                                )
                            },
                            headlineContent = {
                                Text(
                                    text = if (isMine) stringResource(Res.string.you) else nameFor(entry.reactorPublicKey),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            supportingContent = if (isMine && canReact) {
                                { Text(stringResource(Res.string.tap_to_remove)) }
                            } else {
                                null
                            },
                            trailingContent = {
                                Text(
                                    text = entry.emoji,
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontFamily = EmojiFontFamily,
                                )
                            },
                        )
                    }
                    if (isMine && canReact) {
                        Surface(
                            onClick = { onToggleReaction(entry.emoji) },
                            color = Color.Transparent,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            rowContent()
                        }
                    } else {
                        rowContent()
                    }
                }
            }
        }
    }
}
