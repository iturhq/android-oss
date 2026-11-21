package cat.itur.app.feature.map.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackendDialogPolicyTest {
    @Test fun `default modal policy responds only to actual failures`() {
        assertFalse(shouldShowBackendUnavailableDialog(true, emptyList()))
        assertTrue(shouldShowBackendUnavailableDialog(true, listOf("Cloud Firestore")))
    }

    @Test fun `host can use its own nonmodal surface without changing health state`() {
        assertFalse(shouldShowBackendUnavailableDialog(false, listOf("Cloud Firestore")))
    }
}
