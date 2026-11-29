package com.cy01.companion.glasses

import com.cy01.audio.*
import kotlinx.coroutines.flow.MutableStateFlow

class FakeAudioRouteReadiness : AudioRouteReadiness {
    override val observations = MutableStateFlow(AudioReadinessState())
}
