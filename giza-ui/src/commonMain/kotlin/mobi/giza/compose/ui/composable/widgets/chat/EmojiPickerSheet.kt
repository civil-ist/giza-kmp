package mobi.giza.compose.ui.composable.widgets.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SportsSoccer
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.outlined.SentimentSatisfied
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.clear_search
import mobi.giza.compose.resources.emoji_category_activities
import mobi.giza.compose.resources.emoji_category_animals
import mobi.giza.compose.resources.emoji_category_flags
import mobi.giza.compose.resources.emoji_category_food
import mobi.giza.compose.resources.emoji_category_objects
import mobi.giza.compose.resources.emoji_category_recent
import mobi.giza.compose.resources.emoji_category_smileys
import mobi.giza.compose.resources.emoji_category_symbols
import mobi.giza.compose.resources.emoji_category_travel
import mobi.giza.compose.resources.no_emojis_found
import mobi.giza.compose.resources.search_emojis
import mobi.giza.compose.ui.composable.widgets.Decorative
import mobi.giza.compose.ui.composable.widgets.dialogs.ModalBottomSheet
import mobi.giza.compose.ui.emoji.EmojiCatalog
import mobi.giza.compose.ui.emoji.EmojiCatalog.EmojiCategory
import mobi.giza.compose.ui.emoji.EmojiFontFamily
import mobi.giza.compose.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * Shared full emoji picker modal bottom sheet for message reactions and composer emoji insertion.
 */
@Composable
internal fun EmojiPickerSheet(
    recentEmojis: List<String>,
    onEmojiPicked: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismiss = onDismiss,
        skipPartiallyExpanded = true,
        isContentScrollable = false,
        internalPadding = PaddingValues(
            start = MaterialTheme.spacing.containerPadding,
            end = MaterialTheme.spacing.containerPadding,
            bottom = MaterialTheme.spacing.space150,
        ),
    ) {
        EmojiPickerContent(
            recentEmojis = recentEmojis,
            onEmojiPicked = { emoji ->
                onEmojiPicked(emoji)
                onDismiss()
            },
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.75f),
        )
    }
}

@Composable
internal fun EmojiPickerContent(
    recentEmojis: List<String>,
    onEmojiPicked: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by remember { mutableStateOf("") }
    val searching = query.isNotBlank()
    val sections = remember(query, recentEmojis) {
        if (searching) {
            EmojiCatalog.searchSections(query)
        } else {
            EmojiCatalog.browseSections(recentEmojis)
        }
    }
    val sectionOffsets = remember(sections) {
        var idx = 0
        sections.map { section ->
            (section.category to idx).also { idx += section.emojis.size + 1 }
        }
    }
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val activeCategory by remember(gridState, sectionOffsets) {
        derivedStateOf {
            sectionOffsets.lastOrNull { it.second <= gridState.firstVisibleItemIndex }?.first
                ?: sections.firstOrNull()?.category
        }
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.itemGap),
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(Res.string.search_emojis)) },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = Decorative,
                )
            },
            trailingIcon = if (query.isNotEmpty()) {
                {
                    IconButton(onClick = { query = "" }) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(Res.string.clear_search),
                        )
                    }
                }
            } else {
                null
            },
        )

        if (searching && sections.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(Res.string.no_emojis_found),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 48.dp),
                state = gridState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = MaterialTheme.spacing.space100),
            ) {
                sections.forEach { section ->
                    item(
                        key = "header:${section.category.id}",
                        span = { GridItemSpan(maxLineSpan) },
                    ) {
                        Text(
                            text = emojiCategoryTitle(section.category),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(
                                top = MaterialTheme.spacing.space100,
                                bottom = MaterialTheme.spacing.space50,
                            ),
                        )
                    }
                    itemsIndexed(
                        items = section.emojis,
                        key = { index, emoji -> "${section.category.id}:$index:$emoji" },
                    ) { _, emoji ->
                        val label = EmojiCatalog.labelFor(emoji)
                        Surface(
                            onClick = { onEmojiPicked(emoji) },
                            shape = CircleShape,
                            color = Color.Transparent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .minimumInteractiveComponentSize()
                                .semantics { contentDescription = label },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = emoji,
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontFamily = EmojiFontFamily,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (!searching && sections.isNotEmpty()) {
            HorizontalDivider()
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(
                    items = sections,
                    key = { it.category.id },
                ) { section ->
                    val isSelected = section.category == activeCategory
                    val title = emojiCategoryTitle(section.category)
                    IconButton(
                        onClick = {
                            val target = sectionOffsets.firstOrNull { it.first == section.category }?.second
                            if (target != null) {
                                scope.launch { gridState.animateScrollToItem(target) }
                            }
                        },
                        colors = IconButtonDefaults.iconButtonColors(
                            containerColor = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                Color.Transparent
                            },
                            contentColor = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        ),
                        modifier = Modifier.semantics { selected = isSelected },
                    ) {
                        Icon(
                            imageVector = emojiCategoryIcon(section.category),
                            contentDescription = title,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun emojiCategoryTitle(category: EmojiCategory): String = when (category) {
    EmojiCategory.RECENT -> stringResource(Res.string.emoji_category_recent)
    EmojiCategory.SMILEYS_AND_PEOPLE -> stringResource(Res.string.emoji_category_smileys)
    EmojiCategory.ANIMALS_AND_NATURE -> stringResource(Res.string.emoji_category_animals)
    EmojiCategory.FOOD_AND_DRINK -> stringResource(Res.string.emoji_category_food)
    EmojiCategory.ACTIVITIES -> stringResource(Res.string.emoji_category_activities)
    EmojiCategory.TRAVEL_AND_PLACES -> stringResource(Res.string.emoji_category_travel)
    EmojiCategory.OBJECTS -> stringResource(Res.string.emoji_category_objects)
    EmojiCategory.SYMBOLS -> stringResource(Res.string.emoji_category_symbols)
    EmojiCategory.FLAGS -> stringResource(Res.string.emoji_category_flags)
}

private fun emojiCategoryIcon(category: EmojiCategory): ImageVector = when (category) {
    EmojiCategory.RECENT -> Icons.Default.History
    EmojiCategory.SMILEYS_AND_PEOPLE -> Icons.Outlined.SentimentSatisfied
    EmojiCategory.ANIMALS_AND_NATURE -> Icons.Default.Pets
    EmojiCategory.FOOD_AND_DRINK -> Icons.Default.Restaurant
    EmojiCategory.ACTIVITIES -> Icons.Default.SportsSoccer
    EmojiCategory.TRAVEL_AND_PLACES -> Icons.Default.Public
    EmojiCategory.OBJECTS -> Icons.Default.Lightbulb
    EmojiCategory.SYMBOLS -> Icons.Default.Tag
    EmojiCategory.FLAGS -> Icons.Default.Flag
}
