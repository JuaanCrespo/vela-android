package com.vela.android.lab.ui.dashboard

import com.vela.android.lab.core.marketdataset.collector.CollectorSessionRequest
import com.vela.android.lab.core.marketdataset.domain.IngestSessionId
import com.vela.android.lab.core.marketdataset.durable.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.readiness.*
import com.vela.android.lab.ui.navigation.VelaDestination
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * UX-04. Host-only state and source tests: not a Compose render, device interaction or screen reader run. Fixture states
 * come from the real durable collector over disposable databases with a fake trusted clock; they are simulations and
 * never production states.
 */
class VelaCollectionReadinessTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig() = DurableRig(temp, "ux04-${number++}").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private val app = listOf(File("."), File("app"), File("android/app")).first { File(it, "src/main/kotlin").isDirectory }
    private fun source(name: String) = File(app, "src/main/kotlin/com/vela/android/lab/ui/dashboard/$name.kt").readText()
    private val text = VelaCollectionReadinessContent

    private fun model(snapshot: CollectionReadinessSnapshot, connected: Boolean = true) =
        VelaCollectionReadinessPresentation.model(snapshot, startConnected = connected, stopConnected = connected)

    private fun VelaCollectionReadinessModel.everything() = (listOf(status, explanation, nextStep, startUnavailableReason,
        stopUnavailableReason) + facts + notes).filterNotNull()

    private fun unknownFacts() = listOf("Última información recibida: No disponible", "Datos almacenados: No disponible",
        "Recuperación tras reinicio: No disponible", "Integridad de los datos: No disponible")

    private fun DurableCollector.simulated(approved: Boolean = true) = readiness(runtimeApproved = approved, simulated = true)

    @Test fun `the application shows an uninitialized collection with nothing known and nothing to press`() {
        val state = VelaCollectionReadinessPresentation.withoutCollector()
        assertEquals("Sin iniciar", state.status)
        assertEquals(unknownFacts(), state.facts)
        assertFalse(state.startEnabled); assertFalse(state.stopEnabled)
        assertEquals(text.notApproved, state.startUnavailableReason)
        assertEquals(text.nothingRunning, state.stopUnavailableReason)
        assertEquals(text.nextWait, state.nextStep)
        assertFalse(text.simulated in state.notes)
        assertFalse(state.everything().any { line -> line.any { it.isDigit() } }, state.everything().toString())
        assertFalse(state.everything().any { Regex("(?i)activa\\b|verificada").containsMatchIn(it) }, state.everything().toString())
    }

    @Test fun `each fact that cannot be established reads No disponible, never zero`() {
        for (dataset in listOf(DatasetReadiness.NOT_INITIALIZED, DatasetReadiness.DATABASE_MISSING,
            DatasetReadiness.UNAVAILABLE, DatasetReadiness.OWNED_ELSEWHERE)) {
            val state = model(CollectionReadiness.assess(CollectionFacts(dataset, clockUsable = true, storedReceipts = 0,
                lastInformationAt = stamp(60), runtimeApproved = true)))
            assertEquals("Sin iniciar", state.status, "$dataset")
            assertEquals(unknownFacts(), state.facts, "$dataset")
            assertFalse(state.startEnabled, "$dataset")
        }
        assertEquals(text.notInitialized, model(CollectionReadiness.assess(CollectionFacts(DatasetReadiness.NOT_INITIALIZED,
            clockUsable = true, runtimeApproved = true))).startUnavailableReason)
        assertEquals(text.databaseMissing, model(CollectionReadiness.assess(CollectionFacts(DatasetReadiness.DATABASE_MISSING,
            clockUsable = true, runtimeApproved = true))).startUnavailableReason)
        assertEquals(text.readinessUnavailable, model(CollectionReadiness.assess(CollectionFacts(DatasetReadiness.UNAVAILABLE,
            clockUsable = true, runtimeApproved = true))).startUnavailableReason)
        // Verified storage whose counts nobody supplied stays unknown.
        val uncounted = model(CollectionReadiness.assess(CollectionFacts(DatasetReadiness.VERIFIED, clockUsable = true,
            runtimeApproved = true)))
        assertEquals("Datos almacenados: No disponible", uncounted.facts[1])
        assertEquals("Integridad de los datos: verificada", uncounted.facts[3])
    }

    @Test fun `unverified and inconsistent storage requires review and shows nothing from it`() {
        for ((dataset, integrity, reason) in listOf(
            Triple(DatasetReadiness.INTEGRITY_UNVERIFIED, "sin verificar", text.notVerified),
            Triple(DatasetReadiness.INTEGRITY_VIOLATION, "se detectaron inconsistencias", text.integrityProblem))) {
            val state = model(CollectionReadiness.assess(CollectionFacts(dataset, clockUsable = true, storedReceipts = 5,
                runtimeApproved = true)))
            assertEquals("La recolección requiere revisión", state.status)
            assertEquals("Integridad de los datos: $integrity", state.facts[3])
            assertEquals("Datos almacenados: No disponible", state.facts[1])
            assertEquals(reason, state.startUnavailableReason)
            assertEquals(text.nextIntegrity, state.nextStep)
            assertFalse(state.startEnabled)
        }
    }

    @Test fun `without trusted time nothing can start`() {
        val rig = rig()
        val dataset = rig.create()
        rig.clock.available = false
        val state = model(rig.collector(dataset).simulated())
        assertEquals("Sin iniciar", state.status)
        assertEquals(text.clockUnavailable, state.startUnavailableReason)
        assertFalse(state.startEnabled)
        assertTrue(text.simulated in state.notes)
    }

    @Test fun `a simulated active collection shows its verified facts and can only be stopped`() {
        val rig = rig()
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        val before = model(collector.simulated())
        assertTrue(before.startEnabled); assertNull(before.startUnavailableReason); assertEquals(text.nextStart, before.nextStep)
        assertEquals("Datos almacenados: 0 registros", before.facts[1], "a verified empty dataset is a known zero")
        assertEquals("Última información recibida: No disponible", before.facts[0])
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        val state = model(collector.simulated())
        assertEquals("Recolección activa", state.status)
        assertEquals(listOf("Última información recibida: 1970-01-01 00:18 UTC", "Datos almacenados: 1 registro",
            "Recuperación tras reinicio: no hace falta", "Integridad de los datos: verificada"), state.facts)
        assertFalse(state.startEnabled); assertTrue(state.stopEnabled)
        assertEquals(text.alreadyRunning, state.startUnavailableReason); assertNull(state.stopUnavailableReason)
        assertEquals(text.nextActive, state.nextStep)
        assertTrue(text.simulated in state.notes && text.noPermission in state.notes)
        // The same facts without a connected control offer nothing to press.
        val unconnected = model(collector.simulated(), connected = false)
        assertFalse(unconnected.stopEnabled); assertEquals(text.noControl, unconnected.stopUnavailableReason)
        collector.stop(stamp(1_100))
        val stopped = model(collector.simulated())
        assertEquals("Recolección detenida", stopped.status)
        assertEquals("Datos almacenados: 1 registro", stopped.facts[1])
        assertTrue(stopped.startEnabled); assertFalse(stopped.stopEnabled)
        assertEquals(text.nextStopped, stopped.nextStep)
    }

    @Test fun `an unapproved runtime never offers a start even when everything else is ready`() {
        val rig = rig()
        val state = model(rig.collector(rig.create()).simulated(approved = false))
        assertFalse(state.startEnabled)
        assertEquals(text.notApproved, state.startUnavailableReason)
    }

    @Test fun `unknown persistence requires review, shows no counts and never offers to continue`() {
        val rig = rig()
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        dataset.probe = { if (it == CrashPoint.AFTER_COMMIT) throw IllegalStateException("injected") }
        collector.store(rig, candle(17), 1_100)
        val state = model(collector.simulated())
        assertEquals("La recolección requiere revisión", state.status)
        assertEquals(text.unknownPersistence, state.startUnavailableReason)
        assertEquals(text.nextUnknown, state.nextStep)
        assertEquals(listOf("Última información recibida: No disponible", "Datos almacenados: No disponible",
            "Recuperación tras reinicio: requiere revisión", "Integridad de los datos: No disponible"), state.facts)
        assertFalse(state.startEnabled); assertFalse(state.stopEnabled)
    }

    @Test fun `an interrupted collection needs recovery and reads verified only after it`() {
        val rig = rig()
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        rig.processDeath()
        val owner = rig.open()
        val next = rig.collector(owner)
        val required = model(next.simulated())
        assertEquals("La recolección requiere revisión", required.status)
        assertEquals("Recuperación tras reinicio: requiere revisión", required.facts[2])
        assertEquals(text.recoveryNeeded, required.startUnavailableReason)
        assertEquals(text.nextRecovery, required.nextStep)
        assertFalse(required.startEnabled)
        next.recover(stamp(1_200))
        val verified = model(next.simulated())
        assertEquals("Sin iniciar", verified.status)
        assertEquals("Recuperación tras reinicio: verificada", verified.facts[2])
        assertEquals("Datos almacenados: 1 registro", verified.facts[1])
        assertTrue(verified.startEnabled)
        assertNull(next.currentSession, "recovery starts nothing")
    }

    @Test fun `a preparing session and a failed one are shown as such`() {
        val preparing = model(CollectionReadiness.assess(CollectionFacts(DatasetReadiness.VERIFIED, SessionReadiness.PREPARING,
            clockUsable = true, runtimeApproved = true, simulated = true)))
        assertEquals("Preparando la recolección", preparing.status)
        assertTrue(preparing.stopEnabled); assertFalse(preparing.startEnabled)
        val failed = model(CollectionReadiness.assess(CollectionFacts(DatasetReadiness.VERIFIED, SessionReadiness.FAILED,
            clockUsable = true, runtimeApproved = true, simulated = true)))
        assertEquals("La recolección requiere revisión", failed.status)
        assertEquals(text.sessionFailed, failed.startUnavailableReason)
        assertEquals(text.nextReview, failed.nextStep)
    }

    @Test fun `every combination of facts maps to an allowed state without claiming what is unknown`() {
        // 3.a.7-R1, N20: a run that is moving or ending has its own state and is never shown as stopped.
        val allowed = setOf(text.notStarted, text.preparing, text.active, text.stopped, text.review, text.rotating,
            text.stopRequested, text.stopping)
        var combinations = 0
        for (dataset in DatasetReadiness.values()) for (session in listOf<SessionReadiness?>(null) + SessionReadiness.values())
            for (clock in listOf(null, false, true)) for (approved in listOf(false, true)) for (count in listOf<Long?>(null, 7)) {
                val snapshot = CollectionReadiness.assess(CollectionFacts(dataset, session, clock, count, null,
                    runtimeApproved = approved))
                val state = model(snapshot)
                assertTrue(state.status in allowed, state.status)
                if (state.startEnabled) assertTrue(dataset == DatasetReadiness.VERIFIED && clock == true && approved, "$snapshot")
                if (state.status == text.active) assertTrue(session == SessionReadiness.ACTIVE && snapshot.blockers.none {
                    it == ReadinessBlocker.UNKNOWN_PERSISTENCE || it == ReadinessBlocker.INTEGRITY_VIOLATION })
                if (count == null) assertEquals("Datos almacenados: No disponible", state.facts[1])
                assertEquals(!state.startEnabled, state.startUnavailableReason != null, "$snapshot")
                assertEquals(!state.stopEnabled, state.stopUnavailableReason != null, "$snapshot")
                combinations++
            }
        assertEquals(10 * 8 * 3 * 2 * 2, combinations)
    }

    @Test fun `wording is Spanish, plain and free of technical detail`() {
        assertEquals("Recolección de datos", text.title)
        assertEquals(listOf("Sin iniciar", "Preparando la recolección", "Recolección activa", "Recolección detenida",
            "La recolección requiere revisión"), listOf(text.notStarted, text.preparing, text.active, text.stopped, text.review))
        assertEquals(listOf("Última información recibida", "Datos almacenados", "Recuperación tras reinicio",
            "Integridad de los datos", "No disponible"), listOf(text.lastLabel, text.storedLabel, text.recoveryLabel,
            text.integrityLabel, text.unavailable))
        assertEquals(listOf("Recolección activa: cambiando de tramo", "Detención solicitada", "Deteniendo la recolección"),
            listOf(text.rotating, text.stopRequested, text.stopping))
        val strings = text::class.java.declaredFields.filter { it.type == String::class.java }
            .map { it.isAccessible = true; it.get(null) as String }
        assertTrue(strings.size > 40, "${strings.size}")
        for (value in strings) {
            assertFalse(Regex("(?i)hash|sql|sha|ledger|generation|nonce|null|error code|[A-Z]{2,}_[A-Z]").containsMatchIn(value), value)
            assertFalse(Regex("(?i)rentab|garantiz|listo para entrenar|apto para").containsMatchIn(value), value)
        }
        assertTrue(strings.filter { it.startsWith("Próximo paso seguro:") }.size >= 8)
    }

    @Test fun `the section is labelled, wraps on narrow screens and acts only through its two buttons`() {
        val section = source("VelaCollectionReadinessSection")
        for (required in listOf("heading()", "stateDescription = it", "onClick = { onStart?.invoke() }",
            "onClick = { onStop?.invoke() }", "enabled = model.startEnabled && onStart != null",
            "enabled = model.stopEnabled && onStop != null", "Text(VelaCollectionReadinessContent.start)",
            "Text(VelaCollectionReadinessContent.stop)", "model.startUnavailableReason?.let", "model.facts.forEach",
            "Column(", "fillMaxWidth()")) {
            assertTrue(section.contains(required), required)
        }
        assertEquals(2, Regex("onClick").findAll(section).count())
        assertFalse(Regex("Row\\(|\\.width\\(|\\.height\\(|maxLines\\s*=|TextOverflow|horizontalScroll|LaunchedEffect|" +
            "DisposableEffect|SideEffect|remember|ViewModel").containsMatchIn(section))
    }

    @Test fun `Market gains one unwired readiness section that starts, opens and collects nothing`() {
        val sections = source("VelaDashboardSections")
        val market = sections.substringAfter("private fun MarketSection(").substringBefore("private fun PaperSection(")
        assertEquals(1, Regex("VelaCollectionReadinessSection\\(").findAll(sections).count())
        assertTrue(market.contains("model = VelaCollectionReadinessPresentation.withoutCollector()"))
        assertTrue(market.contains("onStart = null") && market.contains("onStop = null"))
        assertTrue(market.indexOf("VelaCollectionReadinessSection(") < market.indexOf("VelaMarketHistorySection("))
        assertFalse(sections.contains("core.marketdataset"))
        for (name in listOf("VelaCollectionReadinessSection", "VelaCollectionReadinessPresentation")) {
            val code = source(name)
            assertFalse(Regex("DurableDataset|DurableCollector|MarketDatasetRuntimeFactory|OfflineMarketCollector|" +
                "EvidenceWriter|openDatabase|SQLite|LocalContext|collectAsState|data\\.paper|data\\.market|startStream|" +
                "submitOnce|okhttp|currentTimeMillis|\\.recover\\(|\\.start\\(|\\.offer\\(").containsMatchIn(code), name)
        }
        assertEquals(5, VelaDestination.primaryDestinations.size)
    }
}
