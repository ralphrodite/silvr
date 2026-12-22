package app.silvr.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.silvr.ui.expressive.HeroBadge
import app.silvr.ui.expressive.SilvrScreen

// Camera permission gate on M3 Expressive: calm centered Cookie12Sided hero badge, concise copy,
// asks again after a decline, and opens app Settings once Android stops asking.

internal enum class CameraAccess {
    Granted,
    NotAsked,
    Declined,
    Blocked,
}

internal fun cameraAccessAfterRequest(granted: Boolean, canAskAgain: Boolean): CameraAccess = when {
    granted -> CameraAccess.Granted
    canAskAgain -> CameraAccess.Declined
    else -> CameraAccess.Blocked
}

internal fun cameraAccessOnResume(hasCamera: Boolean, saved: CameraAccess): CameraAccess = when {
    hasCamera -> CameraAccess.Granted
    saved == CameraAccess.Granted -> CameraAccess.NotAsked
    else -> saved
}

@Composable
fun PermissionGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    fun hasCamera() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var access by rememberSaveable { mutableStateOf(if (hasCamera()) CameraAccess.Granted else CameraAccess.NotAsked) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val canAskAgain = context.findActivity()
            ?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.CAMERA) }
            ?: true
        access = cameraAccessAfterRequest(granted, canAskAgain)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { access = cameraAccessOnResume(hasCamera(), access) }

    val reducedMotion = rememberReducedMotion()
    val spatialSpec = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultSpatialSpec()
    val enterFade = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.defaultEffectsSpec()
    val exitFade = if (reducedMotion) snap<Float>() else MaterialTheme.motionScheme.fastEffectsSpec()
    AnimatedContent(
        targetState = access == CameraAccess.Granted,
        transitionSpec = {
            if (reducedMotion) {
                fadeIn(enterFade) togetherWith fadeOut(exitFade)
            } else {
                (scaleIn(spatialSpec, initialScale = 0.96f) + fadeIn(enterFade)) togetherWith fadeOut(exitFade)
            }
        },
        label = "permissionGate",
    ) { granted ->
        if (granted) {
            content()
        } else {
            PermissionPrompt(
                access = access,
                onRequest = { launcher.launch(Manifest.permission.CAMERA) },
                onOpenSettings = { openAppSettings(context) },
            )
        }
    }
}

@Composable
internal fun PermissionPrompt(
    access: CameraAccess,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    val reducedMotion = rememberReducedMotion()
    val blocked = access == CameraAccess.Blocked
    val title = if (blocked) "Camera access is off" else "Silvr needs the camera"
    val body = when (access) {
        CameraAccess.Blocked -> "Turn it on in Settings, under Permissions → Camera. Photos are processed on your phone and saved to Pictures/Silvr."
        CameraAccess.Declined -> "Silvr can't take photos without it. Photos are processed on your phone and saved to Pictures/Silvr."
        else -> "Photos are processed on your phone and saved to Pictures/Silvr."
    }

    SilvrScreen(modifier = modifier) { innerPadding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(
                Modifier
                    .align(Alignment.Center)
                    .widthIn(max = SilvrSize.DialogMaxWidth)
                    .padding(Space.x6),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.x4),
            ) {
                HeroBadge(
                    symbol = if (blocked) Symbol.Lock else Symbol.PhotoCamera,
                    containerColor = if (blocked) SilvrColors.liveContainer else MaterialTheme.colorScheme.primaryContainer,
                    contentColor = if (blocked) SilvrColors.onLiveContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                    title,
                    Modifier.semantics { heading() },
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Text(
                    body,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(Space.x1))
                Button(
                    onClick = {
                        haptics?.click()
                        if (blocked) onOpenSettings() else onRequest()
                    },
                    shapes = ButtonDefaults.shapes(
                        shape = SilvrShape.Full,
                        pressedShape = if (reducedMotion) SilvrShape.Full else SilvrShape.Medium,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = SilvrSize.TouchTarget)
                        .semantics {
                            contentDescription = if (blocked) "Open Silvr's settings" else "Allow camera"
                        },
                ) {
                    Text(if (blocked) "Open settings" else "Allow camera", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

private fun openAppSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }.onFailure { Log.w("PermissionGate", "can't open Silvr's settings", it) }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
