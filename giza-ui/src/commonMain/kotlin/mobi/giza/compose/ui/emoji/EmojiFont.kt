package mobi.giza.compose.ui.emoji

import androidx.compose.ui.text.font.FontFamily

/**
 * Platform color-emoji [FontFamily] for emoji-only UI slots (picker grid, reaction bar, pills),
 * or `null` on platforms whose system fallback already resolves full-color emoji glyphs.
 */
expect val EmojiFontFamily: FontFamily?
