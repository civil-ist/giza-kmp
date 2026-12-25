package mobi.giza.desktop.driver

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import fr.acinq.phoenix.PhoenixGlobal
import mobi.giza.compose.AppLifecycle
import mobi.giza.compose.ui.GizaApp
import mobi.giza.compose.GizaGlobal
import mobi.giza.compose.GizaRuntime
import mobi.giza.compose.PlatformContext
import mobi.giza.app.GizaAppHost
import mobi.giza.compose.defaultAppDataDir
import mobi.giza.compose.network.startPlatformNat64PrefixMonitoring
import mobi.giza.compose.resources.Res
import mobi.giza.compose.resources.compose_multiplatform
import mobi.giza.compose.security.DesktopProfileLock
import mobi.giza.compose.security.DesktopStoragePermissions
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.desktop.PassphraseGate
import org.jetbrains.compose.resources.painterResource
import java.awt.Dimension
import java.io.File
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

internal data class DriverArgs(
    val headless: Boolean,
    val socketPath: Path?,
    val dataDir: File?,
    val width: Int,
    val height: Int,
    val density: Float,
    val title: String,
)

internal fun parseDriverArgs(
    args: Array<String>,
    env: Map<String, String> = System.getenv(),
): DriverArgs {
    var headless = env["GIZA_UI_DRIVER_HEADLESS"] == "1"
    var socketPath = env["GIZA_UI_DRIVER_SOCKET"]?.takeIf { it.isNotBlank() }?.let(Path::of)
    var dataDir = env["GIZA_UI_DRIVER_DATA_DIR"]?.takeIf { it.isNotBlank() }?.let(::File)
    var width = 1100
    var height = 800
    var density = 1.0f
    var title = "Giza [UI Driver]"

    var i = 0
    while (i < args.size) {
        when (val arg = args[i]) {
            "--headless" -> headless = true
            "--windowed" -> headless = false
            "--socket" -> {
                i++
                socketPath = Path.of(args.getOrNull(i) ?: error("--socket requires a value"))
            }
            "--data-dir" -> {
                i++
                dataDir = File(args.getOrNull(i) ?: error("--data-dir requires a value"))
            }
            "--width" -> {
                i++
                width = args.getOrNull(i)?.toIntOrNull() ?: error("--width requires an integer")
            }
            "--height" -> {
                i++
                height = args.getOrNull(i)?.toIntOrNull() ?: error("--height requires an integer")
            }
            "--density" -> {
                i++
                density = args.getOrNull(i)?.toFloatOrNull() ?: error("--density requires a float")
            }
            "--title" -> {
                i++
                title = args.getOrNull(i) ?: error("--title requires a value")
            }
            else -> error("Unknown argument: $arg")
        }
        i++
    }
    return DriverArgs(
        headless = headless,
        socketPath = socketPath,
        dataDir = dataDir,
        width = width,
        height = height,
        density = density,
        title = title,
    )
}

/**
 * Test-only Compose Desktop entry point exposing a `0600` Unix domain socket UI driver over the
 * real [PassphraseGate], [GizaRuntime], and [GizaApp]. Supports both `--headless`
 * ([HeadlessUiDriverSurface]) and windowed ([WindowedUiDriverSurface]) modes.
 */
fun main(args: Array<String>) {
    val parsed = parseDriverArgs(args)
    val baseDir = parsed.dataDir?.absoluteFile ?: defaultAppDataDir(GizaAppHost.desktopDataDirName)
    val profileLock = DesktopProfileLock.acquire(baseDir)
    try {
        val appDir = DesktopStoragePermissions.prepareApplicationDirectory(baseDir)
        val socketPath = (parsed.socketPath ?: appDir.toPath().resolve("ui-driver.sock"))
            .toAbsolutePath()
            .normalize()

        if (parsed.headless) {
            runHeadlessDriver(parsed, appDir, socketPath)
        } else {
            runWindowedDriver(parsed, appDir, socketPath)
        }
        exitProcess(0)
    } catch (t: Throwable) {
        runCatching { profileLock.close() }
        throw t
    }
}

private fun runHeadlessDriver(
    args: DriverArgs,
    appDir: File,
    socketPath: Path,
) {
    System.setProperty("java.awt.headless", "true")
    val unlockedState = AtomicBoolean(false)
    val routeState = AtomicReference<String?>(null)
    val shutdownLatch = CountDownLatch(1)

    lateinit var surface: HeadlessUiDriverSurface
    surface = HeadlessUiDriverSurface(
        width = args.width,
        height = args.height,
        density = args.density,
    ) {
        DriverGizaRoot(
            appDir = appDir,
            onUnlockedChanged = { unlockedState.set(it) },
            onRouteChanged = { routeState.set(it) },
        )
    }

    val server = UiDriverServer(
        socketPath = socketPath,
        controller = UiDriverController(
            surface = surface,
            isUnlocked = { unlockedState.get() },
            currentRoute = { routeState.get() },
            onQuitRequested = { shutdownLatch.countDown() },
        ),
    )

    val cleanup = Thread {
        runCatching { server.close() }
        runCatching { surface.close() }
    }
    Runtime.getRuntime().addShutdownHook(cleanup)

    server.start()
    println("GIZA_UI_DRIVER_READY socket=$socketPath mode=headless pid=${ProcessHandle.current().pid()}")
    System.out.flush()

    shutdownLatch.await()
    runCatching { Runtime.getRuntime().removeShutdownHook(cleanup) }
    server.close()
    surface.close()
    exitProcess(0)
}

private fun runWindowedDriver(
    args: DriverArgs,
    appDir: File,
    socketPath: Path,
) {
    application {
        val unlockedState = remember { AtomicBoolean(false) }
        val routeState = remember { AtomicReference<String?>(null) }
        val serverRef = remember { AtomicReference<UiDriverServer?>(null) }

        Window(
            onCloseRequest = {
                serverRef.getAndSet(null)?.close()
                exitApplication()
            },
            title = args.title,
            icon = painterResource(Res.drawable.compose_multiplatform),
            state = rememberWindowState(width = args.width.dp, height = args.height.dp),
        ) {
            LaunchedEffect(window) {
                window.minimumSize = Dimension(400, 600)
            }

            DisposableEffect(window, socketPath) {
                val surface = WindowedUiDriverSurface(
                    window = window,
                    onClose = {
                        serverRef.getAndSet(null)?.close()
                        exitApplication()
                    },
                )
                val controller = UiDriverController(
                    surface = surface,
                    isUnlocked = { unlockedState.get() },
                    currentRoute = { routeState.get() },
                    onQuitRequested = {
                        javax.swing.SwingUtilities.invokeLater {
                            serverRef.getAndSet(null)?.close()
                            exitApplication()
                        }
                    },
                )
                val server = UiDriverServer(socketPath = socketPath, controller = controller)
                server.start()
                serverRef.set(server)
                println("GIZA_UI_DRIVER_READY socket=$socketPath mode=windowed pid=${ProcessHandle.current().pid()}")
                System.out.flush()

                onDispose {
                    serverRef.getAndSet(null)?.close()
                }
            }

            DriverGizaRoot(
                appDir = appDir,
                onUnlockedChanged = { unlockedState.set(it) },
                onRouteChanged = { routeState.set(it) },
            )
        }
    }
}

@Composable
private fun DriverGizaRoot(
    appDir: File,
    onUnlockedChanged: (Boolean) -> Unit,
    onRouteChanged: (String?) -> Unit,
) {
    var unlocked by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        AppLifecycle.enteredForeground()
    }
    LaunchedEffect(unlocked) {
        onUnlockedChanged(unlocked)
    }

    GizaTheme {
        if (unlocked) {
            val navController = rememberNavController()
            val currentEntry by navController.currentBackStackEntryAsState()
            LaunchedEffect(currentEntry) {
                onRouteChanged(currentEntry?.destination?.route)
            }
            val runtime = remember {
                AppLifecycle.keepConnected(AppLifecycle.KEEP_DESKTOP)
                val platformContext = PlatformContext(appDir)
                startPlatformNat64PrefixMonitoring(platformContext)
                GizaRuntime.getOrCreate {
                    GizaRuntime(
                        gizaGlobal = GizaGlobal(platformContext = platformContext),
                        phoenixGlobal = PhoenixGlobal(
                            ctx = fr.acinq.phoenix.utils.PlatformContext(applicationDir = appDir),
                        ),
                        host = mobi.giza.app.GizaAppHost,
                        presentation = mobi.giza.compose.ui.platform.ComposePresentationServices,
                    )
                }
            }
            GizaApp(
                navController = navController,
                runtime = runtime,
            )
        } else {
            PassphraseGate(
                appDir = appDir,
                onUnlocked = { unlocked = true },
            )
        }
    }
}
