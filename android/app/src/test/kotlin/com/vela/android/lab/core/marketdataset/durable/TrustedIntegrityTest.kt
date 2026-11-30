package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.7: audit findings N7, N11, N16 and N17 against the V2 trusted reference, and the states it distinguishes. Every
 * alteration is made from outside on a disposable database. Host evidence only: the reference store here is a file whose
 * only protection is file permissions.
 */
class TrustedIntegrityTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun collected(name: String): Pair<DurableRig, SnapshotHistory> {
        val rig = rig(name)
        rig.collectMixed(rig.create())
        val captured = rig.repository().capture(durableRequest()).value()
        return rig to captured
    }

    /** Every way of reading current or pinned evidence, and a new owner. None may answer. */
    private fun assertRefused(rig: DurableRig, earlier: SnapshotHistory, context: String,
        expected: Set<IntegrityReason> = setOf(IntegrityReason.TRUSTED_EVIDENCE_ALTERED)) {
        val repository = rig.repository()
        val spec = earlier.snapshot.spec
        val reads = linkedMapOf<String, HistoryResult<*>>(
            "sessions" to repository.sessions(), "instruments" to repository.instruments(),
            "storedRange" to repository.storedRange(iexConfig.source), "capture" to repository.capture(durableRequest()),
            "receipts" to repository.receipts(spec), "barHistory" to repository.barHistory(spec),
            "load" to repository.load(earlier.snapshot), "verifiedReceipts" to repository.verifiedReceipts(earlier.snapshot),
        )
        for ((name, result) in reads) {
            assertFalse(result.answered(), "$context: $name answered $result")
            assertTrue(result is HistoryResult.IntegrityFailure, "$context: $name $result")
            val reason = (result as HistoryResult.IntegrityFailure).findings.single().reason
            assertTrue(reason in expected, "$context: $name reported $reason")
        }
        val sweep = SemanticIntegritySweep(rig.reader()).start()
        assertFalse(sweep.answered(), "$context: sweep $sweep")
        rig.processDeath()
        val owner = rig.open()
        assertEquals(DurableState.INTEGRITY_VIOLATION, owner.status().state, context)
        assertNull(owner.status().storedReceipts, "$context: a violated dataset reports no count")
        assertNull(owner.records(), context)
        val start = rig.collector(owner).start(com.vela.android.lab.core.marketdataset.collector.CollectorSessionRequest(
            IngestSessionId("after"), iexConfig.source, iexConfig.assetClass, listOf("SPY")), stamp(2_000))
        assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY), start, context)
        rig.processDeath()
    }

    @Test fun `N7 every altered receipt or availability time is refused, cited by a revision or not`() {
        // Sequences: original bar, correcting update, quote, trade and a repeated update that created no revision.
        val receipts = listOf("original" to 0, "correction" to 1, "quote" to 2, "trade" to 3, "repeatedUpdate" to 4)
        val alterations = listOf("available_sec=available_sec+1", "available_sec=available_sec+3600",
            "available_nano=available_nano+1", "received_sec=received_sec-30", "received_sec=received_sec-1,received_nano=1")
        var detected = 0
        for ((kind, sequence) in receipts) for ((index, alteration) in alterations.withIndex()) {
            val context = "$kind: $alteration"
            val (rig, earlier) = collected("n7-$kind-$index")
            assertEquals(1, rig.damage("raw_receipts", "UPDATE raw_receipts SET $alteration WHERE sequence=$sequence"), context)
            assertRefused(rig, earlier, context)
            detected++
        }
        println("V2_N7_TIME_ALTERATIONS total=${receipts.size * alterations.size} detected=$detected")
        assertEquals(25, detected)
    }

    @Test fun `N11 a session removed completely, with its progress marker, is refused`() {
        val rig = rig("n11")
        val dataset = rig.create()
        rig.collectMixed(dataset, "S1")
        val collector = rig.collector(dataset)
        collector.begin("S2", 1_300)
        collector.store(rig, candle(21, "2.5"), 1_340)
        collector.stop(stamp(1_340))
        val earlier = rig.repository().capture(durableRequest()).value()
        removeSession(rig, "S2")
        assertTrue(rig.rows("pragma_foreign_key_check").isEmpty(), "no relationship is left broken")
        assertRefused(rig, earlier, "whole session", setOf(IntegrityReason.TRUSTED_EVIDENCE_MISSING,
            IntegrityReason.TRUSTED_EVIDENCE_ALTERED))
    }

    @Test fun `N11 removing the ledger entries as well leaves a history the reference does not hold`() {
        val rig = rig("n11-truncated")
        val dataset = rig.create()
        rig.collectMixed(dataset, "S1")
        val before = rig.reference().anchor.generation
        val collector = rig.collector(dataset)
        collector.begin("S2", 1_300)
        collector.store(rig, candle(21, "2.5"), 1_340)
        collector.stop(stamp(1_340))
        val earlier = rig.repository().capture(durableRequest()).value()
        removeSession(rig, "S2")
        rig.damage("commit_ledger", "DELETE FROM commit_ledger WHERE generation>$before")
        assertRefused(rig, earlier, "session and ledger tail", setOf(IntegrityReason.TRUSTED_ROLLBACK))
    }

    @Test fun `N16 removing the tail of a session or a correction is refused even with the ledger rebuilt`() {
        val cases = listOf("tail" to listOf(5), "correction" to listOf(1, 2, 3, 4, 5))
        for ((label, sequences) in cases) for (forged in listOf(false, true)) {
            val context = "$label forged=$forged"
            val (rig, earlier) = collected("n16-$label-$forged")
            removeReceipts(rig, "S1", sequences)
            if (forged) forgeLedger(rig)
            // A rebuilt ledger that drops emptied operations ends before the reference: reported as a rollback.
            assertRefused(rig, earlier, context, setOf(IntegrityReason.TRUSTED_EVIDENCE_MISSING,
                IntegrityReason.TRUSTED_EVIDENCE_ALTERED) +
                (if (forged) setOf(IntegrityReason.TRUSTED_ROLLBACK) else emptySet()))
        }
    }

    /** The quote is cited by no revision; every fingerprint stored beside it is recomputed from the new content. */
    private fun rewriteQuote(rig: DurableRig) {
        val stored = rig.rows("raw_receipts", "WHERE session_id='S1' AND sequence=2").single()
        val event = MarketRowCodec.raw(stored.filterKeys { it != "generation" && it != "envelope_fp" })
        val other = event.copy(payload = RawMarketPayload.Quote(RawMarketDecimal("7"), RawMarketDecimal("8")))
        val row = LinkedHashMap(MarketRowCodec.raw(other))
        row["envelope_fp"] = FullEnvelope.receipt(rig.datasetId, other).hex
        val sets = row.entries.joinToString(",") { (key, value) ->
            "$key=" + (value?.let { if (isInteger(key)) it else "'" + it.replace("'", "''") + "'" } ?: "NULL")
        }
        assertEquals(1, rig.damage("raw_receipts", "UPDATE raw_receipts SET $sets WHERE session_id='S1' AND sequence=2"))
    }

    private fun isInteger(column: String) = column.endsWith("_sec") || column.endsWith("_nano") ||
        column in setOf("sequence", "parser_version", "dataset_schema_version", "trade_count")

    @Test fun `N16 an uncited receipt rewritten with all its fingerprints recomputed is refused`() {
        for (forged in listOf(false, true)) {
            val (rig, earlier) = collected("rewrite-$forged")
            rewriteQuote(rig)
            if (forged) forgeLedger(rig)
            assertRefused(rig, earlier, "rewrite forged=$forged")
        }
    }

    @Test fun `N17 the source of a session without receipts cannot change`() {
        for (change in listOf("provider='OTHER'", "feed='TEST'", "source_class='SYNTHETIC'")) {
            for (forged in listOf(false, true)) {
                val rig = rig("n17-${change.substringBefore('=')}-$forged")
                val dataset = rig.create()
                rig.collectMixed(dataset, "S1")
                val empty = rig.collector(dataset)
                empty.begin("E", 1_300)
                assertTrue(empty.stop(stamp(1_300)).recorded)
                val earlier = rig.repository().capture(durableRequest()).value()
                assertEquals(listOf("E"), earlier.snapshot.emptySessions.map { it.value })
                assertEquals(1, rig.damage("ingest_sessions", "UPDATE ingest_sessions SET $change WHERE session_id='E'"))
                if (forged) forgeLedger(rig)
                assertRefused(rig, earlier, "$change forged=$forged")
            }
        }
    }

    @Test fun `a changed session event or ledger entry is refused`() {
        val damages = listOf("session_events" to "UPDATE session_events SET claimed_sec=claimed_sec+1 WHERE event_number=0",
            "session_events" to "UPDATE session_events SET detail=detail||' ' WHERE event_number=1",
            "session_events" to "UPDATE session_events SET kind='STOPPED' WHERE event_number=1",
            "commit_ledger" to "UPDATE commit_ledger SET operation_kind='IMPORT' WHERE generation=2",
            "commit_ledger" to "UPDATE commit_ledger SET receipt_rows=receipt_rows+1 WHERE generation=2",
            "market_metadata" to "UPDATE market_metadata SET origin='V1_IMPORT_EXPERIMENT'",
            "raw_receipts" to "UPDATE raw_receipts SET generation=generation+1 WHERE sequence=0",
            "canonical_revisions" to "UPDATE canonical_revisions SET envelope_fp=content_fp",
            "bar_quality_flags" to "INSERT INTO bar_quality_flags SELECT revision_id,'PARTIAL' FROM canonical_revisions LIMIT 1",
            "raw_receipts" to "UPDATE raw_receipts SET canonical_symbol=CAST(canonical_symbol AS BLOB) WHERE sequence=2",
            "raw_receipts" to "UPDATE raw_receipts SET bid=CAST(X'31FF' AS TEXT) WHERE sequence=2")
        for ((index, damage) in damages.withIndex()) {
            val (rig, earlier) = collected("meta-$index")
            assertTrue(rig.damage(damage.first, damage.second) > 0, damage.second)
            assertRefused(rig, earlier, damage.second, setOf(IntegrityReason.TRUSTED_EVIDENCE_ALTERED,
                IntegrityReason.TRUSTED_EVIDENCE_MISSING))
        }
    }

    @Test fun `a legitimate append keeps an earlier snapshot valid and bound to the same content`() {
        val (rig, earlier) = collected("append")
        rig.processDeath()
        val dataset = rig.open()
        val collector = rig.collector(dataset)
        collector.begin("S2", 1_300)
        collector.store(rig, candle(17, "2.75", "u"), 1_340)
        collector.store(rig, quote(time = minuteText(21)), 1_345)
        collector.stop(stamp(1_345))
        val repository = rig.repository()
        val reloaded = repository.load(earlier.snapshot).value()
        assertEquals(earlier.evidence, reloaded.evidence)
        assertEquals(earlier.bars, reloaded.bars)
        assertEquals(ReadGuarantee.VERIFIED_SNAPSHOT, reloaded.guarantee)
        // The earlier state is a valid historical version, extended by the later operations.
        assertEquals(0L, earlier.appendedSince)
        assertEquals(rig.reference().anchor.generation - checkNotNull(earlier.snapshot.anchor).generation,
            reloaded.appendedSince)
        assertTrue(reloaded.appendedSince!! >= 4)
        repository.verified { context ->
            assertEquals(rig.reference().anchor, context.trustedState!!.let { ReferenceAnchor(it.generation, it.head) })
            assertEquals(2, context.identity.databaseVersion)
        }.value()
        val current = repository.capture(durableRequest()).value()
        assertNotEquals(earlier.snapshot.manifestFingerprint, current.snapshot.manifestFingerprint)
        assertTrue(checkNotNull(current.snapshot.anchor).generation > checkNotNull(earlier.snapshot.anchor).generation)
        assertEquals(SweepStatus.CLEAN, SemanticIntegritySweep(rig.reader()).run(1_000).value().status)
    }

    @Test fun `restoring an older database is reported as a rollback`() {
        val rig = rig("rollback")
        val dataset = rig.create()
        rig.collectMixed(dataset, "S1")
        val older = rig.repository().capture(durableRequest()).value()
        rig.processDeath()
        val copy = Files.copy(rig.storage.file, rig.root.resolve("older.db"))
        val owner = rig.open()
        val collector = rig.collector(owner)
        collector.begin("S2", 1_300)
        collector.store(rig, candle(21), 1_340)
        collector.stop(stamp(1_340))
        val newer = rig.repository().capture(durableRequest()).value()
        rig.processDeath()
        Files.copy(copy, rig.storage.file, REPLACE_EXISTING)
        assertRefused(rig, newer, "older database", setOf(IntegrityReason.TRUSTED_ROLLBACK))
        assertRefused(rig, older, "older database, older snapshot", setOf(IntegrityReason.TRUSTED_ROLLBACK))
    }

    @Test fun `replacing the database with another history of the same dataset is refused`() {
        val (rig, earlier) = collected("replaced")
        val other = rig("replacement")
        val dataset = other.create()
        val collector = other.collector(dataset)
        for (index in 0 until 8) {
            collector.begin("T$index", 1_000L + index * 100)
            collector.store(other, candle(17L + index, "2.25"), 1_090L + index * 100)
            collector.stop(stamp(1_090L + index * 100))
        }
        rig.processDeath(); other.processDeath()
        Files.copy(other.storage.file, rig.storage.file, REPLACE_EXISTING)
        assertRefused(rig, earlier, "replaced database")
    }

    @Test fun `a stale reference restored over a newer database makes it unverifiable`() {
        val rig = rig("stale")
        val dataset = rig.create()
        rig.collectMixed(dataset, "S1")
        val reference = rig.references.file
        val stale = Files.readAllBytes(reference)
        val collector = rig.collector(dataset)
        collector.begin("S2", 1_300)
        collector.store(rig, candle(21), 1_340)
        collector.stop(stamp(1_340))
        val earlier = rig.repository().capture(durableRequest()).value()
        val liveReader = rig.repository()
        assertTrue(liveReader.sessions().answered())
        Files.write(reference, stale)
        // The same reader saw a later version of the reference, so it knows this one went back.
        assertEquals(IntegrityReason.TRUSTED_ROLLBACK, (liveReader.sessions() as HistoryResult.IntegrityFailure).findings.single().reason)
        // A new process cannot know that, but the data is ahead of what the reference announces.
        rig.processDeath()
        val fresh = rig.repository()
        fresh.load(earlier.snapshot).assertUnavailable(HistoryUnavailableReason.UNVERIFIABLE_INTEGRITY)
        fresh.sessions().assertUnavailable(HistoryUnavailableReason.UNVERIFIABLE_INTEGRITY)
        rig.processDeath()
        val owner = rig.open()
        assertEquals(DurableState.INTEGRITY_VIOLATION, owner.status().state)
        assertEquals(MarketTrustFailure.UNVERIFIABLE, owner.status().violation)
    }

    @Test fun `without a reference nothing is trusted and nothing is created from the database`() {
        val (rig, earlier) = collected("missing")
        rig.processDeath()
        Files.delete(rig.references.file)
        val repository = rig.repository()
        repository.sessions().assertUnavailable(HistoryUnavailableReason.UNVERIFIABLE_INTEGRITY)
        repository.load(earlier.snapshot).assertUnavailable(HistoryUnavailableReason.UNVERIFIABLE_INTEGRITY)
        assertEquals(DurableOpen.Refused(DurableRefusal.REFERENCE_MISSING), rig.tryOpen())
        assertEquals(DurableOpen.Refused(DurableRefusal.REFERENCE_MISSING),
            DurableDataset.create(rig.storage, rig.references, rig.lock(), rig.datasetId))
        assertEquals(ReferenceLoad.Missing, rig.references.load(), "no reference was made from the database")
    }

    @Test fun `a damaged or foreign reference makes the dataset unverifiable`() {
        val (rig, earlier) = collected("damaged-reference")
        rig.processDeath()
        val original = Files.readAllBytes(rig.references.file)
        val variants = linkedMapOf(
            "truncated" to original.copyOf(original.size / 2),
            "empty" to ByteArray(0),
            "one byte changed" to original.copyOf().also { it[60] = (it[60] + 1).toByte() },
            "appended" to original + "x".toByteArray())
        for ((label, bytes) in variants) {
            Files.write(rig.references.file, bytes)
            rig.repository().capture(durableRequest()).assertUnavailable(HistoryUnavailableReason.UNVERIFIABLE_INTEGRITY)
            assertEquals(DurableOpen.Refused(DurableRefusal.REFERENCE_UNUSABLE), rig.tryOpen(), label)
            rig.processDeath()
        }
        Files.write(rig.references.file, original)
        assertTrue(rig.repository().load(earlier.snapshot).answered(), "the genuine record is accepted again")
    }

    @Test fun `a missing database beside a reference is a loss, not an empty dataset`() {
        val (rig, _) = collected("lost")
        rig.processDeath()
        Files.delete(rig.storage.file)
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.MISSING),
            DurableDataset.openReader(rig.storage, rig.references, rig.datasetId))
        assertEquals(DurableOpen.Refused(DurableRefusal.DATABASE_MISSING), rig.tryOpen())
        assertEquals(DurableOpen.Refused(DurableRefusal.ALREADY_EXISTS),
            DurableDataset.create(rig.storage, rig.references, rig.lock(), rig.datasetId))
        assertFalse(Files.exists(rig.storage.file), "nothing created it")
    }

    /**
     * The limit of the threat model, recorded rather than hidden: whoever can rewrite the reference together with the
     * database, or restore both to an earlier pair, is not detected by anything in the dataset.
     */
    @Test fun `limit - a database and reference restored together to an earlier pair verify`() {
        val rig = rig("pair")
        val dataset = rig.create()
        rig.collectMixed(dataset, "S1")
        rig.processDeath()
        val database = Files.copy(rig.storage.file, rig.root.resolve("pair.db"))
        val reference = Files.readAllBytes(rig.references.file)
        val owner = rig.open()
        val collector = rig.collector(owner)
        collector.begin("S2", 1_300)
        collector.store(rig, candle(21), 1_340)
        collector.stop(stamp(1_340))
        rig.processDeath()
        Files.copy(database, rig.storage.file, REPLACE_EXISTING)
        Files.write(rig.references.file, reference)
        assertEquals(DurableState.READY, rig.open().status().state)
        assertEquals(6L, rig.count("raw_receipts"))
    }

    @Test fun `limit - a rebuilt history passes only with a reference rewritten to match it`() {
        val (rig, _) = collected("forged-pair")
        rig.processDeath()
        rewriteQuote(rig)
        val head = forgeLedger(rig)
        val genuine = rig.reference()
        assertEquals(DurableState.INTEGRITY_VIOLATION, rig.open().status().state)
        rig.processDeath()
        // Only someone who can write the trusted record can do this. It shows the rebuilt ledger is internally exact.
        val owned = rig.reference()
        assertEquals(ReferenceWrite.WRITTEN, rig.references.replace(owned, owned.next(
            anchor = ReferenceAnchor(genuine.anchor.generation, head))))
        assertEquals(DurableState.READY, rig.open().status().state)
    }

    private fun removeReceipts(rig: DurableRig, session: String, sequences: List<Int>) {
        val chosen = sequences.joinToString(",")
        val revisions = rig.rows("bar_lineage", "WHERE session_id='$session' AND sequence IN ($chosen)")
            .map { it.getValue("revision_id") }.distinct()
        // Later revisions of the same minute fall with the one they follow.
        for (id in revisions.reversed()) for (table in listOf("bar_quality_flags", "bar_lineage", "canonical_revisions")) {
            rig.damage(table, "DELETE FROM $table WHERE revision_id='$id'")
        }
        assertEquals(sequences.size, rig.damage("raw_receipts",
            "DELETE FROM raw_receipts WHERE session_id='$session' AND sequence IN ($chosen)"))
        val left = rig.rows("raw_receipts", "WHERE session_id='$session'").size
        rig.damage("session_high_water",
            "UPDATE session_high_water SET sequence=${if (left == 0) "NULL" else "${left - 1}"} WHERE session_id='$session'")
    }

    private fun removeSession(rig: DurableRig, session: String) {
        val count = rig.rows("raw_receipts", "WHERE session_id='$session'").size
        removeReceipts(rig, session, (0 until count).toList())
        for (table in listOf("session_events", "session_high_water", "ingest_sessions")) {
            rig.damage(table, "DELETE FROM $table WHERE session_id='$session'")
        }
    }

    /**
     * Rebuilds every envelope digest and the whole ledger chain from the rows now stored, as an attacker with write
     * access to the database could. Empty generations are dropped and the rest renumbered. Returns the new head.
     */
    private fun forgeLedger(rig: DurableRig): MarketFingerprint {
        fun strip(row: Map<String, String?>) = row.filterKeys { it != "generation" && it != "envelope_fp" }
        val receipts = rig.rows("raw_receipts").associate { row -> MarketRowCodec.raw(strip(row)).let { it.ingestPosition to (row to it) } }
        val revisions = rig.rows("canonical_revisions").map { row ->
            val id = row.getValue("revision_id")!!
            val references = rig.rows("bar_lineage", "WHERE revision_id='$id' ORDER BY session_id,sequence").map {
                receipts.getValue(IngestPosition(IngestSessionId(it.getValue("session_id")!!),
                    IngestSequence(it.getValue("sequence")!!.toLong()))).second.reference()
            }
            val flags = rig.rows("bar_quality_flags", "WHERE revision_id='$id' ORDER BY flag")
                .map { BarQualityFlag.valueOf(it.getValue("flag")!!) }
            row to MarketRowCodec.bar(strip(row), BarEvidence(references, flags))
        }
        val sessions = rig.rows("ingest_sessions")
        val events = rig.rows("session_events")
        val dataset = rig.datasetId
        var head = CommitLedger.genesis(dataset, MarketDatasetSchemaV2.FORMAT, MarketDatasetSchemaV2.fingerprint,
            DatasetOrigin.NATIVE)
        var generation = 0L
        val ledger = rig.rows("commit_ledger", "ORDER BY generation")
        val statements = mutableListOf<Pair<String, String>>()
        for (entry in ledger) {
            val old = entry.getValue("generation")
            val sessionRows = sessions.filter { it["generation"] == old }.map {
                val id = IngestSessionId(it.getValue("session_id")!!)
                id to FullEnvelope.session(dataset, id, MarketRowCodec.source(it))
            }
            val receiptRows = receipts.values.filter { it.first["generation"] == old }.map {
                it.second.ingestPosition to FullEnvelope.receipt(dataset, it.second)
            }
            val revisionRows = revisions.filter { it.first["generation"] == old }.map {
                it.second.revisionIdentity to FullEnvelope.revision(dataset, it.second)
            }
            val eventRows = events.filter { it["generation"] == old }.map {
                val id = IngestSessionId(it.getValue("session_id")!!)
                val number = it.getValue("event_number")!!.toLong()
                Triple(id, number, FullEnvelope.sessionEvent(dataset, id, number, it.getValue("kind")!!,
                    MarketTimestamp(it.getValue("claimed_sec")!!.toLong(), it.getValue("claimed_nano")!!.toInt()),
                    it.getValue("detail")!!))
            }
            val content = LedgerContent(sessionRows, receiptRows, revisionRows, eventRows)
            if (content.isEmpty) { statements += "commit_ledger" to "DELETE FROM commit_ledger WHERE generation=$old"; continue }
            generation++
            for ((position, digest) in receiptRows) statements += "raw_receipts" to
                "UPDATE raw_receipts SET envelope_fp='${digest.hex}',generation=$generation WHERE session_id='${position.session.value}' AND sequence=${position.sequence.value}"
            for ((id, digest) in revisionRows) statements += "canonical_revisions" to
                "UPDATE canonical_revisions SET envelope_fp='${digest.hex}',generation=$generation WHERE revision_id='${id.hex}'"
            for ((id, _) in sessionRows) statements += "ingest_sessions" to
                "UPDATE ingest_sessions SET generation=$generation WHERE session_id='${id.value}'"
            for ((id, number, digest) in eventRows) statements += "session_events" to
                "UPDATE session_events SET envelope_fp='${digest.hex}',generation=$generation WHERE session_id='${id.value}' AND event_number=$number"
            val kind = OperationKind.valueOf(entry.getValue("operation_kind")!!)
            val operation = CommitLedger.operationId(dataset, generation, head, kind, content.digest)
            val next = CommitLedger.head(dataset, generation, kind, operation, head, content.digest,
                content.sessionDigests.size.toLong(), content.receiptDigests.size.toLong(),
                content.revisionDigests.size.toLong(), content.eventDigests.size.toLong())
            statements += "commit_ledger" to "UPDATE commit_ledger SET generation=$generation,operation_id='${operation.hex}'," +
                "previous_head='${head.hex}',content_digest='${content.digest.hex}',session_rows=${content.sessionDigests.size}," +
                "receipt_rows=${content.receiptDigests.size},revision_rows=${content.revisionDigests.size}," +
                "event_rows=${content.eventDigests.size},head='${next.hex}' WHERE generation=$old"
            head = next
        }
        for ((table, statement) in statements) rig.damage(table, statement)
        return head
    }
}
