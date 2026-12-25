package mobi.giza.compose.ui.emoji

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import java.io.File
import java.util.concurrent.TimeUnit

private val CANDIDATE_EMOJI_FONT_PATHS = listOf(
    "/usr/share/fonts/truetype/noto/NotoColorEmoji.ttf",
    "/usr/share/fonts/noto/NotoColorEmoji.ttf",
    "/usr/share/fonts/google-noto-emoji/NotoColorEmoji.ttf",
    "/usr/share/fonts/google-noto-color-emoji-fonts/NotoColorEmoji.ttf",
    "/usr/share/fonts/truetype/twemoji/TwemojiMozilla.ttf",
    "/run/current-system/sw/share/X11/fonts/NotoColorEmoji.ttf",
    "/System/Library/Fonts/Apple Color Emoji.ttc",
    "C:\\Windows\\Fonts\\seguiemj.ttf",
)

private val ALLOWED_FONT_EXTENSIONS = setOf("ttf", "ttc", "otf")

internal fun findSystemEmojiFontFile(): File? {
    CANDIDATE_EMOJI_FONT_PATHS.firstOrNull { path ->
        val file = File(path)
        file.isFile && file.canRead()
    }?.let { return File(it) }

    val osName = System.getProperty("os.name").orEmpty().lowercase()
    if ("windows" in osName) return null

    return runCatching {
        val process = ProcessBuilder("fc-match", "-f", "%{file}", "emoji")
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(2, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return@runCatching null
        }
        if (process.exitValue() != 0) return@runCatching null
        val path = process.inputStream.bufferedReader().readText().trim()
        val file = File(path)
        if (file.isFile && file.canRead() && file.extension.lowercase() in ALLOWED_FONT_EXTENSIONS) {
            file
        } else {
            null
        }
    }.getOrNull()
}

actual val EmojiFontFamily: FontFamily? by lazy {
    val file = findSystemEmojiFontFile() ?: return@lazy null
    runCatching { FontFamily(Font(file)) }.getOrNull()
}
