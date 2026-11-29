package com.cy01.fixtures

import com.cy01.protocol.Cy01CommandRisk

/**
 * Parses the NDJSON [RecordedSession] format.
 *
 * One JSON object per non-blank line. The first must have `"kind":"meta"`;
 * every later line is dispatched on its own `"kind"`. An unrecognised `kind`
 * is rejected rather than skipped, so a typo in a hand-edited fixture line
 * fails loudly at load time instead of silently vanishing from the replay.
 *
 * The one exception is the very last line, if it fails to parse as JSON *at
 * all* (as opposed to parsing fine but having unrecognised content — that
 * still fails loudly, same as any other line). [RecordingGattLink] flushes
 * after every complete line and never mid-line, so the only way a live
 * capture can ever produce a syntactically broken line is a process death
 * partway through writing the last one. Dropping that single incomplete line
 * rather than failing the whole load is what makes a session recorded right
 * up to a crash still worth loading — this loader cannot distinguish that
 * from a typo at the end of a hand-edited fixture, which is a fair trade
 * given how much rarer the latter is.
 */
internal object RecordedSessionLoader {
    fun parse(ndjson: String): RecordedSession {
        val lines = ndjson.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        require(lines.isNotEmpty()) { "Recorded session has no lines" }

        val metaJson = MiniJson.parseObject(lines.first())
        require(metaJson["kind"] == "meta") {
            "First line of a recorded session must have kind=\"meta\", got: ${metaJson["kind"]}"
        }
        val meta = parseMeta(metaJson)
        val entryLines = lines.drop(1)
        val entries = entryLines.mapIndexedNotNull { index, line ->
            val json = try {
                MiniJson.parseObject(line)
            } catch (malformed: IllegalArgumentException) {
                if (index == entryLines.lastIndex) {
                    return@mapIndexedNotNull null
                }
                throw malformed
            }
            parseEntry(line, json)
        }
        return RecordedSession(meta, entries)
    }

    private fun parseMeta(json: Map<String, Any?>): SessionMeta {
        val device = json.obj("device")
        val phone = json.obj("phone")
        return SessionMeta(
            v = json.int("v"),
            sessionId = json.str("sessionId"),
            startedAt = json.str("startedAt"),
            device = DeviceInfo(name = device.str("name"), fw = device.str("fw")),
            phone = PhoneInfo(model = phone.str("model"), sdk = phone.int("sdk")),
            app = json.str("app"),
            mtu = json.int("mtu"),
            // Optional, unlike every other meta field: files written before
            // the provenance field was introduced must still load. Absent means
            // UNSPECIFIED, never a guess. An unrecognised value is rejected
            // like an unrecognised entry kind, so a typo cannot silently
            // downgrade a hardware capture to "unknown".
            provenance = json.strOrNull("provenance")?.let { raw ->
                runCatching { Provenance.valueOf(raw) }.getOrElse {
                    throw IllegalArgumentException("Unknown provenance \"$raw\" in meta line: $json")
                }
            } ?: Provenance.UNSPECIFIED,
        )
    }

    private fun parseEntry(line: String, json: Map<String, Any?>): RecordedEntry {
        val t = json.long("t")
        return when (val kind = json.str("kind")) {
            "gatt" -> RecordedEntry.GattEvent(
                t = t,
                event = json.str("event"),
                status = json.intOrNull("status"),
                state = json.intOrNull("state"),
            )
            "notify" -> RecordedEntry.Notify(
                t = t,
                char = json.str("char"),
                hex = json.str("hex"),
            )
            "write" -> RecordedEntry.Write(
                t = t,
                char = json.str("char"),
                hex = json.str("hex"),
                name = json.strOrNull("name"),
                risk = json.strOrNull("risk")?.let { raw ->
                    runCatching { Cy01CommandRisk.valueOf(raw) }.getOrElse {
                        throw IllegalArgumentException("Unknown risk \"$raw\" in line: $line")
                    }
                },
            )
            "note" -> RecordedEntry.Note(t = t, text = json.str("text"))
            "capture" -> RecordedEntry.Capture(t = t, event = json.str("event"),
                captureId = json.str("captureId"), cause = json.strOrNull("cause"),
                route = json.strOrNull("route"))
            else -> throw IllegalArgumentException("Unknown recorded-session entry kind \"$kind\" in line: $line")
        }
    }

    // --- small typed accessors over the hand-parsed JSON map ---

    private fun Map<String, Any?>.str(key: String): String =
        this[key] as? String
            ?: throw IllegalArgumentException("Missing or non-string field \"$key\" in: $this")

    private fun Map<String, Any?>.strOrNull(key: String): String? = this[key] as? String

    private fun Map<String, Any?>.int(key: String): Int =
        (this[key] as? Long)?.toInt()
            ?: throw IllegalArgumentException("Missing or non-numeric field \"$key\" in: $this")

    private fun Map<String, Any?>.intOrNull(key: String): Int? = (this[key] as? Long)?.toInt()

    private fun Map<String, Any?>.long(key: String): Long =
        (this[key] as? Long)
            ?: throw IllegalArgumentException("Missing or non-numeric field \"$key\" in: $this")

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.obj(key: String): Map<String, Any?> =
        this[key] as? Map<String, Any?>
            ?: throw IllegalArgumentException("Missing or non-object field \"$key\" in: $this")
}
