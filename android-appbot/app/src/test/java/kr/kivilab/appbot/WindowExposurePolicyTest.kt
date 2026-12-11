package kr.kivilab.appbot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WindowExposurePolicyTest {
    private val own = "kr.kivilab.appbot.debug"
    private val valid = WindowRootFacts(42, "com.kakao.talk", visible = true, sensitive = false)
    private fun reason(root: WindowRootFacts?, ime: Boolean = false) =
        windowRootReason(42, ime, root, own)

    @Test fun readableRootDoesNotRequireFocus() {
        assertNull(reason(valid))
    }

    @Test fun distinguishesAbsentMismatchedAndUnidentifiedRoots() {
        assertEquals("root_missing", reason(null))
        assertEquals("root_id_mismatch", reason(valid.copy(windowId = 43, packageName = null)))
        assertEquals("package_missing", reason(valid.copy(packageName = " ")))
    }

    @Test fun rejectsInvisibleAndSensitiveContent() {
        assertEquals("root_not_visible", reason(valid.copy(visible = false)))
        assertEquals("root_sensitive", reason(valid.copy(sensitive = true)))
    }

    @Test fun respectsSystemAndOwnAppExclusionsButPermitsOwnKeyboardMetadata() {
        assertEquals("system_application", reason(valid.copy(packageName = "com.android.settings")))
        assertEquals("own_application", reason(valid.copy(packageName = own)))
        assertNull(reason(valid.copy(packageName = own), ime = true))
        assertEquals("root_sensitive", reason(valid.copy(packageName = own, sensitive = true), ime = true))
    }
}
