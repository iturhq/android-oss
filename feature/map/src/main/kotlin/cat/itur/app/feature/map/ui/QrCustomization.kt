/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import androidx.compose.runtime.Composable
import cat.itur.app.core.domain.id.IturActivityId
import cat.itur.app.core.domain.id.url
import cat.itur.app.feature.map.ui.components.qrscan.QRScanSheet

/**
 * The QR display/scan customization points a consumer can override -- bundled into one parameter
 * so [MapScreen] and the internal functions that thread it through don't grow an additional
 * parameter per QR-related hook (see `LongParameterList` in this module's `detekt.yml`).
 *
 * [displayUrl] lets a consumer asynchronously prepare the URL the organiser's QR code encodes.
 * The display sheet renders no QR until the consumer reports [QrDisplayUrl.Ready], and a failed
 * preparation can expose a bounded retry without leaking implementation details into this module.
 */
data class QrCustomization(
    val scanSheet: @Composable (
        onDismissRequest: () -> Unit,
        onScanSuccess: (String) -> Unit,
    ) -> Unit = { onDismissRequest, onScanSuccess ->
        QRScanSheet(
            onDismissRequest = onDismissRequest,
            onScanSuccess = onScanSuccess,
        )
    },
    val displayUrl: @Composable (IturActivityId) -> QrDisplayUrl = {
        QrDisplayUrl.Ready(it.url)
    },
)

sealed interface QrDisplayUrl {
    data object Loading : QrDisplayUrl

    data class Ready(val value: String) : QrDisplayUrl

    data class Failed(val retry: () -> Unit) : QrDisplayUrl
}
