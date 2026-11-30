package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import java.security.MessageDigest

/** What to capture. Instruments null: every instrument of these sources with evidence inside the bounds. */
data class SnapshotRequest(
    val sources: Set<MarketSourceIdentity>,
    val instruments: Set<MarketInstrumentIdentity>?,
    val eventTimeRange: MarketTimeRange,
    val availabilityCutoff: MarketTimestamp,
    val qualityPolicyVersion: QualityPolicyVersion,
    val schemaVersion: DatasetSchemaVersion,
    val parserVersion: ParserVersion,
    val canonicalizationVersion: CanonicalizationVersion,
)

/**
 * The trusted state a snapshot was captured from. Loading requires the trusted history to hold exactly this chain head
 * at this generation: later legitimate writes keep it, a rollback or another history does not.
 */
data class SnapshotAnchor(val generation: Long, val head: MarketFingerprint)

/** One included session and the last committed sequence that belongs to the snapshot. */
data class SnapshotSession(val session: IngestSessionId, val source: MarketSourceIdentity, val highWater: IngestSequence)

/**
 * Immutable manifest of one selection. Three identities are distinct: spec.specFingerprint names the bounds,
 * rawEvidenceDigest the selected receipts and canonicalDigest the bars reconstructed from them.
 *
 * It lives in memory only: this version neither persists nor parses it. It is a content identity, not a signature.
 */
class MarketSnapshot internal constructor(
    val spec: DatasetSnapshotSpec,
    val schemaFingerprint: String,
    sessions: List<SnapshotSession>,
    emptySessions: List<IngestSessionId>,
    val receiptCount: Int,
    val rawEvidenceDigest: MarketFingerprint,
    val barCount: Int,
    val canonicalDigest: MarketFingerprint,
    /** null for a dataset without a trusted reference (V1). */
    val anchor: SnapshotAnchor? = null,
) {
    /** The exact included session set, in the order that the raw digest uses. */
    val sessions: List<SnapshotSession> = frozenList(sessions.sortedBy { it.session.value })
    /** Sessions of the requested sources that had no receipt at capture. They stay excluded forever. */
    val emptySessions: List<IngestSessionId> = frozenList(emptySessions.sortedBy { it.value })

    /** A snapshot without an anchor has exactly the published V1 manifest. */
    fun manifestText(): String {
        val published = record("snapshot-manifest-v1", spec.canonicalText(), schemaFingerprint,
            record("sessions", *sessions.map {
                record("session", it.session.value, it.source.canonicalText(), it.highWater.value.toString())
            }.toTypedArray()),
            record("empty-sessions", *emptySessions.map { it.value }.toTypedArray()),
            receiptCount.toString(), rawEvidenceDigest.hex, barCount.toString(), canonicalDigest.hex)
        return if (anchor == null) published
        else record("anchored-snapshot-manifest-v1", published, anchor.generation.toString(), anchor.head.hex)
    }

    val manifestFingerprint: MarketFingerprint = MarketFingerprint.ofCanonical(manifestText())

    override fun equals(other: Any?): Boolean = other is MarketSnapshot && manifestFingerprint == other.manifestFingerprint
    override fun hashCode(): Int = manifestFingerprint.hashCode()
    override fun toString(): String = "MarketSnapshot(${manifestFingerprint.hex})"
}

/** SHA-256 over framed canonical items, fed one at a time so no selection has to be concatenated in memory. */
internal class HistoryDigest(tag: String) {
    private val sha = MessageDigest.getInstance("SHA-256")
    private var items = 0L

    init { feed(record(tag)) }

    /** Each item is a single framed field, so item boundaries cannot be confused. */
    fun add(item: String) { items++; feed(record("item", item)) }

    fun finish(): MarketFingerprint {
        feed(record("end", items.toString()))
        val digits = "0123456789abcdef"
        return MarketFingerprint(buildString(64) {
            sha.digest().forEach { byte -> val value = byte.toInt() and 255; append(digits[value ushr 4]); append(digits[value and 15]) }
        })
    }

    private fun feed(text: String) = sha.update(text.toByteArray(Charsets.UTF_8))
}

/** Digest order is the session order of the manifest and then the sequence. */
internal fun rawEvidenceDigest(datasetId: DatasetId, receipts: List<RawMarketEventEnvelope>): MarketFingerprint {
    val digest = HistoryDigest("snapshot-raw-evidence-v1")
    digest.add(datasetId.value)
    receipts.sortedWith(compareBy({ it.ingestPosition.session.value }, { it.ingestPosition.sequence.value }))
        .forEach { digest.add(it.canonicalEnvelopeText()) }
    return digest.finish()
}

internal val BAR_ORDER: Comparator<CanonicalMarketBar> = compareBy({ it.identity.instrument.canonicalText() },
    { it.identity.source.canonicalText() }, { it.identity.startTime }, { it.revision.number })

internal fun canonicalResultDigest(spec: DatasetSnapshotSpec, bars: List<CanonicalMarketBar>): MarketFingerprint {
    val digest = HistoryDigest("snapshot-canonical-v1")
    digest.add(spec.datasetId.value)
    digest.add(spec.schemaVersion.value.toString())
    digest.add(spec.canonicalizationVersion.value.toString())
    bars.sortedWith(BAR_ORDER).forEach { digest.add(it.canonicalText()) }
    return digest.finish()
}
