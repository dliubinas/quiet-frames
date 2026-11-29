package com.cy01.companion

import com.cy01.companion.vision.VisionNarrationState
import com.cy01.model.CaptureOrigin
import com.cy01.model.ImageRef
import com.cy01.model.Provenance
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wearer-view upload indicator follows the request across screens. */
class VisionCloudBannerTest {
    private val image = ImageRef(byteArrayOf(1), "image/jpeg", Provenance(CaptureOrigin.CAPTURED_PHOTO, 1L))

    @Test fun `analyzing scene is the only state that claims a photo upload`() {
        assertTrue(showsVisionCloudBanner(VisionNarrationState.AnalyzingScene(3, image)))
    }

    @Test fun `all non-upload states leave the vision indicator down`() {
        assertFalse(showsVisionCloudBanner(VisionNarrationState.Idle))
        assertFalse(showsVisionCloudBanner(VisionNarrationState.AssemblingThumbnail(3, 1)))
        assertFalse(showsVisionCloudBanner(VisionNarrationState.Narrating(3, "reply")))
        assertFalse(showsVisionCloudBanner(VisionNarrationState.Completed(3, "reply")))
        assertFalse(showsVisionCloudBanner(VisionNarrationState.Failed(3, "failed")))
        assertFalse(showsVisionCloudBanner(VisionNarrationState.Failed(3, "speech failed", "reply")))
    }
}
