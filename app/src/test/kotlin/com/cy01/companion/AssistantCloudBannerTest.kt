package com.cy01.companion

import com.cy01.companion.assistant.AssistantState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When the shell tells the user a transcript is in the cloud.
 *
 * Upload visibility follows the request across tab changes, like the audio capture
 * indicator. This test checks which states report that an upload is in flight.
 * [AssistantBannerShellTest] checks the rendered indicator.
 */
class AssistantCloudBannerTest {

    @Test
    fun `thinking is the only state that claims a transcript is in the cloud`() {
        assertTrue(
            "Thinking is the window where the transcript is actually with the provider",
            showsCloudBanner(AssistantState.Thinking("a question")),
        )
    }

    /**
     * By the time the reply is being spoken the round trip is over. A banner still claiming the
     * transcript is still in flight would misstate the request status.
     */
    @Test
    fun `speaking does not claim an upload is still in flight`() {
        assertFalse(showsCloudBanner(AssistantState.Speaking("a question", "a reply")))
    }

    @Test
    fun `idle, completed and failed show nothing`() {
        assertFalse(showsCloudBanner(AssistantState.Idle))
        assertFalse(showsCloudBanner(AssistantState.Completed("a question", "a reply")))
        assertFalse(showsCloudBanner(AssistantState.Failed("a question", "provider timed out")))
    }

    /**
     * The failure case that matters most: a turn that failed must not leave a banner asserting the
     * transcript is still in flight, because a failed upload is exactly when someone is most likely
     * to want to know where their data ended up.
     */
    @Test
    fun `a failed turn never leaves the indicator asserting an upload`() {
        val everyFailure = listOf(
            AssistantState.Failed(null, "Nothing to ask — the transcript was empty"),
            AssistantState.Failed("q", "Enable the cloud assistant and set an API key in settings first"),
            AssistantState.Failed("q", "The assistant provider timed out"),
            AssistantState.Failed("q", "Cloud assistant turned off"),
        )
        assertTrue(
            "No failure state may claim an upload is in flight",
            everyFailure.none { showsCloudBanner(it) },
        )
    }
}
