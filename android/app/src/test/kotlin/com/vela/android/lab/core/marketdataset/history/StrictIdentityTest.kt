package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.bar
import com.vela.android.lab.core.marketdataset.ingestion.event
import com.vela.android.lab.core.marketdataset.ingestion.quote
import com.vela.android.lab.core.marketdataset.ingestion.testConfig
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import java.sql.DriverManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.6-R2, audit findings B6, N4 and N6: stored text is identified by its exact bytes, no traversal repeats, skips or
 * stalls, and no snapshot is complete while stored evidence was left out. Invalid states are built only here, on
 * disposable databases.
 */
class StrictIdentityTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String) = HistoryRig(temp, name).also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun HistoryRig.emptySession(literal: String) {
        sql.execute("INSERT INTO ingest_sessions VALUES($literal,'ALPACA','IEX','REAL_PROVIDER')")
        sql.execute("INSERT INTO session_high_water VALUES($literal,NULL)")
    }

    /** Direct SQL on the disposable file with the table's triggers removed and restored. */
    private fun HistoryRig.tamper(table: String, statement: String) {
        DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}").use { connection ->
            val triggers = MarketDatasetSchema.triggers.filter { it.value.contains(" ON $table ") }
            connection.createStatement().use { s ->
                s.execute("PRAGMA foreign_keys=OFF"); s.execute("PRAGMA ignore_check_constraints=ON")
                triggers.keys.forEach { s.execute("DROP TRIGGER $it") }
                try { s.executeUpdate(statement) } finally { triggers.values.forEach { s.execute(it) } }
            }
        }
    }

    private fun HistoryRig.sweep(units: Int = 256): SweepState =
        SemanticIntegritySweep(open(), unitsPerStep = units).run(10_000).value()

    /** Bytes that no strict UTF-8 decoder accepts. */
    private val invalidBytes = listOf("41FF", "4180", "41EDA080", "41C3", "41C0AF")

    /** 255 sessions sorting first, one identifier ending the first page of 256, then "Aé" and "Z" with evidence. */
    private fun beyondOnePage(name: String, middle: String): HistoryRig {
        val rig = rig(name)
        for (index in 0 until 255) rig.emptySession("'0%03d'".format(index))
        rig.emptySession(middle)
        rig.original(0, "2", at = 60, session = "Z")
        rig.original(0, "2", at = 120, session = "Aé")
        rig.write(quote(time = minuteText(0)), 125, "Aé")
        return rig
    }

    @Test fun `B6 reproduction a session identifier that is not valid UTF-8 is never CLEAN`() {
        for (bytes in invalidBytes) {
            val rig = rig("clean-$bytes"); rig.original(0, session = "B")
            rig.emptySession("CAST(X'$bytes' AS TEXT)")
            val state = rig.sweep()
            assertFalse(state.passed, "$bytes false CLEAN: ${state.status}")
        }
    }

    /** The stored bytes differ from a legitimate U+FFFD only for a reader that refuses to convert them. */
    /** Stores a symbol holding U+FFFD, then bytes that a converting driver reads as exactly that symbol. */
    private fun replacedSymbolBytes(name: String, text: String, tables: List<String>) {
        val rig = rig(name)
        rig.write(text.replace("\"SPY\"", "\"ZZ�\""), 60)
        assertEquals(SweepStatus.CLEAN, rig.sweep().status)
        assertTrue(rig.repository().capture(request()) is HistoryResult.Complete)
        for (table in tables) {
            for (column in listOf("canonical_symbol", "provider_symbol")) {
                rig.tamper(table, "UPDATE $table SET $column=CAST(X'5A5AFF' AS TEXT)")
            }
        }
        val state = rig.sweep()
        assertFalse(state.passed, "false CLEAN: ${state.status}")
        assertFalse(rig.repository().capture(request()) is HistoryResult.Complete)
        assertFalse(rig.repository().instruments() is HistoryResult.Complete)
    }

    @Test fun `B6 reproduction a quote symbol whose converted reading matches its fingerprint is never CLEAN`() =
        replacedSymbolBytes("quote-symbol-bytes", quote(), listOf("raw_receipts"))

    @Test fun `B6 a bar symbol whose converted reading matches its fingerprints is never CLEAN`() =
        replacedSymbolBytes("bar-symbol-bytes", bar(), listOf("raw_receipts", "canonical_revisions"))

    @Test fun `B6 reproduction a snapshot is never complete while a session of evidence was passed over`() {
        val rig = beyondOnePage("one-of-three", "CAST(X'4180' AS TEXT)")
        val captured = rig.repository().capture(request())
        if (captured is HistoryResult.Complete) assertEquals(3, captured.value.snapshot.receiptCount)
    }

    @Test fun `B6 reproduction the session listing never repeats a row or stops advancing`() {
        val rig = rig("repeat"); rig.original(0, session = "Aé"); rig.original(1, session = "Z")
        rig.emptySession("CAST(X'41FF' AS TEXT)")
        val repository = rig.repository()
        val seen = followPages("session listing", 10) { repository.sessions(it, 1) }.items.map { it.session.value }
        assertEquals(seen.distinct(), seen)
    }

    @Test fun `B6 reproduction the session listing never skips a valid session`() {
        val rig = rig("skip"); rig.original(0, session = "Aé"); rig.original(1, session = "Z")
        rig.emptySession("CAST(X'4180' AS TEXT)")
        val repository = rig.repository()
        val followed = followPages("session listing", 10) { repository.sessions(it, 1) }
        // An explicit last page claims every valid session; otherwise the listing says why it stopped.
        if (followed.failure == null) assertTrue(followed.items.any { it.session.value == "Aé" }, "${followed.items}")
        else assertTrue(followed.failure is HistoryResult.IntegrityFailure, "${followed.failure}")
    }

    @Test fun `B6 reproduction the stored range is never complete while a session was passed over`() {
        val rig = rig("range")
        for (index in 0 until 255) rig.emptySession("'0%03d'".format(index))
        rig.emptySession("CAST(X'4180' AS TEXT)")
        rig.original(1, "2", at = 120, session = "Aé"); rig.original(0, "2", at = 60, session = "Z")
        val range = rig.repository().storedRange(iexConfig.source)
        if (range is HistoryResult.Complete) assertEquals(HistorySpan(stamp(0), stamp(60)), range.value)
    }

    @Test fun `N6 reproduction a receipt with a damaged time column is not silently left out of a snapshot`() {
        for (change in listOf("available_sec='zz'", "event_sec='zz'", "available_sec=CAST(available_sec AS BLOB)",
            "event_sec=987654321")) {
            val rig = rig("omitted-${change.hashCode()}")
            rig.original(0, session = "A"); rig.write(quote(time = minuteText(0)), 125, "Q")
            rig.tamper("raw_receipts", "UPDATE raw_receipts SET $change WHERE session_id='Q'")
            val captured = rig.repository().capture(request())
            assertFalse(captured is HistoryResult.Complete, "$change left a receipt out: $captured")
        }
    }

    /** Valid text, including characters outside the basic plane, a stored U+FFFD and look-alikes of the read markers. */
    private val validNames = listOf("Aé", "Aé", "A�", "�", "日本-1", "S😀", "a'b", "x41",
        "!", "z%_")

    @Test fun `B6 valid identifiers keep their exact stored bytes through capture, load, listing and sweep`() {
        val rig = rig("valid-names")
        validNames.forEachIndexed { index, name -> rig.original(index.toLong(), session = name) }
        val before = rig.dump()
        val repository = rig.repository()
        val captured = repository.capture(request()).value()
        assertEquals(validNames.size, captured.snapshot.receiptCount)
        // Nothing is normalized: the composed and the decomposed form stay two sessions.
        assertEquals(validNames.toSet(), captured.snapshot.sessions.map { it.session.value }.toSet())
        assertEquals(validNames.size, captured.snapshot.sessions.size)
        assertEquals(captured.evidence, repository.load(captured.snapshot).value().evidence)
        val listed = listing(repository, 1)
        assertNull(listed.second, "${listed.second}")
        assertEquals(validNames.toSet(), listed.first.toSet())
        assertEquals(validNames.size, listed.first.size)
        assertEquals(SweepStatus.CLEAN, rig.sweep(units = 1).status)
        assertEquals(before, rig.dump())
    }

    @Test fun `B6 valid non ASCII symbols are stored, read and captured unchanged`() {
        val rig = rig("valid-symbols")
        val symbol = "Ñ-�😀"
        rig.write(bar().replace("\"SPY\"", "\"$symbol\""), 60)
        val captured = rig.repository().capture(request()).value()
        assertEquals(symbol, captured.evidence.single().instrument.providerSymbol.value)
        assertEquals(listOf(symbol), rig.repository().instruments().value().items.map { it.instrument.providerSymbol.value })
        assertEquals(SweepStatus.CLEAN, rig.sweep().status)
    }

    /** The identifiers listed page by page, and the result that ended the listing unless it ended Complete. */
    private fun listing(repository: MarketHistoryRepository, limit: Int): Pair<List<String>, HistoryResult<*>?> {
        val followed = followPages("session listing limit=$limit", 2_000) { repository.sessions(it, limit) }
        return followed.items.map { it.session.value } to followed.failure
    }

    private fun hex(text: String) = text.toByteArray(Charsets.UTF_8).joinToString("") { "%02X".format(it) }
    private fun name(index: Int) = "%04d".format(index)

    /** Malformed identifiers placed by their bytes: right after the valid name of the given index, or at an end. */
    private fun placements(count: Int): Map<String, List<String>> {
        fun after(index: Int) = "CAST(X'${hex(name(index))}80' AS TEXT)"
        val first = "CAST(X'2180' AS TEXT)"
        val last = "CAST(X'7A80' AS TEXT)"
        return linkedMapOf("none" to emptyList(), "first" to listOf(first), "inside" to listOf(after(10)),
            // After index 254 the malformed row is the 256th of the order, the last of a page; after 255, the next page's first.
            "page-end" to listOf(after(minOf(254, count - 1))), "page-start" to listOf(after(minOf(255, count - 1))),
            "last" to listOf(last), "blob" to listOf("X'${hex(name(10))}'"),
            "several" to listOf(first, after(0), after(1), after(minOf(254, count - 1)), after(count - 1), last).distinct())
    }

    private fun pagination(count: Int) {
        for ((place, malformed) in placements(count)) {
            val context = "count=$count place=$place"
            val rig = rig("pages-$count-$place")
            rig.original(0, session = name(0))
            rig.original(1, session = name(count / 2))
            rig.original(2, session = name(count - 1))
            val used = setOf(0, count / 2, count - 1)
            rig.sql.transaction {
                for (index in 0 until count) if (index !in used) rig.emptySession("'${name(index)}'")
                malformed.forEach { rig.emptySession(it) }
            }
            val names = (0 until count).map(::name)
            val repository = rig.repository()
            for (units in listOf(7, 256)) {
                val state = rig.sweep(units)
                assertEquals(SweepPhase.DONE, state.phase, "$context units=$units")
                assertEquals((count + malformed.size).toLong(), state.progress.sessions, "$context units=$units")
                assertEquals(3L, state.progress.receipts, context)
                if (malformed.isEmpty()) assertEquals(SweepStatus.CLEAN, state.status, context) else {
                    assertEquals(SweepStatus.INCOMPLETE, state.status, "$context units=$units")
                    assertTrue(state.totalFindings >= malformed.size, context)
                    assertTrue(state.findings.any { it.reason == IntegrityReason.SESSION_IDENTITY }, context)
                }
            }
            for (limit in listOf(1, 7, 256)) {
                if (limit == 1 && place != "page-end" && place != "none") continue
                val (seen, ending) = listing(repository, limit)
                // Whatever was listed is an exact prefix of the valid order: nothing repeated, skipped or rewritten.
                assertEquals(names.take(seen.size), seen, "$context limit=$limit")
                if (malformed.isEmpty()) {
                    assertNull(ending, context); assertEquals(count, seen.size, context)
                } else assertTrue(ending is HistoryResult.IntegrityFailure, "$context limit=$limit ended $ending")
            }
            val captured = repository.capture(request())
            val range = repository.storedRange(iexConfig.source)
            if (malformed.isEmpty()) {
                assertEquals(3, captured.value().snapshot.receiptCount, context)
                assertEquals(HistorySpan(stamp(0), stamp(120)), range.value(), context)
            } else {
                assertEquals(setOf(IntegrityReason.SESSION_IDENTITY), captured.findings().map { it.reason }.toSet(), context)
                assertTrue(range is HistoryResult.IntegrityFailure, "$context $range")
            }
        }
    }

    @Test fun `B6 pagination over 255 sessions never repeats, skips or hides a malformed identifier`() = pagination(255)
    @Test fun `B6 pagination over 256 sessions never repeats, skips or hides a malformed identifier`() = pagination(256)
    @Test fun `B6 pagination over 257 sessions never repeats, skips or hides a malformed identifier`() = pagination(257)
    @Test fun `B6 pagination over several pages never repeats, skips or hides a malformed identifier`() = pagination(700)

    @Test fun `B6 control three sessions of evidence beyond one page are all captured`() {
        val rig = beyondOnePage("three-of-three", "'0300'")
        val captured = rig.repository().capture(request()).value()
        assertEquals(3, captured.snapshot.receiptCount)
        assertEquals(listOf("Aé", "Z"), captured.snapshot.sessions.map { it.session.value })
        assertEquals(258, listing(rig.repository(), 256).first.size)
    }

    private fun HistoryRig.textColumns(table: String) = sql.query("SELECT name FROM pragma_table_info(?) WHERE type='TEXT'",
        listOf(table)).map { it.getValue("name")!! }

    @Test fun `B6 invalid bytes in any text column of any evidence table are refused and never CLEAN`() {
        var changed = 0
        for (table in listOf("ingest_sessions", "session_high_water", "raw_receipts", "canonical_revisions", "bar_lineage",
            "bar_quality_flags")) {
            val columns = rig("columns-$table").textColumns(table)
            assertTrue(columns.isNotEmpty(), table)
            for (column in columns) for (bytes in listOf("41FF", "41EDA080")) {
                val context = "$table.$column $bytes"
                val rig = rig("column-$table-$column-$bytes")
                rig.original(0, session = "A"); rig.original(1, session = "B"); rig.update(0, at = 200, session = "A")
                assertTrue(rig.repository().capture(request()) is HistoryResult.Complete, context)
                rig.tamper(table, "UPDATE $table SET $column=CAST(X'$bytes' AS TEXT) WHERE rowid=(SELECT MIN(rowid) FROM $table)")
                val before = rig.dump()
                val captured = rig.repository().capture(request())
                assertFalse(captured is HistoryResult.Complete, "$context captured $captured")
                for (units in listOf(1, 256)) {
                    val state = rig.sweep(units)
                    assertEquals(SweepPhase.DONE, state.phase, "$context units=$units")
                    assertFalse(state.passed, "$context units=$units ${state.status}")
                    assertTrue(state.totalFindings > 0, context)
                }
                assertEquals(before, rig.dump(), context)
                changed++
            }
        }
        assertTrue(changed > 60, "$changed")
    }

    @Test fun `B6 a stored dataset identifier that is not valid UTF-8 matches no requested identifier`() {
        // A converting driver reads these bytes as the replacement character the caller could legitimately ask for.
        val dataset = DatasetId("A�")
        val file = temp.resolve("dataset-identity.db")
        HistoryRig(temp, "dataset-identity", dataset).use { rig ->
            rig.original(0)
            val reader = rig.open(dataset)
            rig.tamper("market_metadata", "UPDATE market_metadata SET dataset_id=CAST(X'4180' AS TEXT)")
            assertEquals(MarketRead.Failed(MarketReaderFailure.INCOMPATIBLE_SCHEMA), reader.read { })
            assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.INCOMPATIBLE_SCHEMA),
                MarketDatasetReader.open(JdbcReadSource(file), dataset))
        }
    }

    /**
     * A V1 database in UTF-16, built from outside: since 3.a.7 (N13) the writing store refuses that encoding too, so it
     * can no longer create the fixture itself.
     */
    private fun utf16Database(name: String, dataset: DatasetId): java.nio.file.Path {
        val file = temp.resolve("$name.db")
        DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}").use { connection ->
            connection.createStatement().use {
                it.execute("PRAGMA encoding='UTF-16le'")
                MarketDatasetSchema.statements.forEach { statement -> it.execute(statement) }
                it.execute("INSERT INTO market_metadata VALUES(1,'${MarketDatasetSchema.FORMAT}',1,'${dataset.value}'," +
                    "'${MarketDatasetSchema.fingerprint}')")
                it.execute("PRAGMA user_version=1")
            }
        }
        return file
    }

    private fun writerRefusal(file: java.nio.file.Path, dataset: DatasetId) =
        storeError(MarketStorageError.INCOMPATIBLE_SCHEMA) { MarketDatasetStore.open(JdbcMarketConnection(file), dataset) }

    @Test fun `B6 a database whose stored text is not UTF-8 is refused`() {
        val file = utf16Database("utf16", historyDataset)
        val source = JdbcReadSource(file)
        JdbcMarketConnection(file).use {
            assertEquals("UTF-16le", it.query("PRAGMA encoding").single().values.single())
        }
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.INCOMPATIBLE_SCHEMA),
            MarketDatasetReader.open(source, historyDataset))
        assertEquals("ENCODING", writerRefusal(file, historyDataset).diagnostic)
    }

    @Test fun `B6 another encoding is refused even when its stored metadata bytes spell the expected text`() {
        // A UTF-16 database can hold characters whose bytes are exactly the expected UTF-8 text.
        val dataset = DatasetId("utf16-bytes1")
        val file = utf16Database("utf16-spelled", dataset)
        val expected = listOf("format" to MarketDatasetSchema.FORMAT, "dataset_id" to dataset.value,
            "schema_fingerprint" to MarketDatasetSchema.fingerprint)
        fun hex(value: String) = value.toByteArray(Charsets.UTF_8).joinToString("") { "%02X".format(it) }
        DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}").use { connection ->
            val triggers = MarketDatasetSchema.triggers.filter { it.value.contains(" ON market_metadata ") }
            connection.createStatement().use { s ->
                triggers.keys.forEach { s.execute("DROP TRIGGER $it") }
                try {
                    s.executeUpdate("UPDATE market_metadata SET " +
                        expected.joinToString { (column, value) -> "$column=CAST(X'${hex(value)}' AS TEXT)" })
                } finally { triggers.values.forEach { s.execute(it) } }
            }
        }
        JdbcMarketConnection(file).use { sql ->
            for ((column, value) in expected) {
                assertEquals(hex(value), sql.query("SELECT hex($column) AS stored FROM market_metadata").single()["stored"])
            }
        }
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.INCOMPATIBLE_SCHEMA),
            MarketDatasetReader.open(JdbcReadSource(file), dataset))
        assertEquals("ENCODING", writerRefusal(file, dataset).diagnostic)
    }

    @Test fun `B6 text is read exactly up to the byte bound and refused unloaded beyond it`() {
        val rig = rig("bound"); rig.original(0, session = "A")
        val within = "b".repeat(ExactColumns.MAX_TEXT_BYTES)
        val beyond = "c".repeat(ExactColumns.MAX_TEXT_BYTES + 1)
        // Two-byte characters: the bound counts bytes, not characters.
        val wide = "é".repeat(ExactColumns.MAX_TEXT_BYTES / 2 + 1)
        listOf(within, beyond, wide).forEach { rig.emptySession("'$it'") }
        val read = rig.open().read { view -> view.sessionScanIdentities() }
        val identities = (read as MarketRead.Success).value
        assertEquals(listOf("A" to true, within to true, "" to false, "" to false), identities)
        assertEquals(SweepStatus.INCOMPLETE, rig.sweep().status)
        assertEquals(2, rig.sweep().findings.count { it.reason == IntegrityReason.SESSION_IDENTITY })
        assertTrue(rig.repository().capture(request()) is HistoryResult.IntegrityFailure)
    }

    private fun MarketReadView.sessionScanIdentities(): List<Pair<String, Boolean>> {
        val found = mutableListOf<Pair<String, Boolean>>()
        val visited = HashSet<Long>()
        var after: Long? = null
        repeat(100) {
            val rows = sessionScan(after, 1)
            if (rows.isEmpty()) return found
            found += rows.single().item.sessionId to rows.single().item.textIdentity
            after = rows.single().anchor
            assertTrue(visited.add(rows.single().anchor), "the session scan did not advance after ${found.size} rows")
        }
        return fail("the session scan did not end within 100 rows")
    }

    @Test fun `B6 a receipt owned by no session refuses the capture and the stored range`() {
        for ((case, literal) in listOf("unregistered" to "'GHOST'", "invalid" to "CAST(X'4180' AS TEXT)")) {
            val rig = rig("unowned-$case"); rig.original(0, session = "A"); rig.write(quote(time = minuteText(0)), 125, "Q")
            rig.tamper("raw_receipts", "UPDATE raw_receipts SET session_id=$literal WHERE session_id='Q'")
            rig.tamper("session_high_water", "UPDATE session_high_water SET sequence=NULL WHERE session_id='Q'")
            val repository = rig.repository()
            assertEquals(listOf(IntegrityReason.FOREIGN_KEY), repository.capture(request()).findings().map { it.reason }, case)
            assertEquals(listOf(IntegrityReason.FOREIGN_KEY),
                repository.storedRange(iexConfig.source).findings().map { it.reason }, case)
            assertFalse(rig.sweep().passed, case)
        }
    }

    @Test fun `B6 a damaged receipt outside the requested range or source still refuses the capture`() {
        for (case in listOf("outside-range", "other-source")) {
            val rig = rig("damaged-$case"); rig.original(0, session = "A")
            if (case == "outside-range") rig.original(700, session = "D")
            else rig.write(bar(), 60, session = "D", config = testConfig)
            assertEquals(1, rig.repository().capture(request()).value().snapshot.receiptCount, case)
            rig.tamper("raw_receipts", "UPDATE raw_receipts SET canonical_symbol=CAST(X'4180' AS TEXT) WHERE session_id='D'")
            assertEquals(listOf(IntegrityReason.CORRUPT_RECEIPT),
                rig.repository().capture(request()).findings().map { it.reason }, case)
            assertFalse(rig.sweep().passed, case)
        }
    }

    @Test fun `B6 a captured snapshot never reloads as complete once its evidence was damaged`() {
        val changes = listOf("canonical_symbol=CAST(X'4180' AS TEXT)", "provider_event_id=CAST(X'41FF' AS TEXT)",
            "session_id=CAST(X'4180' AS TEXT)", "event_sec=987654321", "event_sec='zz'", "available_sec='zz'",
            "available_sec=987654321", "sequence=CAST(sequence AS BLOB)")
        for (change in changes) {
            val rig = rig("reload-${change.hashCode()}")
            rig.original(0, session = "A"); rig.original(1, session = "B")
            val repository = rig.repository()
            val captured = repository.capture(request()).value()
            assertEquals(captured.snapshot, repository.load(captured.snapshot).value().snapshot, change)
            rig.tamper("raw_receipts", "UPDATE raw_receipts SET $change WHERE session_id='B'")
            val reloaded = rig.repository().load(captured.snapshot)
            assertFalse(reloaded is HistoryResult.Complete, "$change reloaded $reloaded")
        }
    }

    @Test fun `N6 bounded reads and the stored range never leave out a receipt whose time column is mistyped`() {
        for (change in listOf("event_sec='zz'", "event_nano=CAST(event_nano AS BLOB)", "available_sec='zz'",
            "available_nano='zz'", "received_sec=CAST(received_sec AS BLOB)", "received_nano='zz'")) {
            val rig = rig("bounded-${change.hashCode()}")
            rig.original(0, session = "A"); rig.original(1, session = "B")
            val spec = rig.repository().capture(request()).value().snapshot.spec
            val repository = rig.repository()
            assertTrue(repository.receipts(spec) is HistoryResult.Complete, change)
            assertTrue(repository.barHistory(spec) is HistoryResult.Complete, change)
            assertTrue(repository.storedRange(iexConfig.source) is HistoryResult.Complete, change)
            rig.tamper("raw_receipts", "UPDATE raw_receipts SET $change WHERE session_id='B'")
            val after = rig.repository()
            for (result in listOf(after.receipts(spec), after.barHistory(spec), after.storedRange(iexConfig.source))) {
                assertFalse(result is HistoryResult.Complete || result is HistoryResult.Partial, "$change $result")
            }
        }
    }

    @Test fun `N7 deferred an altered availability time is not detected by the sweep but a pinned snapshot refuses it`() {
        val rig = rig("availability-time")
        rig.original(0, session = "A")
        rig.write(quote(time = minuteText(0)), 125, "Q")
        val captured = rig.repository().capture(request()).value()
        assertEquals(2, captured.snapshot.receiptCount)
        rig.tamper("raw_receipts", "UPDATE raw_receipts SET available_sec=5000 WHERE session_id='Q'")
        // Known limitation of fingerprint V1, pinned here so that closing it is a visible change.
        assertEquals(SweepStatus.CLEAN, rig.sweep().status)
        assertTrue(rig.store.verifyIntegrity().valid)
        assertEquals(1, rig.repository().capture(request(cutoff = stamp(4_999))).value().snapshot.receiptCount)
        val reloaded = rig.repository().load(captured.snapshot)
        assertFalse(reloaded is HistoryResult.Complete, "reloaded $reloaded")
    }

    @Test fun `N4 reproduction bar history ends over sequences stored with the wrong storage class`() {
        val rig = rig("blob-sequences"); rig.original(0, session = "A")
        rig.emptySession("'Z'")
        val template = MarketRowCodec.raw(event(bar(), receipt(0, 60, session = "Z")))
        val columns = template.keys.toList()
        DriverManager.getConnection("jdbc:sqlite:${rig.file.toAbsolutePath()}").use { connection ->
            val triggers = MarketDatasetSchema.triggers.filter { it.value.contains(" ON raw_receipts ") }
            connection.createStatement().use { s -> s.execute("PRAGMA ignore_check_constraints=ON")
                triggers.keys.forEach { s.execute("DROP TRIGGER $it") } }
            connection.autoCommit = false
            connection.prepareStatement("INSERT INTO raw_receipts (${columns.joinToString()}) VALUES (${columns.joinToString {
                if (it == "sequence") "CAST(? AS BLOB)" else "?" }})").use { insert ->
                for (index in 0 until 300) {
                    val row = MarketRowCodec.raw(event(bar(), receipt(index.toLong(), 60, session = "Z")))
                    columns.forEachIndexed { position, column -> insert.setString(position + 1, row[column]) }
                    insert.execute()
                }
            }
            connection.commit(); connection.autoCommit = true
            connection.createStatement().use { s -> triggers.values.forEach { s.execute(it) } }
        }
        val repository = rig.repository()
        val spec = repository.capture(request(sources = setOf(iexConfig.source))).let { captured ->
            (captured as? HistoryResult.Complete)?.value?.snapshot?.spec ?: DatasetSnapshotSpec(historyDataset,
                DatasetSchemaVersion(1), ParserVersion(1), CanonicalizationVersion(1), QualityPolicyVersion(4),
                DatasetSnapshotScope(setOf(iexConfig.source), setOf(rig.written.first().instrument),
                    listOf(IngestPosition(IngestSessionId("A"), IngestSequence(0)))),
                MarketTimeRange(stamp(0), stamp(36_000)), stamp(1_000_000))
        }
        var queries = 0
        rig.source.onQuery = { check(++queries < 2_000) { "the traversal does not end" } }
        val history = repository.barHistory(spec)
        rig.source.onQuery = null
        assertTrue(queries < 2_000, "queries=$queries result=$history")
    }
}
