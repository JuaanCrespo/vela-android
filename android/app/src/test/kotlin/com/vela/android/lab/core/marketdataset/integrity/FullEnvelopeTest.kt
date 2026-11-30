package com.vela.android.lab.core.marketdataset.integrity

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** 3.a.7: the full envelope covers every stored field, and the ledger chain covers every digest and count. */
class FullEnvelopeTest {
    private val dataset = DatasetId("envelope")
    private val base: RawMarketEventEnvelope = event(quote(bid = "1.0", ask = "2.00"), receipt(3, 60, 70))

    @Test fun `every field of a receipt changes its envelope digest`() {
        val digest = FullEnvelope.receipt(dataset, base)
        val other = MarketSourceIdentity(MarketProviderId.ALPACA, MarketFeedId.TEST, MarketSourceClass.SYNTHETIC)
        val variants = linkedMapOf(
            "receivedAt seconds" to base.copy(receivedAt = stamp(59)),
            "receivedAt nanos" to base.copy(receivedAt = stamp(60, 1)),
            "availableAt seconds" to base.copy(availableAt = stamp(71)),
            "availableAt nanos" to base.copy(availableAt = stamp(70, 1)),
            "eventTime" to base.copy(eventTime = stamp(0, 1)),
            "session" to base.copy(ingestPosition = IngestPosition(IngestSessionId("B"), IngestSequence(3))),
            "sequence" to base.copy(ingestPosition = IngestPosition(IngestSessionId("A"), IngestSequence(4))),
            "schema version" to base.copy(schemaVersion = DatasetSchemaVersion(2)),
            "parser version" to base.copy(parserVersion = ParserVersion(2)),
            "provider id" to base.copy(providerEventId = ProviderEventId("1")),
            "instrument symbol" to base.copy(instrument = base.instrument.copy(providerSymbol = ProviderMarketSymbol("spy"))),
            "source" to base.copy(source = other, instrument = base.instrument.copy(provider = other.provider, feed = other.feed,
                assetClass = DatasetAssetClass.SYNTHETIC)),
            "decimal scale" to base.copy(payload = RawMarketPayload.Quote(RawMarketDecimal("1.00"), RawMarketDecimal("2.00"))),
            "optional size" to base.copy(payload = RawMarketPayload.Quote(RawMarketDecimal("1.0"), RawMarketDecimal("2.00"),
                RawMarketDecimal("1"))),
            "event type" to base.copy(payload = RawMarketPayload.Trade(RawMarketDecimal("1.0"), RawMarketDecimal("2.00"))),
        )
        val digests = variants.mapValues { FullEnvelope.receipt(dataset, it.value) }
        digests.forEach { (name, value) -> assertNotEquals(digest, value, name) }
        assertEquals(digests.size, digests.values.distinct().size)
        assertNotEquals(digest, FullEnvelope.receipt(DatasetId("envelope2"), base), "dataset identity")
        assertEquals(digest, FullEnvelope.receipt(dataset, base.copy()))
    }

    @Test fun `the three identities keep their separate meanings`() {
        val later = base.copy(receivedAt = stamp(80), availableAt = stamp(90))
        assertEquals(base.contentFingerprint, later.contentFingerprint, "content ignores receipt clocks")
        assertEquals(base.receiptIdentity, later.receiptIdentity, "receipt identity is the position")
        assertNotEquals(FullEnvelope.receipt(dataset, base), FullEnvelope.receipt(dataset, later))
        val elsewhere = base.copy(ingestPosition = IngestPosition(IngestSessionId("A"), IngestSequence(4)))
        assertEquals(base.contentFingerprint, elsewhere.contentFingerprint)
        assertNotEquals(base.receiptIdentity, elsewhere.receiptIdentity)
    }

    @Test fun `sessions, events and revisions are covered in full`() {
        val session = IngestSessionId("A")
        val digests = listOf(
            FullEnvelope.session(dataset, session, base.source),
            FullEnvelope.session(dataset, IngestSessionId("B"), base.source),
            FullEnvelope.session(dataset, session, base.source.copy(sourceClass = MarketSourceClass.UNKNOWN)),
            FullEnvelope.sessionEvent(dataset, session, 0, "STARTED", stamp(1), "x"),
            FullEnvelope.sessionEvent(dataset, session, 1, "STARTED", stamp(1), "x"),
            FullEnvelope.sessionEvent(dataset, session, 0, "STOPPED", stamp(1), "x"),
            FullEnvelope.sessionEvent(dataset, session, 0, "STARTED", stamp(2), "x"),
            FullEnvelope.sessionEvent(dataset, session, 0, "STARTED", stamp(1), "y"),
            // Framing: moving a character between neighbouring fields changes the digest.
            FullEnvelope.sessionEvent(dataset, IngestSessionId("A0"), 0, "STARTED", stamp(1), "x"),
        )
        assertEquals(digests.size, digests.distinct().size)
    }

    private fun content(receipts: List<Pair<IngestPosition, MarketFingerprint>>) =
        LedgerContent(emptyList(), receipts, emptyList(), emptyList())

    @Test fun `ledger content is independent of the order rows are read in, and the head covers everything`() {
        val one = IngestPosition(IngestSessionId("A"), IngestSequence(2)) to MarketFingerprint.ofCanonical("one")
        val two = IngestPosition(IngestSessionId("A"), IngestSequence(10)) to MarketFingerprint.ofCanonical("two")
        assertEquals(content(listOf(one, two)).digest, content(listOf(two, one)).digest)
        assertNotEquals(content(listOf(one, two)).digest, content(listOf(one)).digest)
        assertNotEquals(content(listOf(one)).digest, LedgerContent(emptyList(), emptyList(),
            listOf(one.second to one.second), emptyList()).digest, "the kind of row is part of the content")
        assertTrue(content(emptyList()).isEmpty)
        val previous = MarketFingerprint.ofCanonical("previous")
        val digest = content(listOf(one)).digest
        fun head(id: DatasetId = dataset, generation: Long = 1, kind: OperationKind = OperationKind.EVIDENCE,
            operation: MarketFingerprint = previous, before: MarketFingerprint = previous, body: MarketFingerprint = digest,
            sessions: Long = 0, receipts: Long = 1, revisions: Long = 0, events: Long = 0) =
            CommitLedger.head(id, generation, kind, operation, before, body, sessions, receipts, revisions, events)
        val heads = listOf(head(), head(id = DatasetId("other")), head(generation = 2), head(kind = OperationKind.IMPORT),
            head(operation = digest), head(before = digest), head(body = previous), head(sessions = 1), head(receipts = 2),
            head(revisions = 1), head(events = 1))
        assertEquals(heads.size, heads.distinct().size)
        val genesis = listOf(CommitLedger.genesis(dataset, "F", "s", DatasetOrigin.NATIVE),
            CommitLedger.genesis(dataset, "F", "s", DatasetOrigin.V1_IMPORT_EXPERIMENT),
            CommitLedger.genesis(DatasetId("other"), "F", "s", DatasetOrigin.NATIVE),
            CommitLedger.genesis(dataset, "G", "s", DatasetOrigin.NATIVE),
            CommitLedger.genesis(dataset, "F", "t", DatasetOrigin.NATIVE))
        assertEquals(genesis.size, genesis.distinct().size)
    }
}
