package mobi.giza.compose.ui.theme

import androidx.compose.material3.ColorScheme

/**
 * A host's colours: the six schemes M3 selects between by dark mode and contrast, and the brand pair
 * (docs/giza-library.md, D14).
 *
 * Everything else in the theme -- spacing, type, shape, motion, breakpoints -- is the library's, and a
 * host does not pass it. civil.ist re-seeded its primary from #2563EB across these six and changed
 * nothing else; that is the shape of a rebrand this type is for. [Default] is the library's own
 * palette, the one Giza draws in.
 */
data class GizaColorSchemes(
    val light: ColorScheme,
    val dark: ColorScheme,
    val mediumContrastLight: ColorScheme,
    val mediumContrastDark: ColorScheme,
    val highContrastLight: ColorScheme,
    val highContrastDark: ColorScheme,
    val extendedLight: ExtendedColors,
    val extendedDark: ExtendedColors,
) {
    /** The scheme for [darkTheme] at [contrast]: one of the six. */
    fun schemeFor(darkTheme: Boolean, contrast: ThemeContrast): ColorScheme = when (contrast) {
        ThemeContrast.Standard -> if (darkTheme) dark else light
        ThemeContrast.Medium -> if (darkTheme) mediumContrastDark else mediumContrastLight
        ThemeContrast.High -> if (darkTheme) highContrastDark else highContrastLight
    }

    fun extendedFor(darkTheme: Boolean): ExtendedColors = if (darkTheme) extendedDark else extendedLight

    companion object {
        val Default = GizaColorSchemes(
            light = lightScheme,
            dark = darkScheme,
            mediumContrastLight = mediumContrastLightColorScheme,
            mediumContrastDark = mediumContrastDarkColorScheme,
            highContrastLight = highContrastLightColorScheme,
            highContrastDark = highContrastDarkColorScheme,
            extendedLight = ExtendedColors(bluePill = bluePillLight, redPill = redPillLight),
            extendedDark = ExtendedColors(bluePill = bluePillDark, redPill = redPillDark),
        )
    }
}
