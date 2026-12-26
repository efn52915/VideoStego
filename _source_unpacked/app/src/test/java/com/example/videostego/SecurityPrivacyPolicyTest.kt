package com.example.videostego

import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Test

class SecurityPrivacyPolicyTest {
    @Test
    fun computeSecureWindowFlagsTogglesFlagSecureWithoutClobberingOthers() {
        val baseFlags = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val enabledFlags = SecurityPrivacyPolicy.computeSecureWindowFlags(baseFlags, true)
        assertEquals(baseFlags or WindowManager.LayoutParams.FLAG_SECURE, enabledFlags)

        val disabledFlags = SecurityPrivacyPolicy.computeSecureWindowFlags(enabledFlags, false)
        assertEquals(baseFlags, disabledFlags)
    }
}
