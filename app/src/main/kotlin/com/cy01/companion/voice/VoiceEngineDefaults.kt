package com.cy01.companion.voice

/** Default to Parakeet while preserving any recognised stored owner choice. */
fun resolveDefaultVoiceEngine(stored: String?): VoiceEngine =
    VoiceEngine.entries.firstOrNull { it.name == stored } ?: VoiceEngine.PARAKEET
