/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import cat.itur.app.core.ui.GeneratedPreview
import cat.itur.app.feature.map.R

/** A composable with a map and controls driven by [MapViewModel]. */
@Composable
fun MapScreen(
    modifier: Modifier = Modifier,
    viewModel: MapViewModel = hiltViewModel(),
    locationPermissionCheck: (Context) -> Boolean = ::hasFineLocationPermission,
    locationPermissionRequest: (((Boolean) -> Unit) -> Unit)? = null,
    cameraPermissionRequest: (((Boolean) -> Unit) -> Unit)? = null,
    qrScanSheet: (
        @Composable (
            onDismissRequest: () -> Unit,
            onScanSuccess: (String) -> Unit,
        ) -> Unit
    )? = null,
    openGlEsSupportCheck: (Context) -> OpenGlEsSupport = ::checkOpenGlEsSupport,
    qrCustomization: QrCustomization = QrCustomization(),
) {
    MapScreenCoordinator(
        modifier = modifier,
        viewModel = viewModel,
        permissionCustomization = PermissionCustomization(
            locationCheck = locationPermissionCheck,
            locationRequest = locationPermissionRequest,
            cameraRequest = cameraPermissionRequest,
        ),
        displayOptions = MapDisplayOptions(openGlEsSupportCheck, showBackendUnavailableDialog = true),
        qrCustomization = qrCustomization.copy(scanSheet = qrScanSheet ?: qrCustomization.scanSheet),
    )
}

/** Hosts with their own health surface can omit the health modal and show identity Retry inline. */
@Composable
fun MapScreen(
    showBackendUnavailableDialog: Boolean,
    modifier: Modifier = Modifier,
    viewModel: MapViewModel = hiltViewModel(),
    qrCustomization: QrCustomization = QrCustomization(),
) {
    MapScreenCoordinator(
        modifier = modifier,
        viewModel = viewModel,
        permissionCustomization = PermissionCustomization(::hasFineLocationPermission, null, null),
        displayOptions = MapDisplayOptions(::checkOpenGlEsSupport, showBackendUnavailableDialog),
        qrCustomization = qrCustomization,
    )
}

internal data class PermissionCustomization(
    val locationCheck: (Context) -> Boolean,
    val locationRequest: (((Boolean) -> Unit) -> Unit)?,
    val cameraRequest: (((Boolean) -> Unit) -> Unit)?,
)

internal data class MapDisplayOptions(
    val openGlEsSupportCheck: (Context) -> OpenGlEsSupport,
    val showBackendUnavailableDialog: Boolean,
)

private fun hasFineLocationPermission(context: Context): Boolean = ContextCompat.checkSelfPermission(
    context,
    Manifest.permission.ACCESS_FINE_LOCATION,
) == PackageManager.PERMISSION_GRANTED

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModalAlert(text: String, onDismissRequest: () -> Unit) {
    BasicAlertDialog(onDismissRequest = onDismissRequest) {
        Surface(
            modifier = Modifier.wrapContentWidth().wrapContentHeight(),
            shape = MaterialTheme.shapes.large,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(text = text)
                Spacer(modifier = Modifier.height(24.dp))
                TextButton(
                    onClick = onDismissRequest,
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text(stringResource(R.string.feature_map_dismiss))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecoverableErrorDialog(message: String, onRetry: () -> Unit, onCancel: () -> Unit) {
    BasicAlertDialog(onDismissRequest = onCancel) {
        Surface(
            modifier = Modifier.wrapContentWidth().wrapContentHeight(),
            shape = MaterialTheme.shapes.large,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(text = message)
                Spacer(modifier = Modifier.height(24.dp))
                Row(modifier = Modifier.align(Alignment.End)) {
                    TextButton(onClick = onCancel) { Text(stringResource(R.string.feature_map_cancel)) }
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.feature_map_try_again)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConfirmationDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    BasicAlertDialog(onDismissRequest = onCancel) {
        Surface(
            modifier = Modifier.wrapContentWidth().wrapContentHeight(),
            shape = MaterialTheme.shapes.large,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(text = title, style = MaterialTheme.typography.headlineSmall)
                Spacer(modifier = Modifier.height(16.dp))
                Text(text = message)
                Spacer(modifier = Modifier.height(24.dp))
                Row(modifier = Modifier.align(Alignment.End)) {
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("cancel_stop_activity"),
                    ) {
                        Text(stringResource(R.string.feature_map_cancel))
                    }
                    TextButton(
                        onClick = onConfirm,
                        modifier = Modifier.testTag("confirm_stop_activity"),
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Text(confirmLabel)
                    }
                }
            }
        }
    }
}

/** A non-dismissible overlay shown while one or more required services are unavailable. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackendUnavailableDialog(
    failingServiceNames: List<String>,
    countdown: Int?,
    onRetryNow: () -> Unit,
    onExit: () -> Unit,
) {
    BasicAlertDialog(onDismissRequest = {}) {
        Surface(
            modifier = Modifier
                .wrapContentWidth()
                .wrapContentHeight()
                .testTag("backend_unavailable_dialog"),
            shape = MaterialTheme.shapes.large,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text(
                    stringResource(R.string.feature_map_service_unavailable),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    stringResource(
                        R.string.feature_map_service_connection_failed,
                        failingServiceNames.joinToString(),
                    ),
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    countdown?.let {
                        stringResource(R.string.feature_map_retrying_in, it)
                    } ?: stringResource(R.string.feature_map_checking),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(24.dp))
                Row(modifier = Modifier.align(Alignment.End)) {
                    TextButton(onClick = onExit) {
                        Text(stringResource(R.string.feature_map_exit))
                    }
                    TextButton(
                        onClick = onRetryNow,
                        modifier = Modifier.testTag("retry_backend_now"),
                    ) {
                        Text(stringResource(R.string.feature_map_retry_now))
                    }
                }
            }
        }
    }
}

@GeneratedPreview
@Preview(showBackground = true, showSystemUi = true)
@Composable
fun PreviewModalAlert() {
    ModalAlert("This is a modal alert.") @GeneratedPreview {}
}
