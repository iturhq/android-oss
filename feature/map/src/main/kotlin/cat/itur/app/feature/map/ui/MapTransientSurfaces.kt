/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.IturActivityLink
import cat.itur.app.feature.map.R
import cat.itur.app.feature.map.ui.MapUiState.Ongoing
import cat.itur.app.feature.map.ui.components.help.HelpOverlay
import cat.itur.app.feature.map.ui.components.help.LocalHelpAnchorRegistry
import cat.itur.app.feature.map.ui.components.qrdisplay.QRDisplaySheet

@Composable
internal fun LocationReportNotice(
    viewModel: MapViewModel,
    presentation: MapPresentation,
    modifier: Modifier = Modifier,
) {
    val ongoing = presentation.uiState as? Ongoing
    val recovery by viewModel.locationReportRecovery.collectAsStateWithLifecycle()
    val failure = recovery?.takeIf {
        ongoing?.activity?.id == it.report.activityId && presentation.currentUser?.id == it.report.userId
    } ?: return
    Surface(
        modifier = modifier.testTag("location_report_recovery"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = stringResource(R.string.feature_map_location_sharing_unavailable),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(
                onClick = failure.onRetry,
                modifier = Modifier.align(Alignment.End).testTag("location_report_retry"),
            ) {
                Text(stringResource(R.string.feature_map_retry_now))
            }
        }
    }
}

@Composable
internal fun MapTransientSurfaces(
    viewModel: MapViewModel,
    environment: MapEnvironment,
    presentation: MapPresentation,
    interaction: MapInteractionState,
    qrCustomization: QrCustomization,
) {
    if (presentation.identityRecoveryNotice == null) {
        RecoverableErrorSurface(presentation.uiState)
    }
    SignInFailureSurface(presentation.signInPresentation)
    QrDisplaySurface(presentation.ongoingActivityId, interaction, qrCustomization.displayUrl)
    QrScanSurface(
        viewModel,
        environment.context,
        interaction,
        qrCustomization.scanSheet,
        environment.cameraPermissionRequest,
    )
    HelpSurface(interaction)
    StopActivityConfirmationSurface(viewModel, presentation, interaction)
}

@Composable
private fun StopActivityConfirmationSurface(
    viewModel: MapViewModel,
    presentation: MapPresentation,
    interaction: MapInteractionState,
) {
    val ongoing = presentation.uiState as? Ongoing
    val isOrganizer = ongoing?.organizer?.id == presentation.currentUser?.id
    if (!isOrganizer) {
        LaunchedEffect(interaction.showStopActivityConfirmation) {
            interaction.cancelStopActivityConfirmation()
        }
        return
    }
    if (interaction.showStopActivityConfirmation) {
        ConfirmationDialog(
            title = stringResource(R.string.feature_map_stop_activity_title),
            message = stringResource(R.string.feature_map_stop_activity_message),
            confirmLabel = stringResource(R.string.feature_map_stop_activity),
            onCancel = interaction::cancelStopActivityConfirmation,
            onConfirm = {
                interaction.confirmStopActivity {
                    interaction.isDirectionOfTravel = false
                    interaction.stopCameraTracking()
                    viewModel.leaveActivity()
                }
            },
        )
    }
}

@Composable
private fun SignInFailureSurface(failure: SignInFailurePresentation?) {
    failure ?: return
    if (failure.retryable) {
        RecoverableErrorDialog(
            message = failure.message,
            onRetry = failure.onRetry,
            onCancel = failure.onDismiss,
        )
    } else {
        ModalAlert(text = failure.message, onDismissRequest = failure.onDismiss)
    }
}

@Composable
private fun RecoverableErrorSurface(uiState: MapUiState) {
    (uiState as? MapUiState.RecoverableError)?.let { error ->
        RecoverableErrorDialog(
            message = error.message,
            onRetry = error.onRetry,
            onCancel = error.onCancel,
        )
    }
}

@Composable
private fun QrDisplaySurface(
    ongoingActivityId: IturActivityId?,
    interaction: MapInteractionState,
    qrDisplayUrl: @Composable (IturActivityId) -> QrDisplayUrl,
) {
    if (interaction.showQrDisplaySheet) {
        ongoingActivityId?.let {
            QRDisplaySheet(
                activityId = it,
                onDismissRequest = { interaction.showQrDisplaySheet = false },
                qrUrl = qrDisplayUrl,
            )
        }
    }
}

@Composable
private fun QrScanSurface(
    viewModel: MapViewModel,
    context: Context,
    interaction: MapInteractionState,
    qrScanSheet: @Composable (onDismissRequest: () -> Unit, onScanSuccess: (String) -> Unit) -> Unit,
    cameraPermissionRequest: (((Boolean) -> Unit) -> Unit)?,
) {
    val onPermissionResult: (Boolean) -> Unit = { isGranted ->
        interaction.cameraPermissionGranted = isGranted
        if (!isGranted) {
            interaction.showQrScanSheet = false
            interaction.localMessage = "Camera access is required to scan an activity QR code"
        }
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
        onResult = onPermissionResult,
    )
    if (interaction.showQrScanSheet) {
        LaunchedEffect(Unit) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) {
                interaction.cameraPermissionGranted = true
            } else if (cameraPermissionRequest != null) {
                cameraPermissionRequest(onPermissionResult)
            } else {
                launcher.launch(Manifest.permission.CAMERA)
            }
        }
        if (interaction.cameraPermissionGranted) {
            qrScanSheet(
                { interaction.showQrScanSheet = false },
                { code -> joinScannedActivity(viewModel, context, interaction, code) },
            )
        }
    }
}

private fun joinScannedActivity(
    viewModel: MapViewModel,
    context: Context,
    interaction: MapInteractionState,
    code: String,
) {
    when (val result = scannedActivityJoinResult(code)) {
        is ScannedActivityJoinResult.Join -> {
            viewModel.joinActivity(activityId = result.activityId, context = context)
            interaction.showQrScanSheet = false
        }

        ScannedActivityJoinResult.UnsupportedTenant -> {
            interaction.localMessage = "This activity belongs to an organisation this version of Itur doesn't support"
            interaction.showQrScanSheet = false
        }

        ScannedActivityJoinResult.Invalid -> Unit
    }
}

internal sealed interface ScannedActivityJoinResult {
    data class Join(val activityId: IturActivityId) : ScannedActivityJoinResult

    data object UnsupportedTenant : ScannedActivityJoinResult

    data object Invalid : ScannedActivityJoinResult
}

internal fun scannedActivityJoinResult(code: String): ScannedActivityJoinResult {
    val link = IturActivityLink.from(code)
    return when (link) {
        is IturActivityLink.DefaultTenant -> ScannedActivityJoinResult.Join(link.activityId)
        is IturActivityLink.OtherTenant -> ScannedActivityJoinResult.UnsupportedTenant
        IturActivityLink.NotActivityLink -> ScannedActivityJoinResult.Invalid
    }
}

@Composable
private fun HelpSurface(interaction: MapInteractionState) {
    if (interaction.showHelp) {
        val registry = LocalHelpAnchorRegistry.current
        HelpOverlay(
            anchors = registry?.anchors.orEmpty(),
            onDismissRequest = { interaction.showHelp = false },
        )
    }
}
