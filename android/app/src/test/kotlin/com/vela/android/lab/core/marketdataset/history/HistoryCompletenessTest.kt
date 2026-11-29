package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.bar
import com.vela.android.lab.core.marketdataset.ingestion.event
import com.vela.android.lab.core.marketdataset.ingestion.quote
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import java.sql.DriverManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.6-R3, audit findings B7 and N8: no read presents an answer while stored evidence of its scope was left out or
 * could not be judged. Invalid states are built only here, on disposable databases, from outside the application.
 */
class HistoryCompletenessTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String) = HistoryRig(temp, name).also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private val trade = """{"T":"t","S":"SPY","p":1,"s":1,"t":"1970-01-01T00:00:00Z"}"""

    /** Minute 0: original 2 (A) corrected to 3 (B), with a quote (Q) and a trade (T). Minute 1: original 2.5 (C). */
    private fun mixed(name: String) = rig(name).apply {
        original(0, "2.00", at = 60, session = "A")
        update(0, "3", at = 120, session = "B")
        write(quote(time = minuteText(0)), 125, "Q")
        write(trade, 130, "T")
        original(1, "2.5", at = 180, session = "C")
    }

    private fun HistoryRig.captured() = repository().capture(request()).value()

    private fun HistoryResult<HistoryPage<MinuteRevisions>>.closes(): List<List<String>>? =
        (this as? HistoryResult.Complete)?.value?.items?.map { it.revisions.closes() }

    @Test fun `B7 reproduction a damaged correction is never answered with the superseded price`() {
        val rig = rig("superseded")
        rig.original(0, "2.00", at = 60, session = "A"); rig.update(0, "3", at = 120, session = "B")
        val spec = rig.captured().snapshot.spec
        assertEquals(listOf(listOf("2", "3")), rig.repository().barHistory(spec).closes())
        assertEquals(1, rig.damage("raw_receipts",
            "UPDATE raw_receipts SET canonical_symbol=CAST(X'535059FF' AS TEXT) WHERE session_id='B'"))
        val history = rig.repository().barHistory(spec)
        assertFalse(history.answered(), "a superseded price was presented as history: ${history.closes()} $history")
        assertTrue(history is HistoryResult.IntegrityFailure, "$history")
    }

    @Test fun `B7 reproduction a damaged only bar is never an empty complete history`() {
        val rig = rig("only-bar")
        rig.original(0, session = "A")
        val spec = rig.captured().snapshot.spec
        rig.damage("raw_receipts", "UPDATE raw_receipts SET provider_symbol=CAST(X'535059FF' AS TEXT)")
        val history = rig.repository().barHistory(spec)
        assertFalse(history.answered(), "damaged evidence read as an empty history: $history")
        assertTrue(history is HistoryResult.IntegrityFailure, "$history")
    }

    @Test fun `B7 reproduction a receipt whose event time was moved is never silently left out`() {
        val rig = rig("moved")
        rig.original(0, "2.00", at = 60, session = "A"); rig.update(0, "3", at = 120, session = "B")
        val spec = rig.captured().snapshot.spec
        rig.damage("raw_receipts", "UPDATE raw_receipts SET event_sec=987654321 WHERE session_id='B'")
        val repository = rig.repository()
        val receipts = repository.receipts(spec)
        assertFalse(receipts.answered(), "a receipt of a pinned session was left out: $receipts")
        val history = repository.barHistory(spec)
        assertFalse(history.answered(), "history without the moved correction: ${history.closes()}")
    }

    /** Identity, filtering and version columns, as invalid bytes, as a blob and as other valid values. */
    private val damages: List<String> = listOf("session_id", "provider", "feed", "source_class", "asset_class",
        "canonical_symbol", "provider_symbol", "event_type", "content_fp").flatMap { column ->
        listOf("$column=CAST(X'41FF' AS TEXT)", "$column=CAST($column AS BLOB)", "$column=$column||'x'")
    } + listOf("event_sec=987654321", "event_sec=-987654321", "event_nano=event_nano+1", "event_sec='zz'",
        "event_nano=CAST(event_nano AS BLOB)", "parser_version=2", "dataset_schema_version=2", "sequence=sequence+7",
        "sequence=CAST(sequence AS BLOB)", "available_sec='zz'", "received_nano=CAST(received_nano AS BLOB)")

    @Test fun `B7 no pinned or current read answers over a damaged original, correction, quote or trade`() {
        var cases = 0
        for (session in listOf("A", "B", "Q", "T")) for ((number, damage) in damages.withIndex()) {
            val context = "session=$session $damage"
            val rig = mixed("matrix-$session-$number")
            val captured = rig.captured()
            val spec = captured.snapshot.spec
            // Bounds that select nothing at all after filtering: the damaged row is still part of the pinned scope.
            val nothing = spec.copy(eventTimeRange = MarketTimeRange(stamp(3_000), stamp(3_060)))
            assertEquals(1, rig.damage("raw_receipts", "UPDATE raw_receipts SET $damage WHERE session_id='$session'"), context)
            val before = rig.dump()
            val repository = rig.repository()
            val reads = linkedMapOf<String, HistoryResult<*>>(
                "receipts" to repository.receipts(spec), "barHistory" to repository.barHistory(spec),
                "receipts, one item" to repository.receipts(spec, limit = 1),
                "barHistory, one item" to repository.barHistory(spec, limit = 1),
                "receipts, empty bounds" to repository.receipts(nothing),
                "barHistory, empty bounds" to repository.barHistory(nothing),
                "sessions" to repository.sessions(), "instruments" to repository.instruments(),
                "sessions, one item" to repository.sessions(limit = 1),
                "instruments, one item" to repository.instruments(limit = 1),
                "storedRange" to repository.storedRange(iexConfig.source),
                "capture" to repository.capture(request()),
                "capture, empty bounds" to repository.capture(request(from = stamp(3_000), to = stamp(3_060))),
                "capture, early cutoff" to repository.capture(request(cutoff = stamp(60))),
                "reload" to repository.load(captured.snapshot),
            )
            for ((name, result) in reads) {
                assertFalse(result.answered(), "$context: $name answered $result")
                assertTrue(result is HistoryResult.IntegrityFailure || result is HistoryResult.InvalidSnapshot,
                    "$context: $name $result")
            }
            assertEquals(before, rig.dump(), "$context: a read changed storage")
            cases++
        }
        assertEquals(4 * damages.size, cases)
    }

    @Test fun `B7 damage before, between and after pages stops the next page`() {
        for ((number, target) in listOf("A", "B", "Q", "T", "C").withIndex()) for (read in listOf("receipts", "barHistory")) {
            val context = "$read target=$target"
            val rig = mixed("pages-$read-$number")
            val spec = rig.captured().snapshot.spec
            val repository = rig.repository()
            fun page(cursor: HistoryCursor?): HistoryResult<*> =
                if (read == "receipts") repository.receipts(spec, cursor, 2) else repository.barHistory(spec, cursor, 1)
            val first = page(null)
            assertTrue(first is HistoryResult.Partial<*>, "$context $first")
            rig.damage("raw_receipts", "UPDATE raw_receipts SET canonical_symbol='SPX' WHERE session_id='$target'")
            val next = page((first as HistoryResult.Partial<*>).next)
            assertFalse(next.answered(), "$context: the next page answered $next")
        }
    }

    private val revisionDamages: List<String> = listOf("revision_id", "logical_id", "provider", "feed", "source_class",
        "asset_class", "canonical_symbol", "provider_symbol", "content_fp", "close_value").flatMap { column ->
        listOf("$column=CAST(X'41FF' AS TEXT)", "$column=CAST($column AS BLOB)", "$column=$column||'1'")
    } + listOf("start_sec=987654321", "start_nano=1", "interval_seconds=120", "revision_number=revision_number+5",
        "dataset_schema_version=2", "canonical_version=2", "available_sec=987654321", "received_sec=received_sec-1")

    @Test fun `B7 no read answers over a damaged stored revision of its evidence`() {
        for ((number, damage) in revisionDamages.withIndex()) {
            val rig = mixed("revision-$number")
            val captured = rig.captured()
            val spec = captured.snapshot.spec
            assertEquals(1, rig.damage("canonical_revisions",
                "UPDATE canonical_revisions SET $damage WHERE revision_number=1"), damage)
            val repository = rig.repository()
            for ((name, result) in listOf("receipts" to repository.receipts(spec), "barHistory" to repository.barHistory(spec),
                "sessions" to repository.sessions(), "instruments" to repository.instruments(),
                "storedRange" to repository.storedRange(iexConfig.source), "capture" to repository.capture(request()))) {
                assertFalse(result.answered(), "$damage: $name answered $result")
            }
        }
    }

    @Test fun `B7 no read answers over a damaged session, high water, lineage or flag of its evidence`() {
        fun textual(vararg columns: String) = columns.flatMap { column ->
            listOf("$column=CAST(X'41FF' AS TEXT)", "$column=CAST($column AS BLOB)", "$column=$column||'x'")
        }
        val damages = linkedMapOf(
            "ingest_sessions" to textual("session_id", "provider", "feed", "source_class"),
            "session_high_water" to textual("session_id") + listOf("sequence=sequence+1", "sequence='zz'", "sequence=NULL"),
            "bar_lineage" to textual("revision_id", "session_id", "content_fp") + listOf("sequence=sequence+7",
                "parser_version=2", "dataset_schema_version=2", "sequence=CAST(sequence AS BLOB)"),
            "bar_quality_flags" to textual("revision_id", "flag"),
        )
        // A high water raised past its receipts says something is missing after the pinned prefix, not inside it.
        val beyondPinnedPrefix = "session_high_water: sequence=sequence+1"
        var cases = 0
        for ((table, changes) in damages) for ((number, change) in changes.withIndex()) {
            val context = "$table: $change"
            val rig = mixed("table-$table-$number")
            val captured = rig.captured()
            val spec = captured.snapshot.spec
            val receipts = rig.repository().receipts(spec).value()
            val history = rig.repository().barHistory(spec).value()
            // The newest row of each table belongs to evidence of a pinned session.
            assertEquals(1, rig.damage(table, "UPDATE $table SET $change WHERE rowid=(SELECT MAX(rowid) FROM $table)"), context)
            val repository = rig.repository()
            for ((name, result) in listOf("sessions" to repository.sessions(), "instruments" to repository.instruments(),
                "storedRange" to repository.storedRange(iexConfig.source), "capture" to repository.capture(request()))) {
                assertFalse(result.answered(), "$context: $name answered $result")
            }
            if (context == beyondPinnedPrefix) {
                assertEquals(receipts, repository.receipts(spec).value(), context)
                assertEquals(history, repository.barHistory(spec).value(), context)
            } else for ((name, result) in listOf("receipts" to repository.receipts(spec),
                "barHistory" to repository.barHistory(spec))) {
                assertFalse(result.answered(), "$context: $name answered $result")
            }
            val reloaded = repository.load(captured.snapshot)
            // A pinned snapshot is proven by its own evidence: damage to stored revisions cannot change it.
            if (reloaded.answered()) assertEquals(captured.bars, reloaded.value().bars, context)
            cases++
        }
        assertEquals(damages.values.sumOf { it.size }, cases)
    }

    @Test fun `B7 a changed time of a receipt that a revision cites is never answered`() {
        for ((number, damage) in listOf("available_sec=available_sec+1", "available_sec=5000000", "available_nano=900",
            "received_sec=received_sec-1", "received_nano=100").withIndex()) {
            for (session in listOf("A", "B", "C")) {
                val rig = rig("cited-$session-$number")
                fun put(text: String, at: Long, name: String) = rig.write(text, at, name, nanos = 500, received = stamp(at - 1, 500))
                put(bar("b", "2.00", time = minuteText(0)), 60, "A"); put(bar("u", "3", time = minuteText(0)), 70, "B")
                put(bar("b", "2.5", time = minuteText(1)), 130, "C")
                val captured = rig.captured()
                rig.damage("raw_receipts", "UPDATE raw_receipts SET $damage WHERE session_id='$session'")
                val repository = rig.repository()
                for ((name, result) in listOf("receipts" to repository.receipts(captured.snapshot.spec),
                    "barHistory" to repository.barHistory(captured.snapshot.spec),
                    "capture" to repository.capture(request()), "reload" to repository.load(captured.snapshot))) {
                    assertFalse(result.answered(), "$session $damage: $name answered $result")
                }
            }
        }
    }

    @Test fun `N8 reproduction capture is never complete while a high water row outlives its session`() {
        val rig = rig("orphan-water")
        rig.original(0, session = "A"); rig.original(1, session = "B")
        rig.deleteSession("B", keepHighWater = true)
        val repository = rig.repository()
        val captured = repository.capture(request())
        assertFalse(captured.answered(), "a snapshot without a session whose high water remains: $captured")
        assertTrue(captured.findings().any { it.reason == IntegrityReason.FOREIGN_KEY }, "$captured")
        for ((name, result) in listOf("sessions" to repository.sessions(), "instruments" to repository.instruments(),
            "storedRange" to repository.storedRange(iexConfig.source))) {
            assertFalse(result.answered(), "$name answered $result")
        }
        assertFalse(SemanticIntegritySweep(rig.open()).run(1_000).value().passed)
    }

    /** Deletes a session with its receipts and revisions from outside, optionally leaving its high water row. */
    private fun HistoryRig.deleteSession(session: String, keepHighWater: Boolean) {
        val revisions = sql.query("SELECT DISTINCT revision_id FROM bar_lineage WHERE session_id=?", listOf(session))
            .map { it.getValue("revision_id") }
        for (id in revisions) {
            for (table in listOf("bar_quality_flags", "bar_lineage", "canonical_revisions")) {
                damage(table, "DELETE FROM $table WHERE revision_id='$id'")
            }
        }
        damage("raw_receipts", "DELETE FROM raw_receipts WHERE session_id='$session'")
        if (!keepHighWater) damage("session_high_water", "DELETE FROM session_high_water WHERE session_id='$session'")
        damage("ingest_sessions", "DELETE FROM ingest_sessions WHERE session_id='$session'")
    }

    @Test fun `N8 every unverifiable session relationship prevents a complete answer`() {
        val cases = linkedMapOf<String, HistoryRig.() -> Unit>(
            "missing session, receipts left" to { damage("ingest_sessions", "DELETE FROM ingest_sessions WHERE session_id='B'") },
            "missing high water" to { damage("session_high_water", "DELETE FROM session_high_water WHERE session_id='B'") },
            "high water of an unknown session" to {
                damage("session_high_water", "INSERT INTO session_high_water VALUES('GHOST',0)")
            },
            "empty high water of an unknown session" to {
                damage("session_high_water", "INSERT INTO session_high_water VALUES('GHOST',NULL)")
            },
            "high water owned by invalid bytes" to {
                damage("session_high_water", "UPDATE session_high_water SET session_id=CAST(X'42FF' AS TEXT) WHERE session_id='B'")
            },
            "high water owned by a blob" to {
                damage("session_high_water", "UPDATE session_high_water SET session_id=CAST(session_id AS BLOB) WHERE session_id='B'")
            },
            "high water beyond its receipts" to {
                damage("session_high_water", "UPDATE session_high_water SET sequence=1 WHERE session_id='B'")
            },
            "receipt filed under another session" to {
                damage("raw_receipts", "UPDATE raw_receipts SET session_id='C', sequence=1 WHERE session_id='B'")
            },
            "lineage of a receipt that does not exist" to {
                damage("bar_lineage", "UPDATE bar_lineage SET sequence=9 WHERE session_id='B'")
            },
            "flag of a revision that does not exist" to {
                damage("bar_quality_flags", "INSERT INTO bar_quality_flags VALUES('${"a".repeat(64)}','LATE')")
            },
        )
        var number = 0
        for ((case, change) in cases) {
            val rig = rig("relation-${number++}")
            rig.original(0, session = "A"); rig.original(1, session = "B"); rig.original(2, session = "C")
            rig.change()
            val before = rig.dump()
            val repository = rig.repository()
            for ((name, result) in listOf("capture" to repository.capture(request()), "sessions" to repository.sessions(),
                "instruments" to repository.instruments(), "storedRange" to repository.storedRange(iexConfig.source))) {
                assertFalse(result.answered(), "$case: $name answered $result")
                assertTrue(result is HistoryResult.IntegrityFailure, "$case: $name $result")
            }
            assertEquals(before, rig.dump(), "$case: nothing is repaired or deleted")
        }
    }

    @Test fun `N8 control a registered session without receipts stays valid and explicit`() {
        val rig = rig("empty-session")
        rig.original(0, session = "A")
        rig.sql.execute("INSERT INTO ingest_sessions VALUES('EMPTY','ALPACA','IEX','REAL_PROVIDER')")
        rig.sql.execute("INSERT INTO session_high_water VALUES('EMPTY',NULL)")
        val repository = rig.repository()
        val captured = repository.capture(request()).value()
        assertEquals(listOf(IngestSessionId("EMPTY")), captured.snapshot.emptySessions)
        assertEquals(listOf("A", "EMPTY"), repository.sessions().value().items.map { it.session.value })
        assertEquals(1, repository.instruments().value().items.size)
        assertEquals(HistorySpan(stamp(0), stamp(0)), repository.storedRange(iexConfig.source).value())
        assertEquals(1, repository.receipts(captured.snapshot.spec).value().items.size)
        assertEquals(1, repository.barHistory(captured.snapshot.spec).value().items.size)
        assertEquals(SweepStatus.CLEAN, SemanticIntegritySweep(rig.open()).run(1_000).value().status)
    }

    /** Pinned here so that closing it is a visible change: V1 holds no reference that proves a session ever existed. */
    @Test fun `deferred a session deleted together with its high water row is not detectable in V1`() {
        val rig = rig("whole-deletion")
        rig.original(0, session = "A"); rig.original(1, session = "B")
        val captured = rig.captured()
        rig.deleteSession("B", keepHighWater = false)
        assertEquals(1, rig.repository().capture(request()).value().snapshot.receiptCount)
        assertEquals(SweepStatus.CLEAN, SemanticIntegritySweep(rig.open()).run(1_000).value().status)
        assertFalse(rig.repository().load(captured.snapshot).answered(), "an earlier snapshot still notices")
    }

    @Test fun `legitimate later evidence never changes a read bounded by earlier session prefixes`() {
        val rig = mixed("later")
        val captured = rig.captured()
        val spec = captured.snapshot.spec
        val receipts = rig.repository().receipts(spec).value().items
        val history = rig.repository().barHistory(spec).value().items
        val writes: List<HistoryRig.() -> Unit> = listOf(
            { update(0, "2.75", at = 300, session = "B") },
            { update(0, "2.5", at = 400, session = "LATE") },
            { original(7, at = 500, session = "NEW") },
            { update(1, "2.75", at = 600, session = "C") },
            { write(quote(time = minuteText(0)), 700, "Q") },
        )
        for ((number, later) in writes.withIndex()) {
            rig.later()
            val repository = rig.repository()
            assertEquals(receipts, repository.receipts(spec).value().items, "after write $number")
            assertEquals(history, repository.barHistory(spec).value().items, "after write $number")
            assertEquals(captured.bars, repository.load(captured.snapshot).value().bars, "after write $number")
            assertEquals(receipts, followPages("receipts", 40) { repository.receipts(spec, it, 1) }.items)
            assertEquals(history, followPages("barHistory", 40) { repository.barHistory(spec, it, 1) }.items)
        }
    }

    @Test fun `damage outside the pinned scope leaves a bounded read as it was and refuses every current read`() {
        val rig = mixed("outside")
        val spec = rig.captured().snapshot.spec
        val receipts = rig.repository().receipts(spec).value().items
        val history = rig.repository().barHistory(spec).value().items
        rig.original(7, at = 500, session = "OUTSIDE")
        rig.damage("raw_receipts", "UPDATE raw_receipts SET canonical_symbol=CAST(X'41FF' AS TEXT) WHERE session_id='OUTSIDE'")
        val repository = rig.repository()
        assertEquals(receipts, repository.receipts(spec).value().items)
        assertEquals(history, repository.barHistory(spec).value().items)
        for ((name, result) in listOf("capture" to repository.capture(request()), "sessions" to repository.sessions(),
            "instruments" to repository.instruments(), "storedRange" to repository.storedRange(iexConfig.source))) {
            assertFalse(result.answered(), "$name answered $result")
        }
    }

    @Test fun `a pinned minute with damaged later evidence is refused rather than partly judged`() {
        val rig = rig("same-minute")
        rig.original(0, "2.00", at = 60, session = "A")
        val spec = rig.captured().snapshot.spec
        rig.update(0, "3", at = 120, session = "LATE")
        assertEquals(listOf(listOf("2")), rig.repository().barHistory(spec).closes())
        rig.damage("raw_receipts", "UPDATE raw_receipts SET close_value='2.5' WHERE session_id='LATE'")
        val history = rig.repository().barHistory(spec)
        assertTrue(history is HistoryResult.IntegrityFailure, "the minute's revision history cannot be established: $history")
    }

    @Test fun `bounds that leave out a session in the middle of a chain are refused, bounds that stop earlier are not`() {
        val rig = rig("partial-pins")
        rig.original(0, "2.00", at = 60, session = "A")
        rig.update(0, "2.5", at = 100, session = "B")
        rig.update(0, "3", at = 120, session = "A")
        val spec = rig.captured().snapshot.spec
        assertEquals(listOf(listOf("2", "2.5", "3")), rig.repository().barHistory(spec).closes())
        fun pins(vararg positions: Pair<String, Long>) = spec.copy(scope = DatasetSnapshotScope(spec.scope.sources,
            spec.scope.instruments, positions.map { IngestPosition(IngestSessionId(it.first), IngestSequence(it.second)) }))
        // Without B the replay of A alone would read 2 then 3, a history that never existed.
        val skipped = rig.repository().barHistory(pins("A" to 1L))
        assertTrue(skipped.findings().any { it.reason == IntegrityReason.UNSUPPORTED_REVISION }, "$skipped")
        // Stopping before the later revisions is an earlier state of the same history.
        assertEquals(listOf(listOf("2")), rig.repository().barHistory(pins("A" to 0L)).closes())
        assertEquals(2, rig.repository().receipts(pins("A" to 1L)).value().items.size)
    }

    @Test fun `a stored revision inside the bounds that no evidence accounts for is refused`() {
        val rig = rig("orphan-revision")
        val first = rig.original(0, session = "A")
        val spec = rig.captured().snapshot.spec
        val stored = rig.repository().barHistory(spec).value().items.single().revisions.single()
        val identity = LogicalBarIdentity(stored.identity.instrument, stored.identity.source, stored.identity.interval, stamp(180))
        val forged = stored.copy(identity = identity, endTime = stamp(240),
            evidence = BarEvidence(listOf(first.reference()), listOf(BarQualityFlag.UNKNOWN)))
        val revision = MarketRowCodec.bar(forged)
        rig.sql.insert("canonical_revisions", revision)
        rig.sql.insert("bar_lineage", MarketRowCodec.lineage(forged.revisionIdentity.hex, first.reference()))
        rig.sql.insert("bar_quality_flags", linkedMapOf("revision_id" to forged.revisionIdentity.hex, "flag" to "UNKNOWN"))
        val history = rig.repository().barHistory(spec)
        assertEquals(listOf(IntegrityReason.ORPHAN_REVISION), history.findings().map { it.reason }, "$history")
    }

    @Test fun `a surplus stored revision resting on pinned evidence alone is refused by bar history`() {
        val rig = rig("surplus")
        rig.original(0, "2.00", at = 60, session = "A")
        val spec = rig.captured().snapshot.spec
        val original = rig.repository().barHistory(spec).value().items.single().revisions.single()
        // Well formed, linked to its parent and citing pinned evidence, but that evidence does not produce it.
        val surplus = original.copy(receivedAt = stamp(180), availableAt = stamp(180),
            revision = BarRevision(1, original.contentFingerprint))
        assertEquals(1, rig.store.append(MarketAppendBatch(revisions = listOf(surplus))).insertedRevisions)
        val history = rig.repository().barHistory(spec)
        assertEquals(listOf(IntegrityReason.UNSUPPORTED_REVISION), history.findings().map { it.reason }, "$history")
        // Bounds that stop before it became available are not affected by it.
        assertEquals(listOf(listOf("2")), rig.repository().barHistory(spec.copy(availabilityCutoff = stamp(179))).closes())
    }

    @Test fun `a damaged session without receipts refuses every current read wherever it sorts`() {
        val rig = rig("damaged-empty-session")
        rig.original(0, session = "A"); rig.original(1, session = "B")
        rig.sql.execute("INSERT INTO ingest_sessions VALUES('ZZ','ALPACA','IEX','REAL_PROVIDER')")
        rig.sql.execute("INSERT INTO session_high_water VALUES('ZZ',NULL)")
        assertEquals(1, rig.damage("ingest_sessions",
            "UPDATE ingest_sessions SET feed=CAST(X'41FF' AS TEXT) WHERE session_id='ZZ'"))
        val repository = rig.repository()
        // No receipt leads to it and no first page reaches it: only judging every session finds it.
        for ((name, result) in listOf("first page of sessions" to repository.sessions(limit = 1),
            "instruments" to repository.instruments(), "storedRange" to repository.storedRange(iexConfig.source),
            "capture" to repository.capture(request()))) {
            assertFalse(result.answered(), "$name answered $result")
            assertEquals(listOf(IntegrityReason.SESSION_IDENTITY), result.findings().map { it.reason }, name)
        }
    }

    @Test fun `a scope too large to verify is reported as unverified and never as an answer`() {
        val rig = mixed("capacity")
        val captured = rig.captured()
        val spec = captured.snapshot.spec
        val counts = rig.open().read { it.tableCounts() } as MarketRead.Success
        val rows = with(counts.value) { sessions + highWaterRows + receipts + revisions + lineage + flags }.toInt()
        val small = rig.repository(HistoryLimits(maxVerifiedRows = rows - 1))
        val unverified = HistoryResult.CapacityExceeded(HistoryCapacity.VERIFIED_ROWS)
        for ((name, result) in listOf("sessions" to small.sessions(), "instruments" to small.instruments(),
            "storedRange" to small.storedRange(iexConfig.source), "capture" to small.capture(request()))) {
            assertEquals(unverified, result, name)
        }
        val exact = rig.repository(HistoryLimits(maxVerifiedRows = rows))
        assertTrue(exact.sessions() is HistoryResult.Complete); assertTrue(exact.capture(request()) is HistoryResult.Complete)
        // Pinned reads count the pinned receipts only.
        val pinned = rig.repository(HistoryLimits(maxVerifiedRows = captured.snapshot.receiptCount - 1))
        assertEquals(unverified, pinned.receipts(spec)); assertEquals(unverified, pinned.barHistory(spec))
        val enough = rig.repository(HistoryLimits(maxVerifiedRows = captured.snapshot.receiptCount))
        assertEquals(5, enough.receipts(spec).value().items.size); assertEquals(2, enough.barHistory(spec).value().items.size)
        val period = (MarketHistoryDates.parse("2024-01-01", "2024-01-01") as MarketHistoryDates.Valid).period
        val outcome = MarketHistorySummaries.query(small, iexConfig.source, period, stamp(1_000_000), QualityPolicyVersion(4))
        // A shorter period would not help, so the period is not called too large: nothing is known about it.
        assertTrue(outcome is MarketHistoryOutcome.Failed, "$outcome")
    }

    /** Rebuilds one index from other columns and restores its declaration, so the schema reads unchanged. */
    private fun HistoryRig.disagreeingIndex(columns: String = "sequence,event_nano)") {
        val declared = MarketDatasetSchema.indexes.getValue("raw_series_time")
        fun connect() = DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}")
        fun redeclare(sql: String) = connect().use { connection ->
            connection.createStatement().use { it.execute("PRAGMA writable_schema=ON") }
            connection.prepareStatement("UPDATE sqlite_master SET sql=? WHERE name='raw_series_time'").use {
                it.setString(1, sql); assertEquals(1, it.executeUpdate())
            }
        }
        redeclare(declared.replace("event_sec,event_nano)", columns))
        connect().use { connection -> connection.createStatement().use { it.execute("REINDEX raw_series_time") } }
        redeclare(declared)
    }

    @Test fun `an index that disagrees with its table never yields a different answer`() {
        val rig = mixed("index")
        val captured = rig.captured()
        val spec = captured.snapshot.spec
        val receipts = rig.repository().receipts(spec).value().items
        val history = rig.repository().barHistory(spec).value().items
        rig.disagreeingIndex()
        val repository = rig.repository()
        for ((name, result) in listOf("sessions" to repository.sessions(), "instruments" to repository.instruments(),
            "storedRange" to repository.storedRange(iexConfig.source), "capture" to repository.capture(request()))) {
            assertEquals(listOf(IntegrityReason.SQLITE_STRUCTURE), result.findings().map { it.reason }, name)
        }
        // Pinned receipts are read by position, which that index does not serve.
        assertEquals(receipts, repository.receipts(spec).value().items)
        val bars = repository.barHistory(spec)
        assertTrue(!bars.answered() || bars.value().items == history, "$bars")
    }

    @Test fun `a lookup by minute that passes over verified evidence is reported and never answered`() {
        val rig = rig("index-omits")
        rig.original(0, "2.00", at = 60, session = "A")
        val captured = rig.captured().snapshot.spec
        // A stored correction without its revision: the evidence no longer agrees with what is stored.
        rig.store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("A"), iexConfig.source)),
            listOf(event(bar("u", "3"), receipt(1, 120)))))
        val spec = captured.copy(scope = DatasetSnapshotScope(captured.scope.sources, captured.scope.instruments,
            listOf(IngestPosition(IngestSessionId("A"), IngestSequence(1)))))
        val intact = rig.repository().barHistory(spec)
        assertTrue(intact.findings().any { it.reason == IntegrityReason.MISSING_REVISION }, "$intact")
        // The index now holds the sequence where it declares the nanoseconds: the lookup by minute misses receipt 1.
        rig.disagreeingIndex("event_sec,sequence)")
        // What the lookup still returns agrees with storage. Only the count of verified receipts shows the omission.
        val history = rig.repository().barHistory(spec)
        assertFalse(history.answered(), "history without a pinned correction: ${history.closes()}")
        assertEquals(listOf(IntegrityReason.SQLITE_STRUCTURE), history.findings().map { it.reason }, "$history")
    }

    @Test fun `an unreadable later revision of a pinned series refuses bar history and not receipts`() {
        val rig = rig("later-unreadable")
        rig.original(0, session = "A")
        val spec = rig.captured().snapshot.spec
        rig.original(7, at = 500, session = "LATE")
        rig.damage("canonical_revisions",
            "UPDATE canonical_revisions SET close_value=CAST(X'41FF' AS TEXT) WHERE start_sec=420")
        // Nothing can show that an unreadable revision of this series is unrelated to the history asked for.
        assertEquals(listOf(IntegrityReason.CORRUPT_REVISION), rig.repository().barHistory(spec).findings().map { it.reason })
        assertEquals(1, rig.repository().receipts(spec).value().items.size)
    }

    @Test fun `stored history that evidence cannot establish is never answered as history`() {
        val rig = rig("unestablished")
        rig.original(0, session = "A")
        val spec = rig.captured().snapshot.spec
        // A revision removed from outside leaves evidence whose canonical history is no longer what is stored.
        for (table in listOf("bar_quality_flags", "bar_lineage", "canonical_revisions")) rig.damage(table, "DELETE FROM $table")
        val history = rig.repository().barHistory(spec)
        assertTrue(history is HistoryResult.IntegrityFailure, "$history")
        assertTrue(history.findings().any { it.reason == IntegrityReason.MISSING_REVISION }, "$history")
    }
}
