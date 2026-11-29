package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.bar
import com.vela.android.lab.core.marketdataset.ingestion.event
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.6-R1, audit findings B2, B3 and B4: no sweep may end CLEAN after changing datasets, with an invalid session or
 * with a stored group it did not judge. Invalid states are built only here, on disposable databases.
 */
class SweepRemediationTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String, dataset: DatasetId = historyDataset) = HistoryRig(temp, name, dataset).also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun HistoryRig.canonical(at: Long = 60) = MinuteBarCanonicalizer(iexConfig).canonicalize(written, stamp(at)).bars.single()

    /** A valid dataset and an invalid one with identical row counts in every evidence table. */
    private fun twins(): Pair<HistoryRig, HistoryRig> {
        val valid = rig("twin-valid"); valid.original(0); valid.original(1)
        val invalid = rig("twin-invalid"); invalid.original(0, "2", at = 60)
        val original = invalid.canonical()
        val contradictory = event(bar(close = "3"), receipt(1, 120))
        invalid.store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("A"), iexConfig.source)),
            listOf(contradictory), listOf(original.copy(receivedAt = stamp(120), availableAt = stamp(120),
                revision = BarRevision(1, original.contentFingerprint),
                evidence = BarEvidence(listOf(contradictory.reference()), listOf(BarQualityFlag.UNKNOWN))))))
        return valid to invalid
    }

    private fun HistoryResult<SweepState>.assertNotClean() {
        val state = (this as? HistoryResult.Complete)?.value
        assertFalse(state != null && (state.passed || state.status == SweepStatus.CLEAN), "false CLEAN: ${state?.status}")
    }

    @Test fun `B2 reproduction a state started on one dataset never finishes CLEAN on another`() {
        val (valid, invalid) = twins()
        val first = SemanticIntegritySweep(valid.open())
        val second = SemanticIntegritySweep(invalid.open())
        var state = first.start().value()
        assertEquals(state.boundary, second.start().value().boundary, "the counts alone cannot tell them apart")
        repeat(4) { state = first.step(state).value() }
        assertEquals(SweepPhase.REVISIONS, state.phase)
        second.step(state).assertNotClean()
        assertEquals(SweepStatus.INCOMPLETE, second.run(100).value().status)
    }

    private fun HistoryResult<SweepState>.assertRefused() = assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)

    @Test fun `B2 only the sweep that issued a state continues it`() {
        val rig = rig("owner"); rig.original(0); rig.original(1)
        val reader = rig.open()
        val sweep = SemanticIntegritySweep(reader, unitsPerStep = 1)
        var state = sweep.start().value()
        assertEquals(historyDataset, state.datasetId)
        val copy = rig("copy"); copy.original(0); copy.original(1)
        val other = rig("other-id", DatasetId("another-dataset")); other.original(0); other.original(1)
        val strangers = listOf(
            SemanticIntegritySweep(reader, unitsPerStep = 1),
            SemanticIntegritySweep(rig.open(), unitsPerStep = 1),
            SemanticIntegritySweep(copy.open(), unitsPerStep = 1),
            SemanticIntegritySweep(other.open(DatasetId("another-dataset")), unitsPerStep = 1),
        )
        var steps = 0
        while (state.status == SweepStatus.IN_PROGRESS) {
            assertTrue(++steps <= 100, "the sweep did not end: ${state.phase} ${state.progress}")
            strangers.forEach { it.step(state).assertRefused() }
            val previous = state
            state = sweep.step(state).value()
            assertNotEquals(previous.phase to previous.cursor, state.phase to state.cursor, "step $steps did not advance")
        }
        assertEquals(SweepStatus.CLEAN, state.status)
        // A finished CLEAN state is not handed back by another sweep either.
        strangers.forEach { it.step(state).assertRefused() }
        assertSame(state, sweep.step(state).value())
    }

    @Test fun `B2 a state assembled or altered outside the sweep is refused`() {
        val rig = rig("altered"); rig.original(0)
        val sweep = SemanticIntegritySweep(rig.open())
        val issued = sweep.start().value()
        val altered = SweepState(issued.datasetId, issued.scanned, SweepPhase.REVISIONS, SweepCursor(), issued.progress,
            emptyList(), 0, 0, SweepStatus.IN_PROGRESS)
        sweep.step(altered).assertRefused()
        val claimed = SweepState(issued.datasetId, issued.scanned, SweepPhase.DONE, SweepCursor(), issued.progress,
            emptyList(), 0, 0, SweepStatus.CLEAN)
        sweep.step(claimed).assertRefused()
        assertEquals(SweepPhase.SESSIONS, sweep.step(issued).value().phase)
    }

    @Test fun `B2 replacing the dataset content in place stops the sweep even with identical counts`() {
        val (valid, invalid) = twins()
        val sweep = SemanticIntegritySweep(valid.open(), unitsPerStep = 1)
        var state = sweep.start().value()
        repeat(2) { state = sweep.step(state).value() }
        // SQLite's own backup restore replaces every page through another connection: same identity, same counts.
        invalid.close(); rigs.remove(invalid)
        valid.sql.connection.createStatement().use { it.executeUpdate("restore from '${invalid.file.toAbsolutePath()}'") }
        assertEquals(state.boundary, valid.open().let { reader -> SemanticIntegritySweep(reader).start().value().boundary })
        state = sweep.step(state).value()
        assertEquals(SweepStatus.BOUNDARY_CHANGED, state.status); assertFalse(state.passed)
        assertEquals(SweepStatus.INCOMPLETE, SemanticIntegritySweep(valid.open()).run(100).value().status)
    }

    @Test fun `B2 a schema change stops the sweep without a verdict`() {
        val rig = rig("schema"); rig.original(0)
        val sweep = SemanticIntegritySweep(rig.open(), unitsPerStep = 1)
        val state = sweep.step(sweep.start().value()).value()
        rig.sql.execute("DROP TRIGGER raw_receipts_delete_blocked")
        sweep.step(state).assertUnavailable(HistoryUnavailableReason.DATASET_INCOMPATIBLE)
        assertEquals(SweepStatus.IN_PROGRESS, state.status)
    }

    @Test fun `B2 a writer before any step stops the sweep and partial progress can be restarted`() {
        var position = 0
        var finished = false
        while (!finished && position <= 100) {
            val rig = rig("writer-$position"); rig.original(0); rig.update(0, "3", at = 70); rig.original(1)
            val sweep = SemanticIntegritySweep(rig.open(), unitsPerStep = 1)
            var state = sweep.start().value()
            var steps = 0
            while (state.status == SweepStatus.IN_PROGRESS && steps < position) { state = sweep.step(state).value(); steps++ }
            if (state.status != SweepStatus.IN_PROGRESS) { finished = true; continue }
            rig.original(2)
            assertEquals(SweepStatus.BOUNDARY_CHANGED, sweep.step(state).value().status, "writer before step $position")
            assertEquals(SweepStatus.CLEAN, sweep.run(1_000).value().status)
            position++
        }
        assertTrue(finished, "the sweep did not finish within $position steps")
        assertTrue(position > 8, "positions=$position")
    }

    private fun HistoryRig.register(id: String, water: Boolean = true) {
        sql.insert("ingest_sessions", linkedMapOf("session_id" to id, "provider" to "ALPACA", "feed" to "IEX",
            "source_class" to "REAL_PROVIDER"))
        if (water) sql.insert("session_high_water", linkedMapOf("session_id" to id, "sequence" to null))
    }

    @Test fun `B3 reproduction an invalid empty session identifier prevents CLEAN`() {
        val rig = rig("blank")
        rig.original(0); rig.register(" "); rig.register("trailing ")
        val state = SemanticIntegritySweep(rig.open()).run(100).value()
        assertFalse(state.passed, "false CLEAN: ${state.status}")
        assertEquals(2, state.findings.count { it.reason == IntegrityReason.SESSION_IDENTITY })
    }

    private fun SweepState.reasons() = findings.map { it.reason }.toSet()

    private fun HistoryRig.sweep(units: Int = 256): SweepState =
        SemanticIntegritySweep(open(), unitsPerStep = units).run(10_000).value()

    private fun HistoryRig.assertNeverClean(vararg expected: IntegrityReason) {
        for (units in listOf(1, 2, 256)) {
            val state = sweep(units)
            assertEquals(SweepPhase.DONE, state.phase, "traversal did not end with $units units: ${state.progress}")
            assertEquals(SweepStatus.INCOMPLETE, state.status, "units=$units ${state.reasons()}")
            assertTrue(state.reasons().containsAll(expected.toList()), "units=$units ${state.findings}")
        }
    }

    @Test fun `B3 every kind of malformed session identifier is reported beside valid sessions`() {
        for ((name, id) in listOf("empty" to "", "blank" to "   ", "control" to "a\u0001b", "padded" to "padded ")) {
            val rig = rig("id-$name"); rig.original(0, session = "A"); rig.original(1, session = "Z")
            rig.register(id)
            val before = rig.dump()
            val state = rig.sweep(units = 1)
            assertEquals(SweepStatus.INCOMPLETE, state.status, name)
            assertEquals(1, state.findings.count { it.reason == IntegrityReason.SESSION_IDENTITY }, name)
            assertEquals(3L, state.progress.sessions); assertEquals(2L, state.progress.receipts); assertEquals(before, rig.dump())
        }
    }

    @Test fun `B3 a session identifier stored as a blob is reported and refused by capture`() {
        for ((name, id) in listOf("readable" to "X'41'", "opaque" to "X'00FF'")) {
            val rig = rig("blob-session-$name"); rig.original(0, session = "B")
            rig.sql.execute("INSERT INTO ingest_sessions VALUES($id,'ALPACA','IEX','REAL_PROVIDER')")
            rig.sql.execute("INSERT INTO session_high_water VALUES($id,NULL)")
            rig.assertNeverClean(IntegrityReason.SESSION_IDENTITY)
            assertEquals(listOf(IntegrityReason.SESSION_IDENTITY),
                rig.repository().capture(request()).findings().map { it.reason })
        }
    }

    @Test fun `B3 an invalid session holding receipts is reported with its receipts`() {
        val rig = rig("blank-with-receipts"); rig.original(0)
        rig.register(" ")
        val row = LinkedHashMap(MarketRowCodec.raw(event(bar(time = minuteText(1)), receipt(0, 120, session = "X"))))
        row["session_id"] = " "
        rig.sql.insert("raw_receipts", row)
        rig.assertNeverClean(IntegrityReason.SESSION_IDENTITY, IntegrityReason.CORRUPT_RECEIPT)
    }

    @Test fun `B3 a high water row owned by no session is reported`() {
        val rig = rig("orphan-water"); rig.original(0)
        rig.sql.execute("PRAGMA foreign_keys=OFF")
        rig.sql.execute("INSERT INTO session_high_water VALUES('GHOST',NULL)")
        rig.sql.execute("PRAGMA foreign_keys=ON")
        rig.assertNeverClean(IntegrityReason.FOREIGN_KEY)
    }

    /** Rewrites one column of one copied row as a BLOB of the same bytes, bypassing nothing but the type. */
    private fun HistoryRig.copyWithBlob(table: String, column: String, changes: Map<String, String> = emptyMap()) {
        val row = LinkedHashMap(sql.query("SELECT * FROM $table ORDER BY rowid LIMIT 1").single())
        row.putAll(changes)
        val columns = row.keys.toList()
        sql.execute("INSERT INTO $table (${columns.joinToString()}) VALUES (${columns.joinToString {
            if (it == column) "CAST(? AS BLOB)" else "?" }})", columns.map { row[it] })
    }

    @Test fun `B4 a blob whose bytes spell a valid identity is not judged through the valid rows`() {
        val rig = rig("same-bytes"); rig.original(0)
        rig.copyWithBlob("canonical_revisions", "logical_id",
            mapOf("revision_id" to "e".repeat(64), "content_fp" to "d".repeat(64)))
        rig.assertNeverClean(IntegrityReason.CORRUPT_REVISION)
    }

    @Test fun `B4 a text identity hiding extra content behind a NUL is judged as its own group`() {
        val rig = rig("nul"); rig.original(0)
        val row = LinkedHashMap(MarketRowCodec.bar(rig.canonical()))
        row["logical_id"] = row.getValue("logical_id") + "\u0000x"
        row["revision_id"] = "e".repeat(64); row["content_fp"] = "d".repeat(64)
        rig.sql.insert("canonical_revisions", row)
        for (units in listOf(1, 256)) {
            val state = rig.sweep(units)
            assertEquals(SweepPhase.DONE, state.phase); assertFalse(state.passed, "units=$units ${state.status}")
            assertTrue(IntegrityReason.CORRUPT_REVISION in state.reasons(), state.findings.toString())
            assertEquals(2L, state.progress.revisionChains)
        }
    }

    @Test fun `B4 malformed storage classes in every evidence table are never clean and never stall`() {
        val receipts = rig("blob-receipt"); receipts.original(0)
        receipts.sql.execute("PRAGMA foreign_keys=OFF")
        receipts.copyWithBlob("raw_receipts", "canonical_symbol", mapOf("sequence" to "1"))
        receipts.sql.execute("PRAGMA foreign_keys=ON")
        receipts.assertNeverClean(IntegrityReason.CORRUPT_RECEIPT)
        val revisions = rig("blob-revision-id"); revisions.original(0)
        revisions.copyWithBlob("canonical_revisions", "revision_id",
            mapOf("content_fp" to "d".repeat(64), "canonical_version" to "2"))
        revisions.assertNeverClean(IntegrityReason.CORRUPT_REVISION, IntegrityReason.UNSUPPORTED_VERSION)
        val flags = rig("blob-flag"); flags.original(0)
        flags.copyWithBlob("bar_quality_flags", "flag", mapOf("flag" to "LATE"))
        flags.assertNeverClean(IntegrityReason.CORRUPT_REVISION)
        val lineage = rig("blob-lineage"); lineage.original(0); lineage.original(1)
        lineage.sql.execute("PRAGMA foreign_keys=OFF")
        lineage.copyWithBlob("bar_lineage", "session_id", mapOf("sequence" to "1"))
        lineage.sql.execute("PRAGMA foreign_keys=ON")
        lineage.assertNeverClean(IntegrityReason.LINEAGE_MISMATCH)
    }

    @Test fun `B4 one malformed group hides no other finding`() {
        val rig = rig("beside"); rig.original(0)
        rig.blobRevision("zz")
        rig.store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("LOW"), iexConfig.source)),
            listOf(event(bar("u", "3", time = minuteText(7)), receipt(0, 600, session = "LOW")))))
        rig.register(" ")
        rig.assertNeverClean(IntegrityReason.CORRUPT_REVISION, IntegrityReason.ORPHAN_UPDATE, IntegrityReason.SESSION_IDENTITY)
        val state = rig.sweep(units = 1)
        assertEquals(2L, state.progress.minutes); assertEquals(2L, state.progress.revisionChains)
        assertEquals(2L, state.progress.receipts)
    }

    @Test fun `B4 diagnostics for many malformed rows stay bounded`() {
        val rig = rig("many"); rig.original(0)
        repeat(40) { rig.sql.execute("INSERT INTO ingest_sessions VALUES(CAST('blob-$it' AS BLOB),'ALPACA','IEX','REAL_PROVIDER')") }
        val state = SemanticIntegritySweep(rig.open(), HistoryLimits(maxRetainedFindings = 5), 3).run(10_000).value()
        assertEquals(SweepPhase.DONE, state.phase); assertEquals(SweepStatus.INCOMPLETE, state.status)
        assertEquals(5, state.findings.size); assertTrue(state.findingsTruncated); assertEquals(41L, state.progress.sessions)
    }

    /** Stores one extra revision row whose logical identity is a BLOB. */
    private fun HistoryRig.blobRevision(bytes: String) {
        val row = LinkedHashMap(MarketRowCodec.bar(canonical()))
        row["revision_id"] = "e".repeat(64); row["content_fp"] = "d".repeat(64)
        val columns = row.keys.toList()
        sql.execute("INSERT INTO canonical_revisions (${columns.joinToString()}) VALUES (${columns.joinToString {
            if (it == "logical_id") "CAST(? AS BLOB)" else "?" }})", columns.map { if (it == "logical_id") bytes else row[it] })
    }

    @Test fun `B4 reproduction a malformed revision group is never skipped`() {
        val rig = rig("blob")
        rig.original(0); rig.blobRevision("zz")
        val state = SemanticIntegritySweep(rig.open()).run(100).value()
        assertEquals(SweepPhase.DONE, state.phase)
        assertFalse(state.passed, "false CLEAN: ${state.status}")
        assertTrue(state.findings.any { it.reason == IntegrityReason.CORRUPT_REVISION }, state.findings.toString())
    }

    /**
     * 3.a.6-R2, audit finding N5. The extra row is text, so no storage class check sees it, and it sits outside every
     * group the evidence driven phases look up: only the revision phase can report it.
     */
    @Test fun `N5 a revision group that cannot be read exactly is reported by the revision phase itself`() {
        for (bytes in listOf("41FF", "4180", "41EDA080", "41C3", "41C0AF")) {
            val rig = rig("n5-$bytes"); rig.original(0)
            val row = LinkedHashMap(MarketRowCodec.bar(rig.canonical()))
            row["revision_id"] = "e".repeat(64); row["content_fp"] = "d".repeat(64)
            val columns = row.keys.toList()
            rig.sql.execute("INSERT INTO canonical_revisions (${columns.joinToString()}) VALUES (${columns.joinToString {
                if (it == "logical_id") "CAST(X'$bytes' AS TEXT)" else "?" }})",
                columns.filter { it != "logical_id" }.map { row[it] })
            assertEquals("text", rig.sql.query("SELECT typeof(logical_id) AS kind FROM canonical_revisions WHERE revision_id=?",
                listOf("e".repeat(64))).single()["kind"])
            val sweep = SemanticIntegritySweep(rig.open(), unitsPerStep = 1)
            var state = sweep.start().value()
            var reached = 0
            while (state.phase != SweepPhase.REVISIONS) {
                assertTrue(++reached <= 50, "$bytes: the revision phase was never reached: ${state.phase} ${state.progress}")
                state = sweep.step(state).value()
            }
            assertEquals(0L, state.totalFindings, "an earlier phase saw it: ${state.findings}")
            assertEquals(0L, state.unverified, bytes)
            var steps = 0
            while (state.status == SweepStatus.IN_PROGRESS && ++steps < 20) state = sweep.step(state).value()
            assertEquals(SweepStatus.INCOMPLETE, state.status, "$bytes ${state.findings}")
            assertEquals(listOf(IntegrityReason.CORRUPT_REVISION), state.findings.map { it.reason }, bytes)
            assertEquals(1L, state.unverified, bytes)
            assertEquals(2L, state.progress.revisionChains, bytes)
        }
    }

    @Test fun `B4 reproduction a malformed revision group never stalls a one unit traversal`() {
        val rig = rig("blob-units")
        rig.original(0); rig.blobRevision("zz")
        val state = SemanticIntegritySweep(rig.open(), unitsPerStep = 1).run(200).value()
        assertEquals(SweepPhase.DONE, state.phase, "traversal did not end: ${state.progress}")
        assertFalse(state.passed)
    }

    @Test fun `cursor reproduction listing cursors are refused by another dataset`() {
        val first = rig("cursor-a", DatasetId("cursor-a"))
        val second = rig("cursor-b", DatasetId("cursor-b"))
        for (each in listOf(first, second)) {
            each.original(0, session = "A"); each.original(0, session = "B"); each.write(bar().replace("SPY", "QQQ"), 60, "B")
        }
        val a = MarketHistoryRepository(first.open(DatasetId("cursor-a")))
        val b = MarketHistoryRepository(second.open(DatasetId("cursor-b")))
        val sessions = a.sessions(limit = 1) as HistoryResult.Partial
        val instruments = a.instruments(limit = 1) as HistoryResult.Partial
        b.sessions(sessions.next, 1).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
        b.instruments(instruments.next, 1).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
    }
}
