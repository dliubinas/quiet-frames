package com.cy01.companion.voice

import com.cy01.link.MicrophoneSource
import java.io.File

/** Release builds have no diagnostic marker handling or raw audio retention. */
object DiagnosticMicrophone {
    @Suppress("UNUSED_PARAMETER")
    fun wrap(privateDir: File, source: MicrophoneSource): MicrophoneSource = source
}
