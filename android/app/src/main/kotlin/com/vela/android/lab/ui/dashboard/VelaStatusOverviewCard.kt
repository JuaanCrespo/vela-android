package com.vela.android.lab.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * Static summary plus the data quality section. No state reads, effects or IO. The app has no quality report
 * to show: the offline collector is not wired, so the section receives none.
 * Wrapping vertical content fits the existing scrollable Home.
 */
@Composable
internal fun VelaStatusOverviewCard() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(VelaStatusOverviewContent.title, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() })
            Text(VelaStatusOverviewContent.safety, style = MaterialTheme.typography.bodyMedium)
            Text(VelaStatusOverviewContent.learning, style = MaterialTheme.typography.bodyMedium)
            Text(VelaStatusOverviewContent.next, style = MaterialTheme.typography.bodyMedium)
            Text(VelaStatusOverviewContent.advanced, style = MaterialTheme.typography.bodySmall)
            VelaDataQualitySection(VelaDataQualityPresentation.from(null))
        }
    }
}
