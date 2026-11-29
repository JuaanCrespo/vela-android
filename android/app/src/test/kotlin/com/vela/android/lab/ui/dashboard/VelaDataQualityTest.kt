package com.vela.android.lab.ui.dashboard

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Host-only source and state tests: not a Compose render, device interaction or screen reader run.
 * Report fixtures are produced by the real offline collector over disposable JDBC databases.
 */
class VelaDataQualityTest {
    @TempDir lateinit var temp: Path
    private val app = listOf(File("."), File("app"), File("android/app")).first { File(it, "src/main/kotlin").isDirectory }
    private fun source(name: String) = File(app, "src/main/kotlin/com/vela/android/lab/ui/dashboard/$name.kt").readText()
    private val text = VelaStatusOverviewContent.Quality
    private val opened = mutableListOf<MarketDatasetStore>()

    @AfterEach fun close() = opened.forEach { it.close() }

    private class Rig(val store: MarketDatasetStore, val session: OfflineCollectorSession)

    private fun rig(limits: CollectorLimits = CollectorLimits(), symbols: List<String> = listOf("SPY")): Rig {
        val store = MarketDatasetStore.open(JdbcMarketConnection(temp.resolve("ux-${opened.size}.db")), DatasetId("ux02-disposable"))
        opened += store
        val collector = OfflineMarketCollector(StoreBackedEvidenceWriter(store, iexConfig), limits)
        return Rig(store, collector.active(request(symbols = symbols)))
    }

    private fun ui(session: OfflineCollectorSession, cutoff: Long) = VelaDataQualityPresentation.from(session.qualityReport(stamp(cutoff)))

    private fun completed(): OfflineCollectorSession = rig().session.also {
        it.feed(minuteBar(0), 60); it.feed(minuteBar(1), 120); it.stop(stamp(130))
    }

    @Test fun `without a report the status is truthful and every counter is unavailable`() {
        val state = VelaDataQualityPresentation.from(null)
        assertEquals("Calidad todavía no evaluada", state.status)
        assertEquals("Todavía no hay una evaluación disponible en la app.", state.explanation)
        assertEquals("Datos recibidos: No disponible", state.received)
        assertEquals("Datos rechazados: No disponible", state.rejected)
        assertEquals("Períodos sin información: No disponible", state.missing)
        assertTrue(state.nextStep.startsWith("Próximo paso seguro:"))
        assertFalse(listOf(state.status, state.explanation, state.received, state.rejected, state.missing, state.nextStep)
            .any { line -> line.any { it.isDigit() } })
    }

    @Test fun `an empty report is not a healthy report`() {
        val session = rig().session.also { it.stop(stamp(10)) }
        assertEquals(DatasetQualityStatus.NO_DATA, session.qualityReport(stamp(10)).status)
        val state = ui(session, 10)
        assertEquals("Sin datos para evaluar", state.status)
        assertEquals("Datos recibidos: 0 envíos", state.received)
        assertEquals("Períodos sin información: No disponible", state.missing)
        assertNotEquals(text.evaluated, state.status)
    }

    @Test fun `only an actual complete report is shown as evaluated and keeps its limit visible`() {
        val state = ui(completed(), 130)
        assertEquals("Datos evaluados", state.status)
        assertTrue(state.explanation.contains("no confirma que estén todos los datos", ignoreCase = true))
        assertEquals("Datos recibidos: 2 envíos", state.received)
        assertEquals("Datos rechazados: 0 envíos", state.rejected)
        assertEquals("Períodos sin información: ninguno entre el primer y el último dato", state.missing)
        assertTrue(state.nextStep.contains("no habilita operar ni entrenar"))
    }

    @Test fun `rejected evidence is explained and counted`() {
        val session = rig().session
        session.feed(minuteBar(0), 60); session.feed("{", 70); session.stop(stamp(80))
        val state = ui(session, 80)
        assertEquals("Se detectaron problemas", state.status)
        assertEquals("Algunos datos no se pudieron validar o guardar.", state.explanation)
        assertEquals("Datos recibidos: 2 envíos", state.received); assertEquals("Datos rechazados: 1 envío", state.rejected)
    }

    @Test fun `missing minutes and symbols without data are shown as incomplete`() {
        val session = rig(symbols = listOf("SPY", "QQQ")).session
        session.feed(minuteBar(0), 60); session.feed(minuteBar(2), 180); session.stop(stamp(190))
        val state = ui(session, 190)
        assertEquals("Datos incompletos", state.status)
        assertEquals("Faltan datos en algunos períodos o activos.", state.explanation)
        assertEquals("Períodos sin información: 1 (1 minuto en total); 1 activo sin datos", state.missing)
    }

    @Test fun `open session and pending input explain why data is incomplete`() {
        val session = rig().session
        session.feed(minuteBar(0), 60)
        assertEquals("La recopilación todavía no terminó.", ui(session, 60).explanation)
        session.offer(input(minuteBar(1), 120))
        assertEquals("Hay datos recibidos que todavía no se revisaron.", ui(session, 120).explanation)
    }

    @Test fun `connection overflow and failure problems have distinct plain explanations`() {
        val connection = rig().session
        connection.feed(minuteBar(0), 60); connection.connectionLost(stamp(70))
        assertEquals("Hubo cortes o errores de conexión; pueden faltar datos.", ui(connection, 70).explanation)
        val overflow = rig(CollectorLimits(maxQueuedFrames = 1)).session
        overflow.offer(input(minuteBar(0), 60)); overflow.offer(input(minuteBar(1), 120))
        val overflowState = ui(overflow, 120)
        assertEquals("Llegaron más datos de los que se podían procesar. Además, hay datos que no se guardaron.",
            overflowState.explanation)
        assertEquals("Datos rechazados: 1 envío", overflowState.rejected)
        val failed = rig().session
        failed.feed(minuteBar(0), 60); failed.interrupt(stamp(70))
        assertEquals("La recopilación terminó antes de tiempo por una falla o interrupción.", ui(failed, 70).explanation)
        val clock = rig().session
        clock.feed(minuteBar(0), 100); clock.feed(minuteBar(1), 90, 100)
        assertEquals("La hora de recepción de algunos datos no es consistente.", ui(clock, 120).explanation)
    }

    @Test fun `data refused because availability went backwards is shown as a problem and as not stored`() {
        val session = rig().session
        session.feed(minuteBar(0), 200); session.feed(minuteBar(1), 130); session.stop(stamp(210))
        val state = ui(session, 210)
        assertEquals("Se detectaron problemas", state.status)
        assertEquals("La hora de recepción de algunos datos no es consistente. Además, hay datos que no se guardaron.",
            state.explanation)
        assertEquals("Datos rechazados: 1 envío", state.rejected)
    }

    /** 3.a.6-R1, audit finding B1: the wording of the reproduced ten minute clock lead. */
    @Test fun `refusals after a corrected clock are never presented as evaluated data`() {
        val session = rig().session
        session.feed(minuteBar(0), 60); session.feed(minuteBar(1), 720)
        for (minute in 2L..5L) session.feed(minuteBar(minute), (minute + 1) * 60)
        session.stop(stamp(400))
        val current = VelaDataQualityPresentation.from(session.currentQualityReport())
        assertEquals("Se detectaron problemas", current.status)
        assertEquals("La hora de recepción de algunos datos no es consistente. Además, hay datos que no se guardaron.",
            current.explanation)
        assertEquals("Datos recibidos: 6 envíos", current.received)
        assertEquals("Datos rechazados: 4 envíos", current.rejected)
        // Between the corrected clock and the lead no count can be given, and none is invented.
        for (cutoff in listOf(180L, 400L, 719L)) {
            val state = ui(session, cutoff)
            assertEquals("Se detectaron problemas", state.status, "at $cutoff")
            assertEquals(text.timesInconsistent, state.explanation)
            for (line in listOf(state.received, state.rejected, state.missing)) {
                assertTrue(line.endsWith(": No disponible"), line)
            }
            assertTrue(state.nextStep.startsWith("Próximo paso seguro: no te bases"))
        }
        assertEquals("Datos rechazados: 4 envíos", ui(session, 720).rejected)
        for (cutoff in 0L..800L) assertNotEquals(text.evaluated, ui(session, cutoff).status, "at $cutoff")
    }

    @Test fun `a far future claim on input never stored is not presented as empty or healthy`() {
        val session = rig().session
        session.feed("{", received = 3, available = 4_102_444_800L)
        for (state in listOf(ui(session, 100), VelaDataQualityPresentation.from(session.currentQualityReport()))) {
            assertEquals("Se detectaron problemas", state.status)
            assertFalse(state.rejected.contains("0 envíos"), state.rejected)
        }
    }

    @Test fun `a report for a boundary of another session says nothing was evaluated`() {
        val first = rig().session.also { it.feed(minuteBar(0), 60) }
        val second = rig().session
        val state = VelaDataQualityPresentation.from(second.currentQualityReport(first.observationBoundary()))
        assertEquals("Calidad todavía no evaluada", state.status)
        assertEquals(text.noReport, state.explanation)
        for (line in listOf(state.received, state.rejected, state.missing)) assertTrue(line.endsWith(": No disponible"), line)
    }

    @Test fun `an evaluation before the session started has no counts and says why`() {
        val store = MarketDatasetStore.open(JdbcMarketConnection(temp.resolve("before.db")), DatasetId("ux02-before"))
        opened += store
        val session = OfflineMarketCollector(StoreBackedEvidenceWriter(store, iexConfig)).active(at = 100)
        session.feed(minuteBar(0), 160); session.stop(stamp(170))
        val state = ui(session, 99)
        assertEquals("Calidad todavía no evaluada", state.status)
        assertEquals("La evaluación es anterior al inicio de la recopilación.", state.explanation)
        for (line in listOf(state.received, state.rejected, state.missing)) assertTrue(line.endsWith(": No disponible"), line)
        assertFalse(listOf(state.received, state.rejected, state.missing).any { line -> line.any { it.isDigit() } })
        // A known empty session still shows its real zeros.
        assertEquals("Datos recibidos: 0 envíos", ui(session, 100).received)
    }

    @Test fun `unconfirmed storage shows unavailable instead of a rejected count`() {
        val rig = rig()
        rig.session.feed(minuteBar(0), 60); rig.store.close(); rig.session.feed(minuteBar(1), 120)
        val state = ui(rig.session, 120)
        assertEquals("No se pudo confirmar el guardado", state.status)
        assertEquals("La recolección requiere revisión.", state.explanation)
        assertEquals("Próximo paso seguro: no uses estos datos hasta revisar qué quedó guardado.", state.nextStep)
        assertEquals("Datos rechazados: No disponible", state.rejected)
        assertEquals("Períodos sin información: No disponible", state.missing)
        assertEquals("Datos recibidos: 2 envíos", state.received)
    }

    /** 3.a.6-R2: the typed unknown outcome, the blocked states it leaves behind and their wording. */
    private fun assertNeedsReview(state: DataQualityUiState, context: String) {
        assertEquals("No se pudo confirmar el guardado", state.status, context)
        assertEquals("La recolección requiere revisión.", state.explanation, context)
        assertEquals("Próximo paso seguro: no uses estos datos hasta revisar qué quedó guardado.", state.nextStep, context)
        assertEquals("Datos rechazados: No disponible", state.rejected, context)
        assertEquals("Períodos sin información: No disponible", state.missing, context)
    }

    private fun faulting(name: String): Triple<FaultingMarketConnection, ValidatedEvidenceWriter, MarketDatasetStore> {
        val sql = FaultingMarketConnection(JdbcMarketConnection(temp.resolve("$name.db")))
        val store = MarketDatasetStore.open(sql, DatasetId("3a6-r2-ux")).also { opened += it }
        return Triple(sql, StoreBackedEvidenceWriter(store, iexConfig), store)
    }

    @Test fun `a write whose acknowledgement was lost is never shown as healthy, empty or refused`() {
        val (sql, writer, _) = faulting("lost-ack")
        val session = OfflineMarketCollector(writer).active()
        session.feed(minuteBar(0), 60)
        sql.loseAcknowledgement = true
        session.feed(minuteBar(1), 120)
        assertNeedsReview(ui(session, 120), "historical")
        val current = VelaDataQualityPresentation.from(session.currentQualityReport())
        assertNeedsReview(current, "current")
        assertEquals("Datos recibidos: 2 envíos", current.received)
    }

    @Test fun `a session that meets a blocked writer or ends while it is blocked says it requires review`() {
        for (meets in listOf(true, false)) {
            val (sql, writer, _) = faulting("blocked-$meets")
            val first = OfflineMarketCollector(writer).active(request("S1"))
            val second = OfflineMarketCollector(writer).active(request("S2"))
            second.feed(minuteBar(0), 60)
            sql.loseAcknowledgement = true
            first.feed(minuteBar(1), 120)
            val before = sql.contents()
            if (meets) second.feed(minuteBar(2), 180) else second.stop(stamp(180))
            assertEquals(before, sql.contents(), "meets=$meets")
            assertNeedsReview(VelaDataQualityPresentation.from(second.currentQualityReport()), "meets=$meets")
        }
    }

    @Test fun `a session that ended before the block keeps what it reported`() {
        val (sql, writer, _) = faulting("ended-before")
        val first = OfflineMarketCollector(writer).active(request("S1"))
        first.feed(minuteBar(0), 60); first.stop(stamp(70))
        val captured = VelaDataQualityPresentation.from(first.currentQualityReport())
        val second = OfflineMarketCollector(writer).active(request("S2"), 100)
        sql.loseAcknowledgement = true
        second.feed(minuteBar(1), 120)
        assertEquals(captured, VelaDataQualityPresentation.from(first.currentQualityReport()))
        assertEquals("Datos evaluados", captured.status)
    }

    @Test fun `unknown input counts are never displayed as zero`() {
        val session = rig(CollectorLimits(maxRecordedEvents = 1)).session
        session.feed(minuteBar(0), 60); session.offer(input(minuteBar(1), 120))
        val state = ui(session, 120)
        for (line in listOf(state.received, state.rejected, state.missing)) {
            assertTrue(line.endsWith(": No disponible"), line)
        }
        assertEquals("Se detectaron problemas", state.status)
    }

    @Test fun `mapping a real report is deterministic and covers every status`() {
        val report = completed().qualityReport(stamp(130))
        assertEquals(VelaDataQualityPresentation.from(report), VelaDataQualityPresentation.from(report.copy()))
        val titles = DatasetQualityStatus.values().associateWith { VelaDataQualityPresentation.from(report.copy(status = it)).status }
        assertEquals(mapOf(DatasetQualityStatus.UNKNOWN to "Calidad todavía no evaluada",
            DatasetQualityStatus.NO_DATA to "Sin datos para evaluar", DatasetQualityStatus.PARTIAL to "Datos incompletos",
            DatasetQualityStatus.DEGRADED to "Se detectaron problemas",
            DatasetQualityStatus.COMPLETE_WITHIN_OBSERVED_SCOPE to "Datos evaluados"), titles)
    }

    @Test fun `expand and collapse change only the visible details and their spoken state`() {
        val state = ui(completed(), 130)
        val collapsed = VelaDataQualityPresentation.panel(state, expanded = false)
        assertEquals("Ver detalles", collapsed.toggleLabel); assertEquals("Detalles ocultos", collapsed.toggleState)
        assertTrue(collapsed.details.isEmpty())
        assertEquals(state.status, collapsed.status); assertEquals(state.explanation, collapsed.explanation)
        val expanded = VelaDataQualityPresentation.panel(state, expanded = true)
        assertEquals("Ocultar detalles", expanded.toggleLabel); assertEquals("Detalles visibles", expanded.toggleState)
        assertEquals(listOf(state.received, state.rejected, state.missing, state.nextStep), expanded.details)
        assertEquals(state.status, expanded.status)
    }

    @Test fun `section wires one standard disclosure button with state semantics and free wrapping`() {
        val section = source("VelaDataQualitySection")
        for (required in listOf("var expanded by rememberSaveable { mutableStateOf(false) }",
            "VelaDataQualityPresentation.panel(state, expanded)", "TextButton(onClick = { expanded = !expanded }",
            "stateDescription = panel.toggleState", "Text(panel.toggleLabel)", "panel.details.forEach", "heading()")) {
            assertTrue(section.contains(required), required)
        }
        assertEquals(1, Regex("onClick").findAll(section).count())
        assertFalse(Regex("(?<!Text)Button\\(|Switch\\(|\\.width\\(|\\.height\\(|maxLines\\s*=|TextOverflow|horizontalScroll|Color\\(")
            .containsMatchIn(section))
    }

    @Test fun `Home shows the unavailable state and never a demonstration report`() {
        assertTrue(source("VelaStatusOverviewCard").contains("VelaDataQualitySection(VelaDataQualityPresentation.from(null))"))
        val ui = File(app, "src/main/kotlin/com/vela/android/lab/ui").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(ui.none { it.readText().contains("DatasetQualityReport(") })
        assertEquals(1, ui.sumOf { Regex("VelaDataQualitySection\\(VelaDataQualityPresentation").findAll(it.readText()).count() })
    }

    @Test fun `rendering the card cannot collect open a database or act with a broker`() {
        for (name in listOf("VelaStatusOverviewCard", "VelaStatusOverviewContent", "VelaDataQualityPresentation",
            "VelaDataQualitySection")) {
            assertFalse(Regex("OfflineMarketCollector|CollectorSession|EvidenceWriter|MarketDatasetStore|" +
                "AndroidMarketDatasetDatabase|openDatabase|LaunchedEffect|DisposableEffect|SideEffect|ViewModel|collectAsState|" +
                "LocalContext|data\\.paper|data\\.market|startStream|submitOnce|okhttp|\\.start\\(|\\.offer\\(|qualityReport\\(")
                .containsMatchIn(source(name)), name)
        }
    }

    @Test fun `plain Spanish wording avoids internal storage vocabulary`() {
        val wording = source("VelaStatusOverviewContent").substringAfter("object Quality")
            .lines().filter { it.contains("const val") }.joinToString(" ") { it.substringAfter('"').substringBeforeLast('"') }
        assertTrue(wording.contains("Calidad de los datos") && wording.contains("Ver detalles"))
        assertFalse(Regex("(?i)sqlite|ohlc|high.?water|canon|secuencia|ingest|dataset|payload|rentab|garantiz").containsMatchIn(wording))
    }
}
