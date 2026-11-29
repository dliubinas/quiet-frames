package com.cy01.companion.ui.components

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import com.cy01.companion.theme.Cy01Theme

// Fake preview values only. No controller, storage, service or device access.
private val previewFacts = StatusFacts(
    "Controls connected", "Microphone unknown", "Output unknown", "Battery 74%",
    "Battery checked 2 minutes ago", "Text cloud off", "Image cloud off",
)

@Preview(name = "Light", widthDp = 360, showBackground = true)
@Preview(name = "Dark", widthDp = 360, showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
private annotation class BothThemes

@Composable
private fun PreviewFrame(content: @Composable () -> Unit) {
    Cy01Theme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                content()
            }
        }
    }
}

@BothThemes @Composable
private fun StatusCardPreview() = PreviewFrame {
    StatusCard(previewFacts, "Show glasses facts", {})
}

@BothThemes @Composable
private fun StatusStripPreview() = PreviewFrame {
    StatusCard(previewFacts, "Show glasses facts", {}, compact = true)
}

@BothThemes @Composable
private fun MomentCardPreview() = PreviewFrame {
    MomentCard(MomentKey(MomentType.Conversation, "preview-1"), "3 October · 10:24",
        "A question from the walk", "What was the name of that tree?", "Saved on phone",
        "Answer from OpenAI · cloud", "Open question", {})
}

@BothThemes @Composable
private fun ProvenancePreview() = PreviewFrame {
    ProvenanceBadge("Saved on phone", "Answer from OpenAI · cloud")
    ProvenanceBadge("Storage unknown", "Historical processing unknown")
}

@BothThemes @Composable
private fun PhotoBadgePreview() = PreviewFrame {
    SmallPhotoBadge("Small photo · 384 × 288")
    SmallPhotoBadge("Original photo · 1920 × 1080")
}

class StopPreviewStates : PreviewParameterProvider<Int> {
    override val values = sequenceOf(0, 1, 2)
}

@BothThemes @Composable
private fun StopPreview(@PreviewParameter(StopPreviewStates::class) state: Int) = PreviewFrame {
    StopFooter(
        summary = listOf("No operation active", "Listening on phone", "Stopping · waiting for cleanup")[state],
        stopLabel = "Stop", stoppingLabel = "Stopping…", stopEnabled = state == 1,
        stopping = state == 2, onStop = {}, actionLabel = "Start", actionEnabled = state == 0,
    )
}

class NoticePreviewKinds : PreviewParameterProvider<NoticeKind> {
    override val values = NoticeKind.entries.asSequence()
}

@BothThemes @Composable
private fun NoticePreview(@PreviewParameter(NoticePreviewKinds::class) kind: NoticeKind) = PreviewFrame {
    Notice(kind, "Source limits", "A small local photo may not contain enough detail to read text.",
        actionLabel = "Show details")
}

@BothThemes @Composable
private fun SegmentedPreview() = PreviewFrame {
    SegmentedControl(listOf(SegmentOption("day", "Day"), SegmentOption("week", "This week")), "day", {})
}

@BothThemes @Composable
private fun ChipPreview() = PreviewFrame {
    TypeChip("Conversations", true, {})
    TypeChip("Photos", false, {}, enabled = false)
}

@BothThemes @Composable
private fun ConversationPreview() = PreviewFrame {
    ConversationTurn(TurnSpeaker.Owner, "You · checked words", "What tree did I see?",
        "Parakeet · on phone", originalText = "Original: what tree did eye see",
        disclosure = "Send this text to OpenAI", actionLabel = "Ask OpenAI")
    ConversationTurn(TurnSpeaker.Answer, "Answer", "It may have been a eucalyptus.",
        "OpenAI · cloud · not saved")
}

@BothThemes @Composable
private fun SettingsPreview() = PreviewFrame {
    SettingsRow("Voice model", "Parakeet", "Runs on this phone", "Choose voice model", {})
}

@BothThemes @Composable
private fun PrimaryActionPreview() = PreviewFrame { PrimaryAction("Start a question", {}) }
