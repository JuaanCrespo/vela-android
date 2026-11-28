package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*

/**
 * Test-only. Writes the rows the 3.a.4 ingestor left when a batch held receipts later than its cutoff: every
 * receipt, but only the revisions visible at that cutoff. Production ingestion can no longer create this state,
 * so it goes through the low-level append. Returns the revisions written.
 */
internal fun legacyDeferredWrite(store: MarketDatasetStore, history: List<RawMarketEventEnvelope>,
    receipts: List<RawMarketEventEnvelope>, cutoff: MarketTimestamp): List<CanonicalMarketBar> {
    val canonical = MinuteBarCanonicalizer(iexConfig).canonicalize(history + receipts, cutoff)
    check(canonical.quarantine.isEmpty()) { "The old ingestor wrote nothing for a visibly invalid batch" }
    val ordered = receipts.sortedWith(compareBy({ it.ingestPosition.session.value }, { it.ingestPosition.sequence.value }))
    val registrations = ordered.map { IngestSessionRegistration(it.ingestPosition.session, it.source) }.distinct()
    store.append(MarketAppendBatch(registrations, ordered, canonical.bars))
    return canonical.bars
}
