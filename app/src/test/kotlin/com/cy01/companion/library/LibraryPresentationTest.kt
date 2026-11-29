package com.cy01.companion.library

import android.app.Application
import com.cy01.companion.R
import com.cy01.data.db.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LibraryPresentationTest {
    private val text: (Int) -> String = { RuntimeEnvironment.getApplication().getString(it) }
    private fun voice() = UtteranceEntity(1, null, 1, 2, "Keep the basil fresh", captureOrigin = "USER_INITIATED",
        residency = "ON_DEVICE_ONLY")

    @Test fun `unknown history is not converted into a local only claim`() {
        val item = LibraryItem.Voice(voice()).presentation(text)
        assertEquals("Keep the basil fresh", item.title)
        assertEquals("Speech engine not recorded", item.processing)
        assertEquals("Upload history not recorded", item.privacy)
        assertFalse(item.toString().contains("ON_DEVICE_ONLY"))
        assertFalse(item.toString().contains("USER_INITIATED"))
    }

    @Test fun `historical recognition and upload do not follow current settings`() {
        val item = LibraryItem.Voice(voice().copy(asrProviderId = "vosk", asrModelId = "raw-model-id",
            sentToCloud = true, sentToProviderId = "openai")).presentation(text)
        assertEquals("Recognized on phone · Vosk", item.processing)
        assertEquals("An upload is recorded · OpenAI", item.privacy)
        assertFalse(item.toString().contains("raw-model-id"))
    }

    @Test fun `owner title wins and latest correction supplies the readable words`() {
        val item = LibraryItem.Voice(voice(), MomentMetadataEntity("u:1", utteranceId = 1, title = "My basil", pinned = true, createdAtEpochMs = 3, updatedAtEpochMs = 3),
            UtteranceCorrectionEntity(1, 1, 1, "Keep the basil fresh", "Keep it fresh", 3)).presentation(text)
        assertEquals("My basil", item.title)
        assertEquals("Keep it fresh", item.excerpt)
    }

    @Test fun `answers use saved prompt and actual provider with model in evidence only`() {
        val row = AssistantTurnEntity(1, null, 1, "How do I store basil?", "In water", "anthropic", "technical-model", 12, "CLOUD_ALLOWED")
        val item = LibraryItem.Answer(row, null).presentation(text)
        assertEquals(row.prompt, item.title)
        assertEquals(row.responseText, item.excerpt)
        assertEquals("Answer from Anthropic", item.processing)
        assertTrue(item.privacy.contains("cannot recall"))
        assertFalse(item.toString().contains(row.modelId))
    }

    @Test fun `unindexed missing file retains unknown source and upload history`() {
        val item = LibraryItem.Asset("file:test", 1, null, "0123-abcd.jpg", 12, true, true, emptyList()).presentation(text)
        assertEquals("Photo", item.title)
        assertEquals("File unavailable", item.location)
        assertEquals("Processing history not recorded", item.processing)
        assertEquals("Upload history not recorded", item.privacy)
    }

    @Test fun `pending cleanup remains a visible file retention consequence`() {
        val summary = cleanupSummary(3, text)
        assertTrue(summary.contains("3"))
        assertTrue(summary.contains("cleanup pending"))
        assertTrue(summary.contains("files may remain"))
    }

    @Test fun `photo answer keeps lost source visible and hides hash payload and model IDs`() {
        val row = VisionTurnEntity(1, null, "m:4", "secret-hash", 384, 288, "Describe this photo", "A plant",
            1, 2, providerId = "openrouter", modelId = "technical/model", latencyMs = 12, residency = "CLOUD_ALLOWED")
        val item = LibraryItem.PhotoAnswer(row, null).presentation(text)
        assertEquals("Answer from OpenRouter", item.processing)
        assertTrue(item.privacy.contains("small photo was sent"))
        assertTrue(item.privacy.contains("Source removed"))
        for (raw in listOf(row.thumbnailSha256, row.modelId, row.payloadKind)) assertFalse(item.toString().contains(raw))
    }

    @Test fun `unknown answer provider never becomes a claim of local processing or an upload`() {
        val row = AssistantTurnEntity(1, null, 1, "Question", "Answer", "legacy-provider-code", "model", 12, "CLOUD_ALLOWED")
        val item = LibraryItem.Answer(row, null).presentation(text)
        assertEquals("Answer from Provider not recorded", item.processing)
        assertEquals("Upload history not recorded", item.privacy)
    }
}
