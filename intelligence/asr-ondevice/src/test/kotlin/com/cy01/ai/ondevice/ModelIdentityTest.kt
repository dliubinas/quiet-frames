package com.cy01.ai.ondevice

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelIdentityTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `model ID follows imported graph bytes`() {
        val first = File(folder.root, "model-one.onnx").apply { writeText("one") }
        val second = File(folder.root, "model-two.onnx").apply { writeText("two") }
        val one = modelIdentity(first, "parakeet")
        assertEquals(one, modelIdentity(first, "parakeet"))
        assertNotEquals(one, modelIdentity(second, "parakeet"))
        assertEquals(64, one.substringAfter("sha256:").length)
    }
}
