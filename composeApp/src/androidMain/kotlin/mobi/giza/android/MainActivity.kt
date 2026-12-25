package mobi.giza.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.navigation.compose.rememberNavController
import mobi.giza.android.BuildConfig
import mobi.giza.android.background.StayConnectedService
import mobi.giza.compose.ui.GizaApp
import mobi.giza.compose.bunker.NostrConnectDeepLinks
import mobi.giza.compose.bunker.GroupBunkerNostrConnectUri
import mobi.giza.compose.identity.remote.Nip55AndroidBridge
import mobi.giza.compose.notifications.NotificationTaps

internal fun rootAccessibilityModifier(enableTestTagsAsResourceId: Boolean): Modifier =
    if (enableTestTagsAsResourceId) {
        Modifier
            .fillMaxSize()
            .semantics { testTagsAsResourceId = true }
    } else {
        Modifier.fillMaxSize()
    }

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Nip55AndroidBridge.bindActivity(this)

        // The application's runtime, not one of our own: an activity recreated over a living
        // process used to build a second set of repositories and a second PhoenixGlobal here.
        val runtime = (application as GizaApplication).runtime

        tapped(intent)
        handleNostrConnect(intent)

        // From here, in front, because Android will not start a foreground service from the
        // background: a reboot or a killed process brings it back on the next launch.
        if (StayConnectedService.isOn(this)) {
            StayConnectedService.start(this)
        }

        setContent {
            val navController = rememberNavController()

            Box(
                modifier = rootAccessibilityModifier(BuildConfig.DEBUG),
            ) {
                GizaApp(
                    navController = navController,
                    runtime = runtime,
                )
            }
        }
    }

    /** A notification tapped while this activity was already up (it is `singleTop`). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        tapped(intent)
        handleNostrConnect(intent)
    }

    /** Hands a tapped notification's room to the navigation host. Phase 6. */
    private fun tapped(intent: Intent?) {
        val userPublicKey = intent?.getStringExtra(NotificationTaps.EXTRA_USER_PUBLIC_KEY) ?: return
        val chatRoomId = intent.getStringExtra(NotificationTaps.EXTRA_CHAT_ROOM_ID) ?: return
        NotificationTaps.opened(userPublicKey, chatRoomId)
    }

    /** Captures an incoming `nostrconnect://` deep link once and clears data against replay on recreation. */
    private fun handleNostrConnect(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val data = intent.dataString ?: return
        if (!data.trimStart().startsWith(GroupBunkerNostrConnectUri.SCHEME, ignoreCase = true)) return
        NostrConnectDeepLinks.received(data)
        intent.data = null
    }
}
