/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BackendDialogPolicyTest {
    @Test fun `default modal policy responds only to actual failures`() {
        assertFalse(shouldShowBackendUnavailableDialog(true, emptyList()))
        assertTrue(shouldShowBackendUnavailableDialog(true, listOf("Cloud Firestore")))
    }

    @Test fun `host can use its own nonmodal surface without changing health state`() {
        assertFalse(shouldShowBackendUnavailableDialog(false, listOf("Cloud Firestore")))
    }

    @Test fun `only host-managed identity recovery selects the inline retry`() {
        val identity = MapUiState.RecoverableError("Retry identity", {}, {}, isIdentityRecovery = true)
        val other = MapUiState.RecoverableError("Retry activity", {}, {})

        assertSame(identity, inlineIdentityRecovery(identity, showBackendUnavailableDialog = false))
        assertNull(inlineIdentityRecovery(identity, showBackendUnavailableDialog = true))
        assertNull(inlineIdentityRecovery(other, showBackendUnavailableDialog = false))
        assertNull(inlineIdentityRecovery(MapUiState.Loading, showBackendUnavailableDialog = false))
    }
}
