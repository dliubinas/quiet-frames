package com.cy01.fixtures

/**
 * Renders [RecordedSession] lines as the exact NDJSON text [RecordedSessionLoader]
 * parses back.
 *
 * The write-side mirror of [RecordedSessionLoader]: kept as its own small,
 * dependency-free object for the same reason [MiniJson] is hand-rolled rather
 * than pulled from a library — the schema is small and fixed, and a real
 * serializer would be the wrong trade for it. Every function here produces one
 * complete, self-contained JSON object with no trailing newline; callers
 * ([RecordingGattLink], and the probe's own recorder) own line termination and
 * flushing.
 *
 * Public rather than internal so the diagnostic probe emits the identical
 * format instead of a hand-copied one. A second implementation of the schema
 * would drift, and the whole point is that a recorded session loads back
 * through [RecordedSessionLoader].
 */
object RecordedSessionEncoder {
    fun metaLine(meta: SessionMeta): String = buildString {
        append("{\"v\":").append(meta.v)
        append(",\"kind\":\"meta\"")
        appendField("sessionId", meta.sessionId)
        appendField("startedAt", meta.startedAt)
        append(",\"device\":{")
        appendField("name", meta.device.name, leadingComma = false)
        appendField("fw", meta.device.fw)
        append('}')
        append(",\"phone\":{")
        appendField("model", meta.phone.model, leadingComma = false)
        append(",\"sdk\":").append(meta.phone.sdk)
        append('}')
        appendField("app", meta.app)
        append(",\"mtu\":").append(meta.mtu)
        // Always written, including UNSPECIFIED: a file that states "unknown"
        // is a different and better thing from one that leaves the reader to
        // assume. Only files from before the provenance field was introduced omit it.
        appendField("provenance", meta.provenance.name)
        append('}')
    }

    fun gattLine(t: Long, event: String, status: Int?, state: Int?): String = buildString {
        append("{\"t\":").append(t)
        append(",\"kind\":\"gatt\"")
        appendField("event", event)
        append(",\"status\":").append(status?.toString() ?: "null")
        append(",\"state\":").append(state?.toString() ?: "null")
        append('}')
    }

    fun notifyLine(t: Long, char: String, bytes: ByteArray): String =
        payloadLine(t, "notify", char, bytes)

    fun writeLine(t: Long, char: String, bytes: ByteArray): String =
        payloadLine(t, "write", char, bytes)

    fun noteLine(t: Long, text: String): String = buildString {
        append("{\"t\":").append(t)
        append(",\"kind\":\"note\"")
        appendField("text", text)
        append('}')
    }

    fun captureLine(entry: RecordedEntry.Capture): String = buildString {
        append("{\"t\":").append(entry.t)
        append(",\"kind\":\"capture\"")
        appendField("event", entry.event)
        appendField("captureId", entry.captureId)
        entry.cause?.let { appendField("cause", it) }
        entry.route?.let { appendField("route", it) }
        append('}')
    }

    private fun payloadLine(t: Long, kind: String, char: String, bytes: ByteArray): String = buildString {
        append("{\"t\":").append(t)
        append(",\"kind\":\"").append(kind).append('"')
        appendField("char", char)
        appendField("hex", Hex.encode(bytes))
        append('}')
    }

    /** Appends `,"key":"escaped-value"` (or without the leading comma for the first field in an object). */
    private fun StringBuilder.appendField(key: String, value: String, leadingComma: Boolean = true) {
        if (leadingComma) append(',')
        append('"').append(key).append("\":\"").append(MiniJson.escape(value)).append('"')
    }
}
