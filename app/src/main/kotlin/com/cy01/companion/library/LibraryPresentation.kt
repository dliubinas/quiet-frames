package com.cy01.companion.library

import com.cy01.companion.R

/** Presentation only: historical facts come from this item, never today's settings. */
data class LibraryPresentation(val title: String, val excerpt: String, val location: String,
    val processing: String, val privacy: String)

internal fun providerLabel(id: String?, text: (Int) -> String): String = when (id?.lowercase()) {
    "anthropic" -> "Anthropic"
    "openai" -> "OpenAI"
    "openrouter" -> "OpenRouter"
    else -> text(R.string.source_unknown_provider)
}

private fun knownCloudProvider(id: String) = id.lowercase() in setOf("anthropic", "openai", "openrouter")

private fun shortTitle(value: String, fallback: String): String = value.trim().lineSequence()
    .firstOrNull { it.isNotBlank() }?.take(72)?.let { if (value.trim().length > 72) "$it…" else it } ?: fallback

private fun uploadLabel(sent: Boolean, provider: String?, at: Long?, text: (Int) -> String): String =
    if (sent || provider != null || at != null) text(R.string.source_upload_recorded) + " · " + providerLabel(provider, text)
    else text(R.string.source_upload_unknown)

fun LibraryItem.presentation(text: (Int) -> String): LibraryPresentation {
    val phone = text(R.string.source_saved_phone)
    val defaultTitle: String
    val summary: String
    val location: String
    val processing: String
    val privacy: String
    when (this) {
        is LibraryItem.Voice -> {
            defaultTitle = shortTitle(excerpt, text(R.string.source_words))
            summary = excerpt
            location = phone
            processing = when (row.asrProviderId) {
                "vosk" -> text(R.string.source_vosk)
                "sherpa-onnx" -> if (row.asrModelId?.startsWith("parakeet-") == true)
                    text(R.string.source_parakeet) else text(R.string.source_local_recognizer)
                else -> text(R.string.source_recognizer_unknown)
            }
            privacy = uploadLabel(row.sentToCloud, row.sentToProviderId, row.sentToCloudAtEpochMs, text)
        }
        is LibraryItem.Answer -> {
            defaultTitle = shortTitle(row.prompt, text(R.string.source_answer))
            summary = row.responseText
            location = phone
            processing = text(R.string.source_answer_from) + " " + providerLabel(row.providerId, text)
            privacy = text(if (knownCloudProvider(row.providerId)) R.string.source_text_sent else R.string.source_upload_unknown)
        }
        is LibraryItem.PhotoAnswer -> {
            defaultTitle = shortTitle(row.prompt, text(R.string.source_photo_answer))
            summary = row.responseText
            location = phone
            processing = text(R.string.source_answer_from) + " " + providerLabel(row.providerId, text)
            privacy = text(if (knownCloudProvider(row.providerId)) R.string.source_photo_sent else R.string.source_upload_unknown) + " " + when {
                row.thumbnailMediaId == null -> text(R.string.source_removed)
                source?.file?.isFile != true -> text(R.string.source_photo_missing)
                else -> text(R.string.source_photo_kept)
            }
        }
        is LibraryItem.Asset -> {
            defaultTitle = text(when {
                records.singleOrNull()?.mediaKind == "THUMBNAIL" -> R.string.source_small_photo
                records.singleOrNull()?.mediaKind == "ORIGINAL" -> R.string.source_original
                isPhoto -> R.string.source_photo
                else -> R.string.source_file
            })
            summary = text(if (fileTime) R.string.source_file_time else R.string.source_capture_time)
            location = text(if (file?.isFile == true) R.string.source_file_phone else R.string.source_file_unavailable)
            processing = text(R.string.source_processing_unknown)
            privacy = if (records.isEmpty()) text(R.string.source_upload_unknown) else records.map {
                uploadLabel(it.sentToCloud, it.sentToProviderId, it.sentToCloudAtEpochMs, text)
            }.distinct().joinToString("\n")
        }
    }
    return LibraryPresentation(metadata?.title?.takeIf { it.isNotBlank() } ?: defaultTitle,
        summary.take(240), location, processing, privacy)
}

/** Cleanup is a visible outcome, not hidden technical telemetry. Error codes live in details. */
internal fun cleanupSummary(count: Int, text: (Int) -> String): String =
    "$count · ${text(R.string.cleanup_pending)}"
