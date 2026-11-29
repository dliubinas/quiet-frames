package com.cy01.companion.ask

import org.junit.Assert.*
import org.junit.Test

class AskActionTest {
    @Test fun `one action follows start listening review and sending`() {
        assertEquals(AskActionState(AskAction.START, true), askActionState(AskUiState(), true, false, false))
        assertEquals(AskActionState(AskAction.FINISH, true), askActionState(AskUiState(listening = true), true, false, false))
        assertEquals(AskActionState(AskAction.FINISH, false), askActionState(AskUiState(listening = true, finishing = true), true, false, false))
        val review = AskUiState(draft = QuestionDraft("checked words", null, "test"))
        assertEquals(AskActionState(AskAction.ASK, true), askActionState(review, true, false, false))
        assertFalse(askActionState(review.copy(preparing = true), true, false, false).enabled)
        assertFalse(askActionState(AskUiState(), true, true, false).enabled)
    }

    @Test fun `empty final words never become a sendable partial`() {
        val state = AskUiState(partial = "unfinished words", draft = QuestionDraft("", null, "test"))
        assertEquals(AskActionState(AskAction.ASK, false), askActionState(state, true, false, false))
    }

    @Test fun `Stop disables every action until cleanup ends`() {
        for (state in listOf(AskUiState(), AskUiState(listening = true),
            AskUiState(draft = QuestionDraft("kept draft", null, "test")))) {
            assertFalse(askActionState(state, false, false, false).enabled)
        }
        assertFalse(askActionState(AskUiState(), true, false, true).enabled)
    }
}
