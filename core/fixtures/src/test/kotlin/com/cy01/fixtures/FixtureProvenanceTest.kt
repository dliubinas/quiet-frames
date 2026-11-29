package com.cy01.fixtures

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every committed fixture must say where it came from.
 *
 * An authored Opus timeline can differ from live cadence. The test enumerates
 * the resource directory so every fixture declares its provenance, including
 * newly added ones.
 */
class FixtureProvenanceTest {

    /**
     * What each committed fixture is expected to declare.
     *
     * All six resources are generated for offline replay. Their layouts and
     * timings preserve scenarios from the original hardware and authored traces.
     */
    private val expected = mapOf(
        "microphone-burst-start-to-stop.ndjson" to Provenance.SYNTHETIC,
        "recognition-photo-thumbnail-384x288.ndjson" to Provenance.SYNTHETIC,
        "safe-query-responses.ndjson" to Provenance.SYNTHETIC,
        "probe-offline-replay-demo.ndjson" to Provenance.SYNTHETIC,
        "safe-queries-battery-media-volume.ndjson" to Provenance.SYNTHETIC,
        "top-button-single-press-mic-start.ndjson" to Provenance.SYNTHETIC,
    )

    @Test
    fun everyCommittedFixtureDeclaresTheProvenanceItShould() {
        assertEquals(expected.toSortedMap(), declaredProvenance().toSortedMap())
        for (name in expected.keys) {
            val stream = requireNotNull(javaClass.classLoader.getResourceAsStream("fixtures/$name"))
            val header = stream.bufferedReader().use { MiniJson.parseObject(it.readLine()) }
            assertEquals(name, "generated stand-in for a recorded session", header["provenanceDetail"])
        }
    }

    /**
     * Guards the cheap way out of the test above: adding a fixture and
     * "labelling" it UNSPECIFIED would satisfy an exact-match assertion while
     * leaving the file exactly as unattributed as before.
     */
    @Test
    fun noCommittedFixtureLeavesItsProvenanceUnstated() {
        val unstated = declaredProvenance().filterValues { it == Provenance.UNSPECIFIED }.keys

        assertTrue("these fixtures do not say where they came from: $unstated", unstated.isEmpty())
    }

    private fun declaredProvenance(): Map<String, Provenance> =
        fixtureNames().associateWith { RecordedSession.loadResource("fixtures/$it").meta.provenance }

    private fun fixtureNames(): List<String> {
        val directory = javaClass.classLoader.getResource("fixtures")
            ?: error("fixtures/ is not on the test classpath")
        val names = File(directory.toURI())
            .listFiles { file -> file.isFile && file.name.endsWith(".ndjson") }
            .orEmpty()
            .map { it.name }
        check(names.isNotEmpty()) { "found no .ndjson fixtures to check under $directory" }
        return names
    }
}
