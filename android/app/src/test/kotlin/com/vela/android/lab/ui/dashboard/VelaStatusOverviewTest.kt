package com.vela.android.lab.ui.dashboard

import java.io.File
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Existing host-only source/state contract style; not a Compose render or device accessibility run. */
class VelaStatusOverviewTest {
    private val app = listOf(File("."), File("app"), File("android/app")).first { File(it, "src/main/kotlin").isDirectory }
    private fun source(name: String) = File(app, "src/main/kotlin/com/vela/android/lab/ui/dashboard/$name.kt").readText()
    @Test fun `clear Spanish capability statements do not pretend to observe live AppState`() {
        assertEquals("Estado de VELA", VelaStatusOverviewContent.title)
        assertEquals("Los datos para el aprendizaje todavía no se recopilan automáticamente.", VelaStatusOverviewContent.learning)
        assertTrue(VelaStatusOverviewContent.safety.contains("no envía órdenes ni inicia operaciones"))
        assertTrue(VelaStatusOverviewContent.next.startsWith("Próximo paso seguro:"))
        assertTrue(VelaStatusOverviewContent.advanced.contains("Más → Diagnóstico"))
        val text = source("VelaStatusOverviewContent")
        assertFalse(text.contains("AppState.mode)")); assertFalse(text.contains("modeLabel"))
        assertFalse(text.contains("aprendizaje listo")); assertFalse(text.contains("rentabilidad garantizada"))
    }
    @Test fun `card is read only and cannot create dataset broker or Paper side effects`() {
        val card = source("VelaStatusOverviewCard"); val content = source("VelaStatusOverviewContent")
        listOf(card, content).forEach {
            assertFalse(Regex("onClick|LaunchedEffect|DisposableEffect|ViewModel|collectAsState|AppState\\(|marketdataset|data\\.paper|startStream|submitOnce|openDatabase").containsMatchIn(it))
        }
        assertTrue(card.contains("fun VelaStatusOverviewCard()"))
        assertFalse(card.contains("Button(")); assertFalse(card.contains("remember"))
    }
    @Test fun `only Home gains one card while existing navigation remains available`() {
        val sections = source("VelaDashboardSections")
        assertEquals(1, Regex("VelaStatusOverviewCard\\(\\)").findAll(sections).count())
        val home = sections.substringAfter("private fun HomeSection(").substringBefore("private fun MarketSection(")
        assertTrue(home.contains("VelaStatusOverviewCard()"))
        assertTrue(home.contains("ScreenColumn("))
        listOf("VelaDestination.HOME", "VelaDestination.MARKET", "VelaDestination.DIAGNOSTICS", "VelaDestination.PAPER").forEach { assertTrue(sections.contains(it)) }
    }
    @Test fun `vertical wrapping and heading semantics support narrow screen structure`() {
        val card = source("VelaStatusOverviewCard")
        assertTrue(card.contains("Column(")); assertTrue(card.contains("fillMaxWidth()"))
        assertTrue(card.contains("heading()")); assertTrue(card.contains("Modifier.semantics"))
        assertFalse(Regex("\\.width\\(|\\.height\\(|maxLines\\s*=|TextOverflow|horizontalScroll").containsMatchIn(card))
        listOf("title", "safety", "learning", "next", "advanced").forEach {
            assertTrue(card.contains("VelaStatusOverviewContent.$it"))
        }
    }
}
