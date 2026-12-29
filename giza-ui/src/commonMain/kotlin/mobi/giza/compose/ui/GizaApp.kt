package mobi.giza.compose.ui

import mobi.giza.compose.ui.extension.GizaUiExtensions
import mobi.giza.compose.ui.extension.LocalHostRoomDetailRows
import mobi.giza.compose.ui.extension.LocalQrLogo
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import mobi.giza.compose.ui.platform.LocalGizaHost
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.network.ktor3.KtorNetworkFetcherFactory
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.network.SafeRemoteMediaHttpClient
import mobi.giza.compose.ui.composable.navigation.GizaNavHost
import mobi.giza.compose.ui.composable.widgets.ProvideSnackbarHost
import mobi.giza.compose.ui.theme.GizaTheme

/**
 * Coil's default ktor fetcher builds a bare `HttpClient()`, whose engine is whichever the
 * classpath happens to serve first. Pin the singleton loader to the platform engine wrapped
 * with [SafeRemoteMediaHttpClient] (HTTPS-only public hosts, validated redirects, timeouts,
 * and response limits).
 */
private val imageHttpClient by lazy { SafeRemoteMediaHttpClient.create() }

@Composable
fun GizaApp(
    navController: NavHostController,
    runtime: GizaRuntime,
    /** The host's colours, screens and navigation items (docs/giza-library.md, Phase 5). */
    ui: GizaUiExtensions = GizaUiExtensions.NONE,
) {
    setSingletonImageLoaderFactory { context ->
        ImageLoader.Builder(context)
            .components {
                add(KtorNetworkFetcherFactory(httpClient = { imageHttpClient }))
            }
            .build()
    }

    // Whose app this is, for every sentence in the catalogue that names it (docs/giza-library.md, Phase 3).
    CompositionLocalProvider(
        LocalGizaHost provides runtime.host,
        LocalQrLogo provides ui.qrLogo,
        LocalHostRoomDetailRows provides ui.roomDetailRows,
    ) {
        GizaTheme(colorSchemes = ui.colorSchemes) {
            Surface(
                modifier = Modifier.fillMaxSize()
            ) {
                // One host state for the whole app rather than one per screen. Only one
                // Scaffold is composed at a time under a NavHost, so the message renders in
                // whichever screen is on top -- and a view model coroutine reporting an
                // outcome does not have to be handed a state through the parameter list of
                // every composable between it and the Scaffold.
                ProvideSnackbarHost {
                    GizaNavHost(
                        runtime = runtime,
                        navController = navController,
                        ui = ui,
                    )
                }
            }
        }
    }
}
