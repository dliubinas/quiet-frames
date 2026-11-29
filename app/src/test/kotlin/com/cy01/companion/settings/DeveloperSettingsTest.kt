package com.cy01.companion.settings

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DeveloperSettingsTest {
    @Test fun `developer visibility defaults off and persists locally across instances`() {
        val context = RuntimeEnvironment.getApplication()
        val setting = DeveloperSettings(context)
        assertFalse(setting.enabled.value)
        setting.setEnabled(true)
        assertTrue(DeveloperSettings(context).enabled.value)
        setting.setEnabled(false)
        assertFalse(DeveloperSettings(context).enabled.value)
    }
}
