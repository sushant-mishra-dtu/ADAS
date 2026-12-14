package com.example.adas

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.SideEffect
import androidx.core.view.WindowCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.example.adas.theme.ADASTheme
import com.example.adas.theme.AdasTheme
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState

enum class AdasScreen {
    HOME,
    CAMERA,
    EVENT_LOG,
    PERMISSION_REQUEST
}

class MainActivity : ComponentActivity() {

    private val viewModel: AdasViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val isDarkTheme by viewModel.isDarkTheme.collectAsState()
            SideEffect {
                val insets = WindowCompat.getInsetsController(window, window.decorView)
                insets.isAppearanceLightStatusBars = !isDarkTheme
                insets.isAppearanceLightNavigationBars = !isDarkTheme
            }
            ADASTheme(isDarkTheme = isDarkTheme) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(AdasTheme.colors.background)
                ) {
                    AdasApp(viewModel = viewModel)
                }
            }
        }
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun AdasApp(viewModel: AdasViewModel) {
    val context = LocalContext.current
    var currentScreen by rememberSaveable { mutableStateOf(AdasScreen.HOME) }
    var showSettingsSheet by remember { mutableStateOf(false) }

    BackHandler(currentScreen == AdasScreen.EVENT_LOG || currentScreen == AdasScreen.PERMISSION_REQUEST) {
        currentScreen = AdasScreen.HOME
    }
    val cameraPermission = rememberPermissionState(android.Manifest.permission.CAMERA)

    // Automatically transition to CAMERA if permission is granted while on the PERMISSION_REQUEST screen
    LaunchedEffect(cameraPermission.status.isGranted, currentScreen) {
        if (!cameraPermission.status.isGranted && currentScreen == AdasScreen.CAMERA) {
            currentScreen = AdasScreen.PERMISSION_REQUEST
        }
        if (cameraPermission.status.isGranted && currentScreen == AdasScreen.PERMISSION_REQUEST) {
            currentScreen = AdasScreen.CAMERA
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        when (currentScreen) {
            AdasScreen.HOME -> {
                HomeScreen(
                    onStartADAS = {
                        if (cameraPermission.status.isGranted) {
                            currentScreen = AdasScreen.CAMERA
                        } else {
                            currentScreen = AdasScreen.PERMISSION_REQUEST
                        }
                    },
                    onOpenLog = {
                        currentScreen = AdasScreen.EVENT_LOG
                    },
                    onOpenSettings = {
                        showSettingsSheet = true
                    },
                    viewModel = viewModel
                )
            }
            AdasScreen.CAMERA -> {
                AdasCameraScreen(
                    viewModel = viewModel,
                    onBack = {
                        currentScreen = AdasScreen.HOME
                    }
                )
            }
            AdasScreen.EVENT_LOG -> {
                EventLogScreen(
                    onBack = {
                        currentScreen = AdasScreen.HOME
                    }
                )
            }
            AdasScreen.PERMISSION_REQUEST -> {
                PermissionScreen(
                    onBack = { currentScreen = AdasScreen.HOME },
                    onAppSettings = {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)))
                    },
                    onRequest = {
                        cameraPermission.launchPermissionRequest()
                    }
                )
            }
        }

        if (showSettingsSheet) {
            SettingsSheet(
                viewModel = viewModel,
                onDismiss = { showSettingsSheet = false }
            )
        }
    }
}
