package com.vela.android.lab.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/** One local show/hide flag. No state collection, effects, IO or trading controls. */
@Composable
internal fun VelaDataQualitySection(state: DataQualityUiState) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val panel = VelaDataQualityPresentation.panel(state, expanded)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(VelaStatusOverviewContent.Quality.title, style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Text(panel.status, style = MaterialTheme.typography.titleMedium)
        Text(panel.explanation, style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = { expanded = !expanded },
            modifier = Modifier.semantics { stateDescription = panel.toggleState }) {
            Text(panel.toggleLabel)
        }
        panel.details.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}
