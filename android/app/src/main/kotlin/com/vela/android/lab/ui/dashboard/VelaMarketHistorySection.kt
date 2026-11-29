package com.vela.android.lab.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * Two date fields and one explicit query button. It holds only the typed text. It runs nothing when composed: the
 * query callback is invoked by the button alone, and without one the button stays disabled.
 */
@Composable
internal fun VelaMarketHistorySection(
    present: (from: String, to: String) -> VelaMarketHistoryModel,
    onQuery: ((from: String, to: String) -> Unit)?,
) {
    var from by rememberSaveable { mutableStateOf("") }
    var to by rememberSaveable { mutableStateOf("") }
    val model = present(from, to)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(VelaMarketHistoryContent.title, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Text(VelaMarketHistoryContent.description, style = MaterialTheme.typography.bodyMedium)
            Text(model.status, style = MaterialTheme.typography.titleSmall)
            Text(model.explanation, style = MaterialTheme.typography.bodyMedium)
            Text(model.firstAvailable, style = MaterialTheme.typography.bodyMedium)
            Text(model.lastAvailable, style = MaterialTheme.typography.bodyMedium)
            Text(model.availableRange, style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = from,
                onValueChange = { from = it.take(DATE_LENGTH) },
                label = { Text(VelaMarketHistoryContent.fromLabel) },
                supportingText = { Text(VelaMarketHistoryContent.dateHint) },
                isError = model.startInvalid,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = to,
                onValueChange = { to = it.take(DATE_LENGTH) },
                label = { Text(VelaMarketHistoryContent.toLabel) },
                supportingText = { Text(VelaMarketHistoryContent.dateHint) },
                isError = model.endInvalid,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            model.dateProblem?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            Button(
                onClick = { onQuery?.invoke(from, to) },
                enabled = model.queryEnabled && onQuery != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(VelaMarketHistoryContent.action)
            }
            model.disabledReason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            model.details.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

private const val DATE_LENGTH = 10
