package com.cy01.audio

class FakeAudioFocusGateway(private val grantFocus: Boolean = true) : AudioFocusGateway {

    var requestCount = 0
        private set
    var abandonCount = 0
        private set

    override fun requestVoiceCommunicationFocus(): Boolean {
        requestCount++
        return grantFocus
    }

    override fun abandonFocus() {
        abandonCount++
    }
}
