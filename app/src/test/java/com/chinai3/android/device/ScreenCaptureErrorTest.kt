package com.chinai3.android.device

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The agent used to report EVERY capture failure as "no screen-recording
 * permission", so a transient grab hiccup sent it off asking the user to
 * re-authorise something that was already working. Only a genuine permission
 * problem may say that.
 */
class ScreenCaptureErrorTest {

    @Test
    fun `a missing consent is a permission problem`() {
        assertTrue(ScreenCapture.isPermissionProblem(ScreenCapture.ERROR_NO_CONSENT))
    }

    @Test
    fun `no active projection is a permission problem`() {
        assertTrue(ScreenCapture.isPermissionProblem(ScreenCapture.ERROR_NOT_PROJECTING))
    }

    @Test
    fun `a transient capture failure is NOT a permission problem`() {
        assertFalse(ScreenCapture.isPermissionProblem(ScreenCapture.ERROR_NO_FRAME))
        assertFalse(ScreenCapture.isPermissionProblem("GRAB_TIMEOUT"))
        assertFalse(ScreenCapture.isPermissionProblem("VIRTUAL_DISPLAY_FAILED: x"))
    }

    @Test
    fun `an unknown error is not blamed on permissions`() {
        // Erring toward "not a permission problem" is deliberate: telling the
        // user to re-authorise is disruptive when they already have.
        assertFalse(ScreenCapture.isPermissionProblem(null))
        assertFalse(ScreenCapture.isPermissionProblem("something else"))
    }
}
