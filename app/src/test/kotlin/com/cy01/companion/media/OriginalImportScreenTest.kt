package com.cy01.companion.media

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import com.cy01.companion.fake.FakeCy01Session
import com.cy01.companion.theme.Cy01Theme
import com.cy01.link.*
import com.cy01.link.transfer.DeletionTriggerResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w320dp-h500dp")
class OriginalImportScreenTest {
    private val compose = createComposeRule()
    private val host = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
                name = ComponentActivity::class.java.name; packageName = app.packageName
            })
        }
    }
    @get:Rule val rules: RuleChain = RuleChain.outerRule(host).around(compose)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @After fun close() { scope.cancel() }

    @Test fun `count write timeout shows power cycle recovery instead of cleanup completed`() {
        val controller = controller(timeout = true)
        compose.setContent { Cy01Theme { OriginalImportScreen(controller, { error("must not import") }, {}) } }
        compose.onNodeWithText("Check album").performScrollTo().performClick()
        compose.onNodeWithText("Power-cycle the glasses (turn them off and on)", substring = true)
            .performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("Cleanup completed.", substring = true).assertCountEquals(0)
        compose.onAllNodes(hasText("Import one original") and hasClickAction()).assertCountEquals(0)
    }

    @Test fun `spent permit is specific and import remains disabled with whole album warning`() {
        val controller = controller(permit = ImportPermitStatus.Spent)
        compose.setContent { Cy01Theme { OriginalImportScreen(controller, { error("must not import") }, {}) } }
        compose.onNodeWithText("Early feature").assertIsDisplayed()
        compose.onNodeWithText("Treat this as clearing the whole album on the glasses. Nothing else is backed up.").assertIsDisplayed()
        compose.onNodeWithText("This device's one import permit has already been used.", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Import one original") and hasClickAction()).performScrollTo().assertIsNotEnabled()
    }

    @Test fun `missing permit explains where to run the safety test and how to restart`() {
        val controller = controller(permit = ImportPermitStatus.Unknown)
        compose.setContent { Cy01Theme { OriginalImportScreen(controller, { error("must not import") }, {}) } }
        compose.onNodeWithText("App settings → Developer tools → Open Lab", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("force stop QuietFrames, then reopen it", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Import one original") and hasClickAction()).performScrollTo().assertIsNotEnabled()
    }

    @Test fun `fresh check and explicit acknowledgement are required and dispose clears it`() {
        val controller = controller()
        var confirmed: Boolean? = null
        var shown by androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { Cy01Theme { if (shown) OriginalImportScreen(controller, { confirmed = it }, {}) } }
        val import = hasText("Import one original") and hasClickAction()
        compose.onNode(import).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Check album").performScrollTo().performClick()
        compose.onNode(import).performScrollTo().assertIsNotEnabled()
        compose.onNode(isToggleable()).performScrollTo().performClick()
        compose.onNode(import).performScrollTo().assertIsEnabled().performClick()
        assertEquals(true, confirmed)
        compose.runOnIdle { shown = false }
        compose.waitForIdle()
        assertFalse(controller.decision.value.acknowledged)
    }

    private fun controller(
        permit: ImportPermitStatus = ImportPermitStatus.Available,
        timeout: Boolean = false,
    ): OnePhotoImportController {
        val fake = FakeCy01Session(Cy01ConnectionState.Ready(517, 0), Cy01Telemetry(photos = 1, videos = 0, recordings = 0))
        val session = object : Cy01Session by fake {
            override var writeCallbackTimedOut = false
            override suspend fun freshMediaCounts(timeoutMs: Long): Result<Cy01DomainEvent.MediaCounts> {
                writeCallbackTimedOut = timeout
                return if (timeout) Result.failure(IllegalStateException("Fresh album query was not sent: Failed(cause=Timeout)"))
                    else Result.success(Cy01DomainEvent.MediaCounts(1, 0, 0, 1))
            }
        }
        val store = object : DeletionResultStore {
            override fun read() = DeletionTriggerResult.ExitClearsAlbum
            override fun save(result: DeletionTriggerResult?) = error("no permit write")
            override fun claimProbeRun() = error("no probe")
            override fun consumeImportPermit() = error("screen cannot consume")
            override fun importPermitStatus() = permit
        }
        return OnePhotoImportController(scope, { error("no grant") }, store, session, MutableStateFlow("synthetic:1")) { error("no transfer") }
    }
}
