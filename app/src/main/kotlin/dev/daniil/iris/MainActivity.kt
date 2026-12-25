package dev.daniil.iris

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

// Dark only: photos read best against it, and it does not blind you while shooting at night.
private val IrisColors = darkColorScheme(
    primary = Color(0xFFF2B84B),
    onPrimary = Color(0xFF241A05),
    background = Color(0xFF14171A),
    onBackground = Color(0xFFE8EAEC),
    surface = Color(0xFF14171A),
    onSurface = Color(0xFFE8EAEC),
    surfaceVariant = Color(0xFF20252A),
    onSurfaceVariant = Color(0xFFB4BBC2),
    outline = Color(0xFF5B646D),
)

private enum class Screen { CONNECT, PHOTOS, SHOOT, GPS, NAS }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = IrisColors) {
                val model: ConnectViewModel = viewModel()
                val state by model.ui.collectAsStateWithLifecycle()
                var screen by rememberSaveable { mutableStateOf(Screen.CONNECT) }
                val gallery = state.gallery
                val shoot = state.shoot
                when {
                    screen == Screen.PHOTOS && gallery != null -> GalleryScreen(
                        gallery,
                        onClose = {
                            screen = Screen.CONNECT
                            gallery.close()
                        },
                    )
                    screen == Screen.SHOOT && shoot != null -> ShootScreen(
                        shoot,
                        onClose = {
                            screen = Screen.CONNECT
                            shoot.close()
                        },
                    )
                    screen == Screen.GPS -> GpsScreen(
                        (application as IrisApp).gps,
                        gallery,
                        shoot,
                        onClose = { screen = Screen.CONNECT },
                    )
                    screen == Screen.NAS -> NasScreen(onClose = { screen = Screen.CONNECT })
                    else -> ConnectScreen(
                        model,
                        onOpenPhotos = { screen = Screen.PHOTOS },
                        onShoot = { screen = Screen.SHOOT },
                        onOpenGps = { screen = Screen.GPS },
                        onOpenNas = { screen = Screen.NAS },
                    )
                }
            }
        }
    }
}
