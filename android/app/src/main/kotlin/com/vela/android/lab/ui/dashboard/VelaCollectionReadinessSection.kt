package com.vela.android.lab.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/**
 * The collection readiness card. It holds no state and runs nothing when composed: only its two buttons call anything,
 * and without a callback they stay disabled and say why.
 */
@Composable
internal fun VelaCollectionReadinessSection(
    model: VelaCollectionReadinessModel,
    onStart: (() -> Unit)?,
    onStop: (() -> Unit)?,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(VelaCollectionReadinessContent.title, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Text(model.status, style = MaterialTheme.typography.titleSmall)
            Text(model.explanation, style = MaterialTheme.typography.bodyMedium)
            model.facts.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Text(model.nextStep, style = MaterialTheme.typography.bodyMedium)
            Button(
                onClick = { onStart?.invoke() },
                enabled = model.startEnabled && onStart != null,
                modifier = Modifier.fillMaxWidth().semantics {
                    model.startUnavailableReason?.let { stateDescription = it }
                },
            ) {
                Text(VelaCollectionReadinessContent.start)
            }
            model.startUnavailableReason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            OutlinedButton(
                onClick = { onStop?.invoke() },
                enabled = model.stopEnabled && onStop != null,
                modifier = Modifier.fillMaxWidth().semantics {
                    model.stopUnavailableReason?.let { stateDescription = it }
                },
            ) {
                Text(VelaCollectionReadinessContent.stop)
            }
            model.stopUnavailableReason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            model.notes.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
