package cz.offgrid.maps

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import cz.offgrid.maps.data.tracking.GpxExporter
import cz.offgrid.maps.data.tracking.TrackingManager
import cz.offgrid.maps.presentation.theme.OffGridTheme
import cz.offgrid.maps.presentation.ui.MapScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Main entry point activity for OffGrid Maps on Wear OS.
 * Also handles direct opening of .gpx files received from a phone (Mapy.com, Quick Share, Bluetooth).
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        handleIncomingGpxIntent(intent)

        setContent {
            OffGridTheme {
                MapScreen()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingGpxIntent(intent)
    }

    private fun handleIncomingGpxIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (intent.action == Intent.ACTION_VIEW) {
            val appCtx = applicationContext
            lifecycleScope.launch(Dispatchers.IO) {
                val imported = GpxExporter.importGpxRouteFromUri(appCtx, uri)
                if (imported != null && imported.points.isNotEmpty()) {
                    val routeName = imported.file.nameWithoutExtension
                    withContext(Dispatchers.Main) {
                        TrackingManager.setPlannedRoute(routeName, imported.points)
                        TrackingManager.requestCameraFocus(imported.points.first())
                        TrackingManager.setSavedSummary("Loaded: $routeName")
                    }
                }
            }
        }
    }
}
