package com.cy01.companion.ask

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.cy01.companion.assistant.AnswerSave
import com.cy01.companion.assistant.AssistantState
import com.cy01.companion.ui.components.ConversationTurn
import com.cy01.companion.ui.components.Notice
import com.cy01.companion.ui.components.NoticeKind
import com.cy01.companion.ui.components.Disclosure
import androidx.compose.ui.res.stringResource
import com.cy01.companion.R
import com.cy01.companion.ui.components.TurnSpeaker
import java.text.DateFormat
import java.util.Date

@Composable
fun AskScreen(
    state: AskUiState,
    provider: String,
    cloudEnabled: Boolean,
    operationsAllowed: Boolean,
    requestBusy: Boolean,
    replayBusy: Boolean,
    replayFailure: String?,
    onStart: () -> Unit,
    onEdit: (String) -> Unit,
    onCheckFinal: (String) -> Unit,
    onReplay: (AskTurn) -> Unit,
    onSettings: () -> Unit,
    onVoiceSetup: () -> Unit,
    photoControls: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(modifier.testTag("askScreen"), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text(stringResource(R.string.ask_send), style = MaterialTheme.typography.headlineLarge)
            Text(stringResource(R.string.ux_listen_check_the_words_then_ask), style = MaterialTheme.typography.bodyLarge)
        }
        items(state.turns, key = { "turn/${it.requestId}" }) { turn ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ConversationTurn(TurnSpeaker.Owner, stringResource(R.string.ux_you_asked), turn.prompt,
                    metadata = stringResource(R.string.ask_question_for, turn.provider),
                    originalText = turn.source?.text)
                turn.answer?.let { answer ->
                    ConversationTurn(TurnSpeaker.Answer, stringResource(R.string.ux_answer), answer.reply,
                        metadata = turn.provider,
                        disclosure = when (answer.save) {
                            AnswerSave.Saving -> stringResource(R.string.ux_saving)
                            AnswerSave.Saved -> stringResource(R.string.ux_saved)
                            AnswerSave.NotSaved -> stringResource(R.string.ux_answer_not_saved)
                        }, actionLabel = stringResource(R.string.ux_replay_locally), onAction = { onReplay(turn) },
                        actionEnabled = operationsAllowed && !requestBusy && !replayBusy && !state.listening)
                }
                turn.answer?.let { answer -> Disclosure(stringResource(R.string.technical_details)) {
                    Text("${answer.provenance.providerId} · ${answer.provenance.modelId} · " +
                        DateFormat.getDateTimeInstance().format(Date(answer.receivedAtEpochMs)))
                } }
                when (val status = turn.status) {
                    is AssistantState.Thinking -> Text(stringResource(R.string.ask_asking, turn.provider))
                    is AssistantState.Speaking -> Text(stringResource(R.string.ux_speaking_on_media_output))
                    is AssistantState.Failed -> {
                        Notice(NoticeKind.Warning, stringResource(R.string.ux_request_stopped), stringResource(R.string.ux_request_retention_hint),
                            actionLabel = stringResource(R.string.ux_listen_again), onAction = onStart)
                        Disclosure(stringResource(R.string.technical_details)) { Text(status.reason) }
                    }
                    else -> Unit
                }
            }
        }
        item {
            if (state.listening || state.finishing) {
                Text(when {
                    state.finishing -> stringResource(R.string.ask_finishing)
                    state.capturing -> stringResource(R.string.ux_listening_on_your_phone)
                    state.captureStarted || state.failure != null -> stringResource(R.string.ux_listening_stopped)
                    else -> stringResource(R.string.ux_waiting_for_microphone)
                },
                    style = MaterialTheme.typography.titleLarge)
                state.partial?.let {
                    ConversationTurn(TurnSpeaker.Owner, stringResource(R.string.ux_provisional_words), it,
                        stringResource(R.string.ux_partial_words_hint))
                }
                state.finals.asReversed().forEach { Text(stringResource(R.string.ask_final_words, it.text)) }
            } else {
                if (state.draft != null) TextButton(onClick = onStart, enabled = operationsAllowed && !requestBusy && !replayBusy) { Text(stringResource(R.string.ux_listen_again)) }
            }
            state.failure?.let { failure ->
                Notice(NoticeKind.Warning, stringResource(R.string.ux_listening_stopped), stringResource(R.string.ux_listening_retention_hint),
                    actionLabel = stringResource(R.string.ux_check_voice_setup), onAction = onVoiceSetup)
                Disclosure(stringResource(R.string.technical_details)) { Text(failure) }
            }
        }
        state.draft?.let { draft ->
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.ux_check_your_question), style = MaterialTheme.typography.headlineSmall)
                    if (state.preparing) Text(stringResource(R.string.ux_preparing_question_note))
                    Disclosure(stringResource(R.string.ux_original_recognition)) {
                        Text(draft.recognizer)
                        draft.source?.let { Text(it.text) }
                    }
                    if (draft.emptyCapture) Notice(NoticeKind.Info, stringResource(R.string.ux_empty_draft_no_final_words_arrived),
                        stringResource(R.string.ux_empty_question_hint))
                    OutlinedTextField(draft.checkedText, onEdit, Modifier.fillMaxWidth().testTag("checkedQuestion"),
                        label = { Text(stringResource(R.string.ux_your_checked_question)) })
                    if (state.finals.size > 1) {
                        Text(stringResource(R.string.ux_choose_a_finalized_phrase_to_check))
                        state.finals.asReversed().forEach { final ->
                            TextButton(onClick = { onCheckFinal(final.key) }) { Text(final.text) }
                        }
                    }
                    Text(stringResource(R.string.ask_payload, provider))
                    if (!cloudEnabled) Notice(NoticeKind.Info, stringResource(R.string.ux_cloud_assistant_is_off),
                        stringResource(R.string.ux_cloud_off_hint),
                        actionLabel = stringResource(R.string.ux_privacy_and_providers), onAction = onSettings)
                }
            }
        }
        if (replayBusy) item { Text(stringResource(R.string.ux_replay_on_media_output)) }
        replayFailure?.let { failure -> item {
            Notice(NoticeKind.Warning, stringResource(R.string.ux_replay_stopped), stringResource(R.string.ux_replay_retention_hint))
            Disclosure(stringResource(R.string.technical_details)) { Text(failure) }
        } }
        item {
            Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.ux_photo), style = MaterialTheme.typography.headlineSmall)
                photoControls()
            }
        }
    }
}
