package com.cy01.companion

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Complement the rendered regression with the explicit drawing clip that semantics cannot prove. */
class CloudBannerRenderTest {
    @Test fun `shell viewport retains its drawing clip`() {
        val source = File("src/main/kotlin/com/cy01/companion/Cy01App.kt").readText()
        assertTrue(source.contains("Modifier.weight(1f).fillMaxWidth().clipToBounds().testTag(\"shellNavHost\")"))
    }
}
