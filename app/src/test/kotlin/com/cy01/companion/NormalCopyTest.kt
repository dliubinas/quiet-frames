package com.cy01.companion

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class NormalCopyTest {
    @Test fun `everyday resource copy contains no raw protocol provenance or model tokens`() {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/values/strings.xml"))
        val strings = document.getElementsByTagName("string")
        val technical = Regex("\\b(MTU|GATT|SCO|A2DP|BLE|ON_DEVICE_ONLY|CLOUD_ALLOWED|USER_INITIATED|CAPTURED_PHOTO)\\b|0x[0-9a-fA-F]+|parakeet-tdt|model\\.int8\\.onnx|SHA-256")
        var checked = 0
        for (index in 0 until strings.length) {
            val node = strings.item(index)
            val name = node.attributes.getNamedItem("name").nodeValue
            // These are the everyday copy groups. Raw request/route evidence is disclosed separately.
            if (listOf("ux_", "source_", "controls_", "ask_", "cleanup_", "voice_model_", "app_",
                    "developer_", "microphone_", "sound_").any(name::startsWith)) {
                assertFalse("$name: ${node.textContent}", technical.containsMatchIn(node.textContent))
                checked++
            }
        }
        assertTrue("Scan must cover the actual everyday resource catalog", checked >= 100)
    }
}
