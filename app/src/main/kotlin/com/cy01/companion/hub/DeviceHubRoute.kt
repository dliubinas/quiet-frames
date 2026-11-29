package com.cy01.companion.hub

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cy01.link.Cy01Session

/**
 * Wires [DeviceHubViewModel] to [DeviceHubScreen].
 *
 * The only thing that will need to change once a DI framework and a real
 * transport-backed [Cy01Session] land is where [session] comes from — this
 * function, [DeviceHubViewModel] and [DeviceHubScreen] all stay as they are.
 */
@Composable
fun DeviceHubRoute(
    session: Cy01Session,
    modifier: Modifier = Modifier,
    viewModel: DeviceHubViewModel = viewModel(factory = DeviceHubViewModel.factory(session)),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    DeviceHubScreen(uiState = uiState, modifier = modifier)
}
