package com.vela.android.lab.core.marketdataset.integrity

import com.vela.android.lab.core.marketdataset.domain.*

/** NATIVE: collected into this dataset. An imported dataset is never evidence for live use or learning. */
enum class DatasetOrigin { NATIVE, V1_IMPORT_EXPERIMENT }

/**
 * Full-envelope integrity, version full-envelope-v2. Three identities exist for a receipt and none replaces another:
 *
 * - content fingerprint (domain): the provider evidence, without receipt clocks or position. It recognizes repeats.
 * - receipt identity (domain): the receipt position only.
 * - envelope digest (here): everything stored about the receipt, inside the dataset it belongs to.
 *
 * Every field is framed with its byte length, so no two different records share a serialization. Numbers stay the exact
 * text received. A digest authenticates nothing by itself: it enters the commit ledger, and the ledger is only worth
 * what the trusted reference holding its head is worth.
 */
object FullEnvelope {
    const val VERSION = "full-envelope-v2"

    fun receipt(datasetId: DatasetId, event: RawMarketEventEnvelope): MarketFingerprint = MarketFingerprint.ofCanonical(
        record("$VERSION:receipt", datasetId.value, event.source.canonicalText(), event.instrument.canonicalText(),
            event.eventType.name, event.eventTime.canonicalText(), event.receivedAt.canonicalText(),
            event.availableAt.canonicalText(), event.ingestPosition.session.value,
            event.ingestPosition.sequence.value.toString(), event.schemaVersion.value.toString(),
            event.parserVersion.value.toString(), event.providerEventId?.value, event.eventIdentity.canonicalText(),
            event.payload.canonicalText()))

    /** The canonical text of a bar names its values, revision chain, quality flags and every receipt it cites. */
    fun revision(datasetId: DatasetId, bar: CanonicalMarketBar): MarketFingerprint = MarketFingerprint.ofCanonical(
        record("$VERSION:revision", datasetId.value, bar.revisionIdentity.hex, bar.canonicalText()))

    fun session(datasetId: DatasetId, session: IngestSessionId, source: MarketSourceIdentity): MarketFingerprint =
        MarketFingerprint.ofCanonical(record("$VERSION:session", datasetId.value, session.value, source.canonicalText()))

    fun sessionEvent(datasetId: DatasetId, session: IngestSessionId, number: Long, kind: String,
        claimedAt: MarketTimestamp, detail: String): MarketFingerprint = MarketFingerprint.ofCanonical(
        record("$VERSION:session-event", datasetId.value, session.value, number.toString(), kind,
            claimedAt.canonicalText(), detail))
}

/** The digests of the rows one operation adds, each kind in a fixed order that does not depend on storage. */
class LedgerContent(
    sessions: List<Pair<IngestSessionId, MarketFingerprint>>,
    receipts: List<Pair<IngestPosition, MarketFingerprint>>,
    revisions: List<Pair<MarketFingerprint, MarketFingerprint>>,
    events: List<Triple<IngestSessionId, Long, MarketFingerprint>>,
) {
    val sessionDigests: List<MarketFingerprint> = frozenList(sessions.sortedBy { it.first.value }.map { it.second })
    val receiptDigests: List<MarketFingerprint> = frozenList(receipts
        .sortedWith(compareBy({ it.first.session.value }, { it.first.sequence.value })).map { it.second })
    val revisionDigests: List<MarketFingerprint> = frozenList(revisions.sortedBy { it.first.hex }.map { it.second })
    val eventDigests: List<MarketFingerprint> =
        frozenList(events.sortedWith(compareBy({ it.first.value }, { it.second })).map { it.third })

    val digest: MarketFingerprint = digestOf(sessionDigests, receiptDigests, revisionDigests, eventDigests)

    val isEmpty: Boolean get() = sessionDigests.isEmpty() && receiptDigests.isEmpty() && revisionDigests.isEmpty() &&
        eventDigests.isEmpty()

    companion object {
        fun digestOf(sessions: List<MarketFingerprint>, receipts: List<MarketFingerprint>,
            revisions: List<MarketFingerprint>, events: List<MarketFingerprint>): MarketFingerprint {
            fun kind(name: String, digests: List<MarketFingerprint>) =
                record(name, digests.size.toString(), *digests.map { it.hex }.toTypedArray())
            return MarketFingerprint.ofCanonical(record("ledger-content-v1", kind("sessions", sessions),
                kind("receipts", receipts), kind("revisions", revisions), kind("events", events)))
        }
    }
}

/** What a committed operation did. */
enum class OperationKind { SESSION_START, EVIDENCE, SESSION_EVENT, SESSION_RECOVERY, IMPORT }

/**
 * The commit ledger chain, version ledger-v1. Every committed operation appends one entry whose head covers the head
 * before it, so the head of the newest entry covers the whole history: its rows, their order of arrival and their
 * number.
 */
object CommitLedger {
    const val VERSION = "ledger-v1"

    fun genesis(datasetId: DatasetId, format: String, schemaFingerprint: String, origin: DatasetOrigin): MarketFingerprint =
        MarketFingerprint.ofCanonical(record("$VERSION:genesis", datasetId.value, format, schemaFingerprint, origin.name))

    /** Deterministic: the same operation after the same history has the same identity. */
    fun operationId(datasetId: DatasetId, generation: Long, previousHead: MarketFingerprint, kind: OperationKind,
        content: MarketFingerprint): MarketFingerprint = MarketFingerprint.ofCanonical(
        record("$VERSION:operation", datasetId.value, generation.toString(), previousHead.hex, kind.name, content.hex))

    fun head(datasetId: DatasetId, generation: Long, kind: OperationKind, operationId: MarketFingerprint,
        previousHead: MarketFingerprint, content: MarketFingerprint, sessions: Long, receipts: Long, revisions: Long,
        events: Long): MarketFingerprint = MarketFingerprint.ofCanonical(record("$VERSION:entry", datasetId.value,
        generation.toString(), kind.name, operationId.hex, previousHead.hex, content.hex, sessions.toString(),
        receipts.toString(), revisions.toString(), events.toString()))
}
