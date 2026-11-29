package com.cy01.companion.hub

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.cy01.link.Cy01ConnectionState
import com.cy01.link.Cy01DomainEvent
import com.cy01.link.Cy01Session
import com.cy01.link.Cy01Telemetry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Everything the device hub screen needs, combined from [Cy01Session].
 *
 * Deliberately carries the domain types [Cy01ConnectionState] and
 * [Cy01DomainEvent] rather than a hand-rolled presentation model: the screen
 * matches on them exhaustively, so the compiler — not a reviewer — catches a
 * state or a [com.cy01.link.DisconnectCause] the UI forgot to render.
 */
data class DeviceHubUiState(
    val connectionState: Cy01ConnectionState = Cy01ConnectionState.Idle,
    val telemetry: Cy01Telemetry = Cy01Telemetry.Empty,
    val recentEvents: List<Cy01DomainEvent> = emptyList(),
)

/**
 * Backs the device hub screen.
 *
 * Takes its [Cy01Session] as a constructor parameter rather than looking one
 * up, so a DI framework can hand it a real, transport-backed session later
 * (`@HiltViewModel` + `@Inject`) without this class or the screen above it
 * changing shape — only [factory] and its call site would go away.
 */
class DeviceHubViewModel(
    session: Cy01Session,
    maxRecentEvents: Int = MAX_RECENT_EVENTS,
) : ViewModel() {

    private val recentEvents = MutableStateFlow<List<Cy01DomainEvent>>(emptyList())

    init {
        // Collected unconditionally, not while-subscribed: matching the
        // eagerness [Cy01Session.events] itself requires of collectors, so a
        // rotation or a screen the owner isn't looking at doesn't lose events
        // — device sessions are scarce enough that dropping one is the worst
        // available failure mode.
        viewModelScope.launch {
            session.events.collect { event ->
                recentEvents.update { current -> (listOf(event) + current).take(maxRecentEvents) }
            }
        }
    }

    val uiState: StateFlow<DeviceHubUiState> = combine(
        session.state,
        session.telemetry,
        recentEvents,
    ) { connectionState, telemetry, events ->
        DeviceHubUiState(connectionState, telemetry, events)
    }.stateIn(
        scope = viewModelScope,
        // Eagerly, not WhileSubscribed: this state must stay current even
        // between `.value` reads with no active collector (tests do exactly
        // that), the same way the underlying session flows always are.
        started = SharingStarted.Eagerly,
        initialValue = DeviceHubUiState(
            connectionState = session.state.value,
            telemetry = session.telemetry.value,
            recentEvents = recentEvents.value,
        ),
    )

    companion object {
        private const val MAX_RECENT_EVENTS = 50

        fun factory(session: Cy01Session): ViewModelProvider.Factory = viewModelFactory {
            initializer { DeviceHubViewModel(session) }
        }
    }
}
