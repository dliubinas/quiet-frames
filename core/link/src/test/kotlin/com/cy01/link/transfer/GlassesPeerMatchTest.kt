package com.cy01.link.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic peers exercise case, suffix validation and missing-identity refusal. */
class GlassesPeerMatchTest {

    private val mac = "DE:5B:F7:29:AA:01"

    @Test
    fun `a peer whose name ends with the BLE MAC is the glasses`() {
        assertTrue(GlassesPeerMatch.matches("DIRECT-xy-CY01DE5BF729AA01", mac))
    }

    @Test
    fun `matching the suffix is case-insensitive`() {
        assertTrue(GlassesPeerMatch.matches("direct-xy-cy01de5bf729aa01", mac))
        assertTrue(GlassesPeerMatch.matches("DIRECT-XY-CY01DE5BF729AA01", mac.lowercase()))
    }

    @Test
    fun `an unrelated peer is not the glasses`() {
        assertFalse(GlassesPeerMatch.matches("DIRECT-ab-SomeoneElsesTV", mac))
    }

    /**
     * The guard that matters most. Without it, `endsWith("")` is true of every
     * string and the flow would connect to whatever Wi-Fi Direct peer happened
     * to be nearest.
     */
    @Test
    fun `a missing MAC matches nothing rather than everything`() {
        assertFalse(GlassesPeerMatch.matches("DIRECT-xy-anything", null))
        assertFalse(GlassesPeerMatch.matches("DIRECT-xy-anything", ""))
        assertFalse(GlassesPeerMatch.matches("DIRECT-xy-anything", "   "))
    }

    /** A malformed address is refused rather than used as a partial suffix. */
    @Test
    fun `a malformed MAC is not a usable suffix`() {
        assertNull(GlassesPeerMatch.strippedMac("DE:5B:F7"))
        assertNull(GlassesPeerMatch.strippedMac("DE:5B:F7:29:AA:01:02"))
        assertNull(GlassesPeerMatch.strippedMac("ZZ:5B:F7:29:AA:01"))
        assertNull(GlassesPeerMatch.strippedMac("٠٠:00:00:00:00:00"))
        assertFalse(GlassesPeerMatch.matches("DIRECT-xy-DE5BF7", "DE:5B:F7"))
    }

    @Test
    fun `both colon and dash separated forms strip to the same suffix`() {
        assertEquals("DE5BF729AA01", GlassesPeerMatch.strippedMac("DE:5B:F7:29:AA:01"))
        assertEquals("DE5BF729AA01", GlassesPeerMatch.strippedMac("DE-5B-F7-29-AA-01"))
        assertEquals("DE5BF729AA01", GlassesPeerMatch.strippedMac(" DE5BF729AA01 "))
    }

    @Test
    fun `a blank device name is never a match`() {
        assertFalse(GlassesPeerMatch.matches(null, mac))
        assertFalse(GlassesPeerMatch.matches("", mac))
        assertFalse(GlassesPeerMatch.matches("   ", mac))
    }
}
