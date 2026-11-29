package com.cy01.companion.navigation

/** Root graph routes and stable nested destinations. Lab always belongs to Glasses. */
sealed class Cy01Destination(val route: String) {
    data object Ask : Cy01Destination("ask")
    data object Library : Cy01Destination("library")
    data object Glasses : Cy01Destination("glasses")
    data object Privacy : Cy01Destination("glasses/privacy")
    data object AppSettings : Cy01Destination("glasses/settings")
    data object DeveloperTools : Cy01Destination("glasses/settings/developer")
    data object VoiceSetup : Cy01Destination("glasses/voice_setup")
    data object Lab : Cy01Destination("glasses/lab")
    data object DeviceHub : Cy01Destination("glasses/lab/device_hub")
    data object Voice : Cy01Destination("glasses/lab/voice")
    data object Media : Cy01Destination("glasses/lab/media")
    data object Diagnostics : Cy01Destination("glasses/lab/diagnostics")
}
