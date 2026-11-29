package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.6-R2, audit finding B5, as a seeded invariant over disposable databases: once a write of a writer has an unknown
 * or unrequested outcome, the stored content never changes again through that writer, whatever is tried: more
 * deliveries, new sessions, new collectors over the same writer or direct calls, with any claimed time.
 */
class UnconfirmedPersistenceRandomizedTest {
    @TempDir lateinit var temp: Path

    private class Tally {
        var deliveries = 0; var commits = 0; var confirmedRefusals = 0; var regressions = 0; var terminations = 0
        var uncertain = 0; var lostAcknowledgements = 0; var unreadable = 0; var unverified = 0; var restarts = 0
        var directCalls = 0
        var refusedContinuations = 0; var violations = 0
        override fun toString() = "deliveries=$deliveries commits=$commits confirmedRefusals=$confirmedRefusals " +
            "clockRegressions=$regressions terminations=$terminations uncertain=$uncertain " +
            "(lostAck=$lostAcknowledgements unreadable=$unreadable unverifiedRefusal=$unverified) restartAttempts=$restarts " +
            "directCalls=$directCalls " +
            "refusedContinuations=$refusedContinuations violations=$violations"
    }

    /**
     * The collector's own latch, against a writer that does not block itself: whatever it answers afterwards, the
     * collector that met an unknown or unrequested outcome asks it to write nothing more.
     */
    @Test fun `no seeded sequence lets a collector write again after its barrier when its writer forgets`() {
        var raised = 0; var refusedStarts = 0; var refusedDeliveries = 0; var commits = 0
        val kinds = mutableMapOf<String, Int>()
        for (seed in 0 until 120) {
            val random = Random(63_000 + seed)
            val writer = FakeEvidenceWriter()
            val collector = OfflineMarketCollector(writer)
            var number = 0
            var session = collector.active(request("S${number++}"))
            var frozen: Int? = null
            for (step in 0 until 60) {
                val context = "seed=$seed step=$step"
                writer.rejection = null; writer.failWrite = false; writer.acknowledgementShift = 0; writer.stateChange = null
                if (random.nextInt(6) == 0) {
                    if (!session.state.terminal && random.nextBoolean()) session.stop(stamp(step.toLong()))
                    val start = collector.start(request("S${number++}"), stamp(step.toLong()))
                    if (start is CollectorStart.Started) {
                        assertNull(frozen, "a session started after the barrier: $context")
                        session = start.session; session.activate(stamp(step.toLong()))
                    } else if (frozen != null) {
                        assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED), start, context)
                        refusedStarts++
                    }
                } else {
                    val kind = when (random.nextInt(20)) {
                        0 -> "unconfirmed".also { writer.rejection = EvidenceRejection.PERSISTENCE_UNCONFIRMED }
                        1 -> "exception".also { writer.failWrite = true }
                        2 -> "mismatch".also { writer.acknowledgementShift = 1 }
                        3 -> "change".also { writer.stateChange = EvidenceWriteResult.StateChanged(1, 0) }
                        4 -> "blocked".also { writer.rejection = EvidenceRejection.RECONCILIATION_PENDING }
                        5 -> "refused".also { writer.rejection = EvidenceRejection.INVALID_INPUT }
                        else -> "commit"
                    }
                    session.offer(input("market", random.nextLong(1, 1_000)))
                    val result = session.processNext()
                    if (frozen != null) {
                        assertNull(result, context); refusedDeliveries++
                    } else if (result?.disposition == CollectorFrameDisposition.COMMITTED) commits++
                    // A delivery refused for its earlier availability never reaches the writer.
                    val reached = result != null && result.reason != QualityReason.AVAILABILITY_CLOCK_REGRESSION
                    if (frozen == null && reached && kind != "commit" && kind != "refused") {
                        assertNotNull(collector.reconciliationBarrier, "$context $kind")
                        assertTrue(session.state.terminal, context)
                        frozen = writer.writes.size; raised++; kinds.merge(kind, 1, Int::plus)
                    }
                }
                frozen?.let { assertEquals(it, writer.writes.size, "a write was asked after the barrier: $context") }
            }
        }
        println("R2_COLLECTOR_LATCH_RANDOM runs=120 raised=$raised kinds=${kinds.toSortedMap()} commits=$commits " +
            "refusedStarts=$refusedStarts refusedDeliveries=$refusedDeliveries")
        assertTrue(raised > 80 && kinds.size == 5 && commits > 100, "$raised $kinds $commits")
        assertTrue(refusedStarts > 200 && refusedDeliveries > 1_000, "$refusedStarts $refusedDeliveries")
    }

    @Test fun `no seeded sequence continues past an unknown outcome`() {
        val tally = Tally()
        var runsWithUncertainty = 0
        for (seed in 0 until 120) {
            val random = Random(62_000 + seed)
            val sql = FaultingMarketConnection(JdbcMarketConnection(temp.resolve("r2-$seed.db")))
            MarketDatasetStore.open(sql, DatasetId("3a6-r2-random")).use { store ->
                val writer = StoreBackedEvidenceWriter(store, iexConfig)
                var collectors = mutableListOf(OfflineMarketCollector(writer))
                var number = 0
                var frozen: Map<String, List<Map<String, String?>>>? = null
                var sessions = mutableListOf(collectors[0].active(request("S${number++}")))
                var newest = 100L
                var step = 0
                /** Storage must equal what the unknown write left; [attempt] counts one continuation that was tried. */
                fun checkFrozen(context: String, attempt: Boolean) {
                    val expected = frozen ?: return
                    if (sql.contents() != expected) { tally.violations++; fail<Unit>("storage changed after the barrier: $context") }
                    if (attempt) tally.refusedContinuations++
                }
                fun assertRefused(collector: OfflineMarketCollector, start: CollectorStart, context: String) {
                    val reason = (start as? CollectorStart.Rejected)?.reason
                    // A collector with a running session answers that first; its next write meets the blocked writer.
                    assertTrue(reason == CollectorStartRejection.RECONCILIATION_REQUIRED ||
                        (reason == CollectorStartRejection.ACTIVE_SESSION && !collector.state.terminal), "$context $start")
                }
                while (step++ < 70) {
                    val context = "seed=$seed step=$step"
                    val available = maxOf(1L, newest + random.nextLong(-40, 50))
                    if (available < newest) tally.regressions++
                    val text = when (random.nextInt(14)) {
                        0 -> "{"
                        1 -> """{"T":"subscription"}"""
                        else -> minuteBar(random.nextLong(0, 6), listOf("2", "2.5", "3")[random.nextInt(3)],
                            if (random.nextInt(3) == 0) "u" else "b")
                    }
                    when (random.nextInt(10)) {
                        // A new session, possibly of a new collector sharing the writer.
                        0 -> {
                            sessions.lastOrNull { !it.state.terminal }?.takeIf { random.nextBoolean() }?.let {
                                it.stop(stamp(newest)); tally.terminations++
                            }
                            val collector = if (random.nextInt(4) == 0 && collectors.size < 6) {
                                OfflineMarketCollector(writer).also { collectors.add(it) }
                            } else collectors[random.nextInt(collectors.size)]
                            val blocked = frozen != null
                            if (blocked) tally.restarts++
                            val start = collector.start(request("S${number++}"), stamp(newest))
                            if (start is CollectorStart.Started) {
                                assertNull(frozen, "a session started after the barrier: $context")
                                start.session.activate(stamp(newest)); sessions.add(start.session)
                            } else if (blocked) assertRefused(collector, start, context)
                            checkFrozen(context, blocked)
                        }
                        1 -> {
                            if (frozen != null) {
                                tally.directCalls++
                                val result = writer.write(IngestSessionId("D${number++}"), IngestSequence(0), 0, text,
                                    stamp(available + 10_000), stamp(available + 10_000))
                                assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.RECONCILIATION_PENDING), result, context)
                                checkFrozen(context, true)
                            }
                        }
                        else -> {
                            val active = sessions.filter { !it.state.terminal }
                            if (active.isEmpty()) continue
                            val session = active[random.nextInt(active.size)]
                            val blocked = frozen != null
                            val before = sql.contents()
                            if (session.offer(input(text, available)).status != CollectorOfferStatus.QUEUED) continue
                            var fault = ""
                            if (!blocked) when (random.nextInt(24)) {
                                0 -> { sql.loseAcknowledgement = true; fault = "lost" }
                                1 -> { sql.loseAcknowledgement = true; sql.unreadableAfterLoss = true; fault = "unreadable" }
                                2 -> sql.failAfterReceiptInsert = true
                                // Hits the write itself, or the read that would confirm a refusal made before it: then nothing
                                // proves the refusal and the outcome is unknown.
                                3 -> { sql.failBeforeBegin = true; fault = "unverified" }
                                4 -> { sql.failAfterReceiptInsert = true; sql.unreadableAfterRollback = true; fault = "unreadable" }
                            }
                            val result = session.processNext() ?: continue
                            sql.loseAcknowledgement = false; sql.unreadableAfterLoss = false; sql.unreadable = false
                            sql.failAfterReceiptInsert = false; sql.failBeforeBegin = false; sql.unreadableAfterRollback = false
                            tally.deliveries++
                            newest = maxOf(newest, available)
                            val after = sql.contents()
                            when (result.disposition) {
                                CollectorFrameDisposition.COMMITTED -> {
                                    assertNull(frozen, "committed after the barrier: $context")
                                    assertNotEquals(before, after, context); tally.commits++
                                }
                                CollectorFrameDisposition.UNCONFIRMED -> {
                                    assertNull(frozen, "a second unknown outcome means storage was asked to change: $context")
                                    assertNotNull(session.reconciliationBarrier, context)
                                    assertTrue(fault.isNotEmpty(), "unknown without an injected unknown: $context ${result.reason}")
                                    if (fault == "unverified") {
                                        assertEquals(before, after, "a write failed before it began: $context"); tally.unverified++
                                    }
                                    frozen = after; tally.uncertain++
                                    if (fault == "lost") tally.lostAcknowledgements++
                                    if (fault == "unreadable") tally.unreadable++
                                }
                                else -> {
                                    // A confirmed refusal or a control frame wrote nothing.
                                    assertEquals(before, after, "$context ${result.reason}"); tally.confirmedRefusals++
                                }
                            }
                            if (session.state.terminal) tally.terminations++
                            checkFrozen(context, blocked)
                        }
                    }
                }
                if (frozen != null) {
                    runsWithUncertainty++
                    // Every still running session meets the blocked writer; then every collector refuses to start.
                    for (session in sessions.filter { !it.state.terminal }) {
                        session.offer(input(minuteBar(9), newest + 20_000)); session.drain()
                        assertEquals(CollectorState.FAILED, session.state, "seed=$seed")
                        checkFrozen("seed=$seed end", true)
                    }
                    for (collector in collectors) {
                        assertEquals(CollectorStart.Rejected(CollectorStartRejection.RECONCILIATION_REQUIRED),
                            collector.start(request("END"), stamp(1_000_000)), "seed=$seed")
                        tally.restarts++
                        checkFrozen("seed=$seed end", true)
                    }
                }
                assertTrue(store.verifyIntegrity().valid, "seed=$seed")
            }
        }
        println("R2_PERSISTENCE_RANDOM runs=120 runsWithUncertainty=$runsWithUncertainty $tally")
        assertTrue(runsWithUncertainty > 80, "$runsWithUncertainty")
        assertTrue(tally.uncertain >= runsWithUncertainty && tally.lostAcknowledgements > 20 && tally.unreadable > 20, "$tally")
        assertTrue(tally.restarts > 200 && tally.directCalls > 100 && tally.refusedContinuations > 1_000, "$tally")
        assertTrue(tally.commits > 200 && tally.confirmedRefusals > 100 && tally.regressions > 100, "$tally")
        assertEquals(0, tally.violations)
    }
}
