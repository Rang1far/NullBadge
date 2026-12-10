package org.nullbadge.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import org.nullbadge.app.ui.NullBadgeViewModel
import org.nullbadge.app.ui.screens.NullBadgeApp
import org.nullbadge.app.ui.theme.NullBadgeTheme

class MainActivity : ComponentActivity() {
    private val viewModel: NullBadgeViewModel by viewModels()
    private var blePermissionInFlight: Boolean = false
    private var pendingCameraAction: (() -> Unit)? = null
    private var cameraPermissionInFlight: Boolean = false

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        blePermissionInFlight = false
        val action = viewModel.consumePendingBleAction()
        if (shouldProceedAfterBlePermissionResult(results, hasBlePermissions())) {
            action?.invoke()
        } else {
            viewModel.notifyBanner(blePermissionDeniedMessage())
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        cameraPermissionInFlight = false
        val action = pendingCameraAction
        pendingCameraAction = null
        if (granted && hasCameraPermission()) {
            action?.invoke()
        } else {
            viewModel.notifyBanner("Allow Camera permission to scan the badge QR code")
        }
    }

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) viewModel.openMediaCreator(listOf(uri), isVideo = true)
    }

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) viewModel.openMediaCreator(listOf(uri), isVideo = false)
    }

    private val pickSlideshowLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 12)
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.openMediaCreator(uris, isVideo = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        blePermissionInFlight = savedInstanceState?.getBoolean("ble_perm_in_flight") ?: false
        cameraPermissionInFlight = savedInstanceState?.getBoolean("cam_perm_in_flight") ?: false
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK)
        )

        setContent {
            NullBadgeTheme {
                NullBadgeApp(
                    viewModel = viewModel,
                    onPickVideo = {
                        pickVideoLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    },
                    onPickImageOrGif = {
                        pickImageLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    onPickSlideshow = {
                        pickSlideshowLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    onEnsureBlePermissions = { action -> ensureBlePermissions(action) },
                    onEnsureCameraPermission = { action -> ensureCameraPermission(action) }
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("ble_perm_in_flight", blePermissionInFlight)
        outState.putBoolean("cam_perm_in_flight", cameraPermissionInFlight)
        super.onSaveInstanceState(outState)
    }

    private fun blePermissionDeniedMessage(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        "Allow Nearby devices permission to scan or connect"
    } else {
        "Allow Location permission to scan for badges (required on Android 11 and below)"
    }

    private fun requiredBlePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasBlePermissions(): Boolean = requiredBlePermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun ensureBlePermissions(onGranted: () -> Unit) {
        val missing = requiredBlePermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            viewModel.pendingBleAction = null
            blePermissionInFlight = false
            onGranted()
        } else {
            viewModel.pendingBleAction = onGranted
            if (!blePermissionInFlight) {
                blePermissionInFlight = true
                blePermissionLauncher.launch(missing.toTypedArray())
            }
        }
    }

    private fun ensureCameraPermission(onGranted: () -> Unit) {
        if (hasCameraPermission()) {
            pendingCameraAction = null
            cameraPermissionInFlight = false
            onGranted()
        } else {
            pendingCameraAction = onGranted
            if (!cameraPermissionInFlight) {
                cameraPermissionInFlight = true
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }
}

internal fun shouldProceedAfterBlePermissionResult(
    results: Map<String, Boolean>,
    hasAllPermissionsNow: Boolean
): Boolean = hasAllPermissionsNow && results.values.all { it }
