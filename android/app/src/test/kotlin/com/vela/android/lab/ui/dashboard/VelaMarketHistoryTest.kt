package com.vela.android.lab.ui.dashboard

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.ui.navigation.VelaDestination
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * Host-only state and source tests: not a Compose render, device interaction or screen reader run. Outcomes come from
 * the real read-only repository over disposable JDBC databases.
 */
class VelaMarketHistoryTest {
    @TempDir lateinit var temp: Path
    private val app = listOf(File("."), File("app"), File("android/app")).first { File(it, "src/main/kotlin").isDirectory }
    private fun source(name: String) = File(app, "src/main/kotlin/com/vela/android/lab/ui/dashboard/$name.kt").readText()
    private val text = VelaMarketHistoryContent
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String = "ux03") = HistoryRig(temp, name).also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private val open = Instant.parse("2026-01-05T14:30:00Z").epochSecond
    private val day = MarketHistoryPeriod(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 5))

    private fun HistoryRig.minute(offset: Long, close: String = "2", config: DatasetAdapterConfig = iexConfig) = write(
        bar("b", close, time = Instant.ofEpochSecond(open + offset * 60).toString()), open + (offset + 1) * 60, config = config)

    private fun HistoryRig.ask(period: MarketHistoryPeriod = day, source: MarketSourceIdentity = iexConfig.source,
        limits: HistoryLimits = HistoryLimits()) = MarketHistorySummaries.query(repository(limits), source, period,
        stamp(open + 100_000), QualityPolicyVersion(2))

    private fun model(outcome: MarketHistoryOutcome?, connected: Boolean = true, from: String = "2026-01-05",
        to: String = "2026-01-05") = VelaMarketHistoryPresentation.model(from, to, outcome, connected)

    private fun VelaMarketHistoryModel.everything() = (listOf(status, explanation, firstAvailable, lastAvailable,
        availableRange, dateProblem, disabledReason) + details).filterNotNull()

    @Test fun `without a reader the app says so, shows no data and keeps the query disabled`() {
        for ((from, to) in listOf("" to "", "2026-01-05" to "2026-01-06")) {
            val state = VelaMarketHistoryPresentation.model(from, to, null, readerConnected = false)
            assertEquals("Historial no evaluado", state.status)
            assertEquals(text.noReader, state.explanation)
            assertEquals("Primer dato disponible: No disponible", state.firstAvailable)
            assertEquals("Último dato disponible: No disponible", state.lastAvailable)
            assertEquals("Período histórico: No disponible", state.availableRange)
            assertFalse(state.queryEnabled); assertEquals(text.disabledNoReader, state.disabledReason)
            assertTrue(state.details.isEmpty()); assertNull(state.dateProblem)
            assertFalse(state.everything().any { line -> line.any { it.isDigit() } }, state.everything().toString())
        }
        // An outcome cannot be shown as a result of a reader that does not exist.
        val rig = rig(); rig.minute(0)
        val forced = model(rig.ask(), connected = false)
        assertEquals("Período histórico: No disponible", forced.availableRange); assertTrue(forced.details.isEmpty())
    }

    @ParameterizedTest
    @CsvSource(
        "'',2026-01-05,MISSING_START", "2026-01-05,'',MISSING_END", "2026-1-5,2026-01-06,INVALID_START",
        "2026-01-05,06/01/2026,INVALID_END", "2026-02-30,2026-03-01,INVALID_START", "2025-12-31,2025-02-29,INVALID_END",
        "1999-12-31,2000-01-02,OUT_OF_BOUNDS", "2099-12-31,2100-01-01,OUT_OF_BOUNDS",
        "2026-01-06,2026-01-05,START_AFTER_END", "2025-01-01,2026-01-02,TOO_LONG",
    )
    fun `invalid ranges are explained and cannot be queried`(from: String, to: String, problem: MarketHistoryDateProblem) {
        assertEquals(MarketHistoryDates.Invalid(problem), MarketHistoryDates.parse(from, to))
        val state = model(null, from = from, to = to)
        assertFalse(state.queryEnabled); assertEquals(text.disabledDates, state.disabledReason)
        assertNotNull(state.dateProblem); assertTrue(state.startInvalid || state.endInvalid)
    }

    @Test fun `each date problem has its own plain message and nothing is flagged before typing`() {
        val messages = MarketHistoryDateProblem.values().map { problem ->
            val (from, to) = when (problem) {
                MarketHistoryDateProblem.MISSING_START -> "" to "2026-01-01"
                MarketHistoryDateProblem.MISSING_END -> "2026-01-01" to ""
                MarketHistoryDateProblem.INVALID_START -> "x" to "2026-01-01"
                MarketHistoryDateProblem.INVALID_END -> "2026-01-01" to "x"
                MarketHistoryDateProblem.OUT_OF_BOUNDS -> "1990-01-01" to "1990-01-01"
                MarketHistoryDateProblem.START_AFTER_END -> "2026-01-02" to "2026-01-01"
                MarketHistoryDateProblem.TOO_LONG -> "2024-01-01" to "2025-01-01"
            }
            model(null, from = from, to = to).dateProblem!!
        }
        assertEquals(messages.size, messages.distinct().size)
        val untouched = model(null, from = "", to = "")
        assertNull(untouched.dateProblem); assertFalse(untouched.startInvalid); assertFalse(untouched.endInvalid)
    }

    @Test fun `a valid range enables the query and its limits are inclusive`() {
        for ((from, to) in listOf("2026-01-05" to "2026-01-05", "2024-01-01" to "2024-12-31", "2000-01-01" to "2000-01-01",
            "2099-12-31" to "2099-12-31")) {
            val state = model(null, from = from, to = to)
            assertTrue(state.queryEnabled, "$from $to"); assertNull(state.disabledReason); assertNull(state.dateProblem)
            assertEquals("Historial no evaluado", state.status); assertEquals(text.ready, state.explanation)
        }
    }

    @Test fun `dates are UTC days whatever the device time zone is`() {
        val original = TimeZone.getDefault()
        try {
            val results = listOf("UTC", "America/Argentina/Buenos_Aires", "Pacific/Kiritimati").map { zone ->
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                val rig = rig("zone-${zone.substringAfterLast('/')}"); rig.minute(0)
                day.eventTimeRange to model(rig.ask()).firstAvailable
            }
            assertEquals(1, results.distinct().size)
            assertEquals(MarketTimeRange(stamp(Instant.parse("2026-01-05T00:00:00Z").epochSecond),
                stamp(Instant.parse("2026-01-06T00:00:00Z").epochSecond)), results.first().first)
            assertEquals("Primer dato disponible: 2026-01-05 14:30 UTC", results.first().second)
        } finally { TimeZone.setDefault(original) }
    }

    @Test fun `data available shows only what was observed and grants nothing`() {
        val rig = rig(); rig.minute(0); rig.minute(1); rig.minute(2)
        val state = model(rig.ask())
        assertEquals("Historial consultado", state.status); assertEquals(text.noGaps, state.explanation)
        assertEquals("Primer dato disponible: 2026-01-05 14:30 UTC", state.firstAvailable)
        assertEquals("Último dato disponible: 2026-01-05 14:32 UTC", state.lastAvailable)
        assertEquals("Período histórico: desde 2026-01-05 14:30 UTC hasta 2026-01-05 14:32 UTC", state.availableRange)
        assertEquals(listOf("Período consultado: 2026-01-05 a 2026-01-05 (UTC)", "Registros de un minuto observados: 3",
            "Información faltante: ninguna entre el primer y el último registro",
            "Revisión de consistencia: sin inconsistencias en lo consultado", text.assessed, text.noPermission), state.details)
    }

    @Test fun `partial coverage is incomplete without inventing a market closure`() {
        val rig = rig(); rig.minute(0); rig.minute(3); rig.minute(5)
        val state = model(rig.ask())
        assertEquals("Información incompleta", state.status)
        assertTrue(state.explanation.contains("no sabe si el mercado estaba cerrado"))
        assertTrue("Información faltante: 2 períodos sin datos (3 minutos)" in state.details, state.details.toString())
        assertTrue("Registros de un minuto observados: 3" in state.details)
    }

    @Test fun `an empty period and an empty dataset are no data, not healthy history`() {
        val empty = model(rig("empty").ask())
        assertEquals("Sin datos disponibles", empty.status); assertEquals("Período histórico: No disponible", empty.availableRange)
        assertTrue("Registros de un minuto observados: 0" in empty.details)
        assertTrue("Información faltante: No disponible" in empty.details)
        assertTrue("Revisión de consistencia: No disponible" in empty.details)
        val rig = rig("other-day"); rig.minute(0)
        val other = model(rig.ask(MarketHistoryPeriod(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 1))))
        assertEquals("Sin datos disponibles", other.status)
        assertEquals("Primer dato disponible: 2026-01-05 14:30 UTC", other.firstAvailable)
    }

    @Test fun `inconsistent storage is reported and its counts stay unknown`() {
        val rig = rig()
        val time = Instant.ofEpochSecond(open).toString()
        legacyDeferredWrite(rig.store, emptyList(), listOf(event(bar("u", "3", time = time), receipt(0, open + 120))),
            stamp(open + 60))
        val state = model(rig.ask())
        assertEquals("Se detectaron inconsistencias", state.status)
        for (line in listOf("Registros de un minuto observados: No disponible", "Información faltante: No disponible",
            "Revisión de consistencia: se detectaron inconsistencias")) assertTrue(line in state.details, line)
        assertFalse(state.details.any { it.startsWith("Registros") && it.any(Char::isDigit) })
    }

    @Test fun `a failed or oversized query is not evaluated and counts nothing`() {
        val rig = rig(); rig.minute(0); rig.minute(1)
        val tooLarge = model(rig.ask(limits = HistoryLimits(maxSnapshotReceipts = 1)))
        assertEquals("Historial no evaluado", tooLarge.status); assertEquals(text.tooLarge, tooLarge.explanation)
        val reader = rig.open(); val repository = MarketHistoryRepository(reader); reader.close()
        val failed = model(MarketHistorySummaries.query(repository, iexConfig.source, day, stamp(open + 1_000),
            QualityPolicyVersion(2)))
        assertEquals("Historial no evaluado", failed.status); assertEquals(text.failed, failed.explanation)
        for (state in listOf(tooLarge, failed)) {
            assertTrue("Registros de un minuto observados: No disponible" in state.details)
            assertTrue("Información faltante: No disponible" in state.details)
        }
    }

    @Test fun `test data is explicitly excluded from real market learning`() {
        val rig = rig(); rig.minute(0, config = testConfig)
        val state = model(rig.ask(source = testConfig.source))
        assertTrue(text.excludedSource in state.details)
        assertFalse(state.everything().any { Regex("(?i)apto para|listo para entrenar|rentab|garantiz").containsMatchIn(it) })
    }

    @Test fun `the same snapshot always presents the same history`() {
        val rig = rig(); rig.minute(0); rig.minute(2)
        val repository = rig.repository()
        val request = SnapshotRequest(setOf(iexConfig.source), null, day.eventTimeRange, stamp(open + 100_000),
            QualityPolicyVersion(2), DatasetSchemaVersion(1), ParserVersion(1), CanonicalizationVersion(1))
        val captured = repository.capture(request).value()
        val first = model(MarketHistorySummaries.summarize(captured, day, null))
        rig.minute(1); rig.minute(3)
        val later = model(MarketHistorySummaries.summarize(repository.load(captured.snapshot).value(), day, null))
        assertEquals(first, later); assertEquals("Información incompleta", later.status)
        assertEquals("Historial consultado", model(rig.ask()).status)
    }

    @Test fun `a shown result keeps its own period while new dates are typed`() {
        val rig = rig(); rig.minute(0)
        val state = model(rig.ask(), from = "2026-03-01", to = "2026-03-02")
        assertEquals("Período consultado: 2026-01-05 a 2026-01-05 (UTC)", state.details.first())
    }

    @Test fun `section has the requested content, labelled fields and one explicit action`() {
        assertEquals("Historial de mercado", text.title)
        assertEquals("Consultá la información que VELA tiene almacenada.", text.description)
        assertEquals(listOf("Primer dato disponible", "Último dato disponible", "Período histórico", "Desde", "Hasta",
            "Consultar historial"), listOf(text.firstLabel, text.lastLabel, text.rangeLabel, text.fromLabel, text.toLabel,
            text.action))
        val section = source("VelaMarketHistorySection")
        for (required in listOf("heading()", "label = { Text(VelaMarketHistoryContent.fromLabel) }",
            "label = { Text(VelaMarketHistoryContent.toLabel) }", "supportingText", "isError = model.startInvalid",
            "isError = model.endInvalid", "onClick = { onQuery?.invoke(from, to) }",
            "enabled = model.queryEnabled && onQuery != null", "Text(VelaMarketHistoryContent.action)",
            "rememberSaveable", "model.details.forEach", "model.disabledReason?.let")) {
            assertTrue(section.contains(required), required)
        }
        assertEquals(1, Regex("onClick").findAll(section).count())
        // Narrow screens: one vertical column, full width controls and free wrapping.
        assertTrue(section.contains("Column(")); assertTrue(section.contains("fillMaxWidth()"))
        assertFalse(Regex("Row\\(|\\.width\\(|\\.height\\(|maxLines\\s*=|TextOverflow|horizontalScroll").containsMatchIn(section))
    }

    @Test fun `Market gains one unwired section that opens collects and trades nothing`() {
        val sections = source("VelaDashboardSections")
        val market = sections.substringAfter("private fun MarketSection(").substringBefore("private fun PaperSection(")
        assertEquals(1, Regex("VelaMarketHistorySection\\(").findAll(sections).count())
        assertTrue(market.contains("VelaMarketHistoryPresentation.model(from, to, outcome = null, readerConnected = false)"))
        assertTrue(market.contains("onQuery = null"))
        assertFalse(sections.contains("core.marketdataset"))
        for (name in listOf("VelaMarketHistorySection", "VelaMarketHistoryPresentation")) {
            val code = source(name)
            assertFalse(Regex("MarketDatasetReader|MarketHistoryRepository|MarketHistorySummaries|MarketDatasetStore|" +
                "AndroidMarketDatasetDatabase|openDatabase|SQLite|OfflineMarketCollector|EvidenceWriter|LaunchedEffect|" +
                "DisposableEffect|SideEffect|ViewModel|collectAsState|LocalContext|data\\.paper|data\\.market|startStream|" +
                "submitOnce|okhttp|\\.start\\(|\\.offer\\(|currentTimeMillis|LocalDate\\.now|ZoneId|systemDefault")
                .containsMatchIn(code), name)
        }
        assertEquals(5, VelaDestination.primaryDestinations.size)
    }
}
