package com.cy01.companion.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.cy01.companion.R

/** Deliberate disclosure, contained in the same scrolling viewport as its caller. */
@Composable
fun Disclosure(label: String, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val state = stringResource(if (expanded) R.string.disclosure_expanded else R.string.disclosure_collapsed)
    Column {
        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.semantics { stateDescription = state }) {
            Text(label)
            Text(if (expanded) " −" else " +")
        }
        if (expanded) content()
    }
}
