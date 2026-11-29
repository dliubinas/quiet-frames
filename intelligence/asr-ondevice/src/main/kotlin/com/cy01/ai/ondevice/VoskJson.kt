package com.cy01.ai.ondevice

/**
 * Pulls one flat string field out of a Vosk result JSON blob.
 *
 * Vosk's `getResult()`/`getPartialResult()`/`getFinalResult()` return JSON like
 * `{"text" : "hello world"}` or `{"partial" : "hel"}` — always a flat object
 * with at most a couple of string fields (`getResult()` can also include a
 * `"result"` array of per-word timing when `setWords(true)` is used, which we
 * don't enable, so we never need to parse it). Pulling in a full JSON library
 * for two known, flat, always-present-or-absent fields would be a strange
 * amount of dependency weight for what it buys; a small anchored regex is
 * exact for this shape and is trivial to unit-test on its own, independent of
 * Vosk or Android.
 */
private val TEXT_FIELD_REGEX = Regex("\"text\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
private val PARTIAL_FIELD_REGEX = Regex("\"partial\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")

/** Extracts the `"text"` field from a Vosk final/full result string, or `""` if absent. */
internal fun extractVoskText(json: String): String = extractField(json, TEXT_FIELD_REGEX)

/** Extracts the `"partial"` field from a Vosk partial-result string, or `""` if absent. */
internal fun extractVoskPartial(json: String): String = extractField(json, PARTIAL_FIELD_REGEX)

private fun extractField(json: String, regex: Regex): String {
    val raw = regex.find(json)?.groupValues?.get(1) ?: return ""
    return unescapeJsonString(raw)
}

private fun unescapeJsonString(raw: String): String = buildString(raw.length) {
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c == '\\' && i + 1 < raw.length) {
            when (val next = raw[i + 1]) {
                '"' -> append('"')
                '\\' -> append('\\')
                '/' -> append('/')
                'n' -> append('\n')
                't' -> append('\t')
                'r' -> append('\r')
                else -> append(next)
            }
            i += 2
        } else {
            append(c)
            i += 1
        }
    }
}
