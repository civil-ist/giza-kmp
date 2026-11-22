package mobi.giza.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.navigation.compose.rememberNavController
import mobi.giza.compose.GizaApp

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // The application's runtime, not one of our own: an activity recreated over a living
        // process used to build a second set of repositories and a second PhoenixGlobal here.
        val runtime = (application as GizaApplication).runtime

        setContent {
            val navController = rememberNavController()

            GizaApp(
                navController = navController,
                runtime = runtime,
            )
        }
    }
}
