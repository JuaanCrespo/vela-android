package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.TimeAdmission
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.EvidenceAdmissionRules.IncomingBar
import com.vela.android.lab.core.marketdataset.ingestion.EvidenceAdmissionRules.MinuteHistory
import com.vela.android.lab.core.marketdataset.integrity.OperationKind
import com.vela.android.lab.core.marketdataset.storage.*

/** Receipts one durable batch may commit. */
internal const val MAX_DURABLE_BATCH_RECEIPTS = 500

/**
 * The validated writer of one durable dataset. It keeps no history between calls: each batch loads, inside one fenced
 * read transaction, the committed receipts and revisions of the minutes it touches, so its memory does not grow with the
 * dataset and nothing old is dropped to make room. A logical minute holding more than the canonical bound of receipts is
 * refused, never truncated.
 *
 * The admission rules are those of the offline writer, applied delivery by delivery against what is stored plus the
 * accepted deliveries before it; availability may not precede anything committed in the whole dataset, whoever wrote it.
 * Accepted deliveries are committed together through the dataset's commit protocol. After an unknown outcome the dataset
 * refuses every write, from this writer or any other, until it is reconciled.
 */
class DurableEvidenceWriter internal constructor(
    private val dataset: DurableDataset,
    override val config: DatasetAdapterConfig,
    private val admission: TimeAdmission,
    override val maxBatchReceipts: Int = MAX_DURABLE_BATCH_RECEIPTS,
) : BatchEvidenceWriter {
    private val parser = AlpacaDatasetParser(config)
    private val canonicalizer = MinuteBarCanonicalizer(config)

    init { require(maxBatchReceipts in 1..MAX_DURABLE_BATCH_RECEIPTS) }

    private class Found(val registered: Boolean)

    private class Plan(val results: Array<EvidenceWriteResult?>, val accepted: List<Pair<Int, List<AcknowledgedReceipt>>>,
        val receipts: List<RawMarketEventEnvelope>, val revisions: List<CanonicalMarketBar>)

    override fun sessionAvailability(session: IngestSessionId): SessionAvailability {
        when (dataset.status().state) {
            DurableState.READY -> Unit
            DurableState.CLOSED -> return SessionAvailability.UNAVAILABLE
            else -> return SessionAvailability.RECONCILIATION_REQUIRED
        }
        val found = try {
            dataset.plan { store ->
                Found(store.strictRows("ingest_sessions", "WHERE session_id=?", listOf(session.value)).isNotEmpty())
            }
        } catch (_: MarketStorageException) { null }
        return when {
            found == null -> SessionAvailability.UNAVAILABLE
            found.registered -> SessionAvailability.ALREADY_PERSISTED
            else -> SessionAvailability.UNUSED
        }
    }

    override fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp): FrameInspection =
        EvidenceAdmissionRules.inspect(parser, text, receivedAt, availableAt)

    override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
        receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult =
        writeBatch(session, firstSequence, listOf(EvidenceDelivery(inputOrdinal, text, receivedAt, availableAt))).single()
            ?: EvidenceWriteResult.Rejected(EvidenceRejection.STORAGE_FAILURE)

    override fun writeBatch(session: IngestSessionId, firstSequence: IngestSequence,
        deliveries: List<EvidenceDelivery>): List<EvidenceWriteResult?> {
        if (deliveries.isEmpty()) return emptyList()
        fun refused(rejection: EvidenceRejection): List<EvidenceWriteResult?> =
            // A refusal that ends the session leaves the rest unattempted; another refuses each delivery.
            deliveries.indices.map { if (it == 0 || !rejection.endsSession) EvidenceWriteResult.Rejected(rejection) else null }
        if (dataset.status().state != DurableState.READY || !dataset.isCollecting(session)) {
            return refused(EvidenceRejection.RECONCILIATION_PENDING)
        }
        // The clocks are asked here, before the dataset or a transaction is held.
        val moment = admission.moment()
        val plan = try {
            dataset.plan { store -> plan(store, session, firstSequence, deliveries, moment) }
        } catch (_: MarketStorageException) { return refused(EvidenceRejection.STORAGE_INTEGRITY) }
            // Nothing was written: either the database was busy or the dataset stopped accepting writes.
            ?: return refused(if (dataset.status().state == DurableState.READY) EvidenceRejection.STORAGE_BUSY
                else EvidenceRejection.RECONCILIATION_PENDING)
        if (plan.accepted.isEmpty()) return plan.results.toList()
        val outcome = dataset.commit(DurableOperation(OperationKind.EVIDENCE, session, receipts = plan.receipts,
            revisions = plan.revisions))
        for ((index, acknowledged) in plan.accepted) {
            // Withdrawn before it was announced: not attempted, and nothing of it is stored.
            if (outcome == CommitOutcome.RolledBack(CommitRefusal.WITHDRAWN)) {
                plan.results[index] = null
                continue
            }
            plan.results[index] = when (outcome) {
                is CommitOutcome.Committed -> EvidenceWriteResult.Committed(acknowledged)
                is CommitOutcome.RolledBack -> EvidenceWriteResult.Rejected(when (outcome.reason) {
                    CommitRefusal.STORAGE_BUSY -> EvidenceRejection.STORAGE_BUSY
                    CommitRefusal.SEQUENCE_CONFLICT -> EvidenceRejection.SESSION_SEQUENCE_CONFLICT
                    CommitRefusal.REFERENCE_NOT_WRITTEN, CommitRefusal.STORAGE_REJECTED,
                    CommitRefusal.WITHDRAWN -> EvidenceRejection.STORAGE_FAILURE
                    CommitRefusal.CAPACITY -> EvidenceRejection.DATASET_CAPACITY
                })
                CommitOutcome.Unknown -> EvidenceWriteResult.Unconfirmed
                is CommitOutcome.Refused -> EvidenceWriteResult.Rejected(EvidenceRejection.RECONCILIATION_PENDING)
            }
        }
        return plan.results.toList()
    }

    private fun plan(store: MarketDatasetStore, session: IngestSessionId, firstSequence: IngestSequence,
        deliveries: List<EvidenceDelivery>, moment: TimeAdmission.Moment): Plan {
        val results = arrayOfNulls<EvidenceWriteResult>(deliveries.size)
        val accepted = ArrayList<Pair<Int, List<AcknowledgedReceipt>>>()
        val receipts = ArrayList<RawMarketEventEnvelope>()
        val revisions = ArrayList<CanonicalMarketBar>()
        val water = store.highWaterWithin(session)?.value
        if (firstSequence.value != (water ?: -1L) + 1) {
            results[0] = EvidenceWriteResult.Rejected(EvidenceRejection.SESSION_SEQUENCE_CONFLICT)
            return Plan(results, accepted, receipts, revisions)
        }
        var latest = store.latestAvailability()
        var next = firstSequence.value
        val minutes = HashMap<LogicalBarIdentity, MinuteHistory>()
        // To the admission rules a minute with nothing committed has no history, exactly as for the offline writer.
        val known: (LogicalBarIdentity) -> MinuteHistory? = { key -> minutes[key]?.takeIf { it.evidence.isNotEmpty() } }
        val identities = HashMap<MarketFingerprint, MarketFingerprint>()
        for ((index, delivery) in deliveries.withIndex()) {
            fun reject(rejection: EvidenceRejection) { results[index] = EvidenceWriteResult.Rejected(rejection) }
            val count = try { EvidenceAdmissionRules.elementCount(delivery.text) } catch (_: IngestionRejection) { 0 }
            if (count == 0 || count > maxBatchReceipts || delivery.inputOrdinal < 0 || next > Long.MAX_VALUE - count) {
                reject(EvidenceRejection.INVALID_INPUT); continue
            }
            // The batch is full: this delivery and the ones after it are not attempted.
            if (receipts.size + count > maxBatchReceipts) break
            val frame = DatasetInputFrame(delivery.text, List(count) {
                DatasetReceiptContext(IngestPosition(session, IngestSequence(next + it)), delivery.receivedAt,
                    delivery.availableAt, delivery.inputOrdinal)
            })
            val incoming = parser.parse(frame).filterIsInstance<DatasetParseOutcome.Market>().map { it.envelope }
            if (incoming.size != count) { reject(EvidenceRejection.INVALID_INPUT); continue }
            if (moment.judgeEvidence(delivery.receivedAt, delivery.availableAt, incoming.map { it.eventTime }) != null) {
                reject(EvidenceRejection.CLOCK_NOT_ADMITTED); continue
            }
            val watermark = latest
            if (watermark != null && incoming.any { it.availableAt < watermark }) {
                reject(EvidenceRejection.AVAILABILITY_CLOCK_REGRESSION); continue
            }
            val identified = incoming.filter { it.providerEventId != null }
            val contradicts = identified.any { event ->
                val identity = event.eventIdentity.fingerprint
                val known = identities[identity]
                (known != null && known != event.contentFingerprint) ||
                    identified.any { it.eventIdentity.fingerprint == identity && it.contentFingerprint != event.contentFingerprint } ||
                    store.providerContentConflict(identity, event.contentFingerprint)
            }
            if (contradicts) { reject(EvidenceRejection.PROVIDER_ID_CONFLICT); continue }
            if (incoming.any { it.payload is RawMarketPayload.Bar && EvidenceAdmissionRules.minuteKey(it) == null }) {
                reject(EvidenceRejection.INVALID_TIMESTAMP); continue
            }
            val bars = incoming.mapNotNull { event -> EvidenceAdmissionRules.minuteKey(event)?.let { IncomingBar(it, event) } }
            val keys = bars.map { it.key }.distinct()
            var problem: EvidenceRejection? = null
            for (key in keys) {
                val history = minutes[key] ?: committed(store, key)
                problem = when {
                    history == null -> EvidenceRejection.STORAGE_INTEGRITY
                    history.evidence.size + bars.count { it.key == key } > MAX_CANONICAL_EVIDENCE ->
                        EvidenceRejection.BAR_HISTORY_CAPACITY
                    else -> { minutes[key] = history; null }
                }
                if (problem != null) break
            }
            if (problem != null) { reject(problem); continue }
            val superseded = EvidenceAdmissionRules.superseded(bars, known)
            if (superseded != null) { results[index] = superseded; continue }
            val replayed = HashMap<LogicalBarIdentity, MinuteHistory>()
            val created = ArrayList<CanonicalMarketBar>()
            for (key in keys) {
                val history = minutes.getValue(key)
                val evidence = history.evidence + bars.filter { it.key == key }.map { it.event }
                val result = canonicalizer.canonicalize(evidence, evidence.maxOf { it.availableAt })
                problem = when {
                    result.quarantine.isNotEmpty() -> EvidenceAdmissionRules.canonicalRefusal(
                        result.quarantine.first().reason, bars, known)
                    result.bars.take(history.revisions.size) != history.revisions ->
                        EvidenceAdmissionRules.rewriteReason(bars, known)
                    else -> null
                }
                if (problem != null) break
                replayed[key] = MinuteHistory(evidence, result.bars)
                created += result.bars.drop(history.revisions.size)
            }
            if (problem != null) { reject(problem); continue }
            minutes.putAll(replayed)
            identified.forEach { identities[it.eventIdentity.fingerprint] = it.contentFingerprint }
            receipts += incoming
            revisions += created
            latest = maxOf(latest ?: incoming.first().availableAt, incoming.maxOf { it.availableAt })
            next += count
            accepted += index to incoming.map { event ->
                val revision = created.firstOrNull { bar -> bar.evidence.references.any { it.ingestPosition == event.ingestPosition } }
                val kind = when {
                    event.payload !is RawMarketPayload.Bar -> AcknowledgedKind.NON_BAR
                    revision == null -> AcknowledgedKind.DUPLICATE_BAR
                    revision.revision.number == 0L -> AcknowledgedKind.NEW_BAR
                    else -> AcknowledgedKind.BAR_CORRECTION
                }
                AcknowledgedReceipt(event.ingestPosition, event.instrument.providerSymbol.value, event.eventType,
                    event.eventTime, event.availableAt, kind)
            }
        }
        return Plan(results, accepted, receipts, revisions)
    }

    /**
     * The committed history of one minute, only when its stored revisions are exactly the replay of its stored receipts.
     * null: they are not. A minute beyond the canonical bound is returned oversized, so it is refused for capacity.
     */
    private fun committed(store: MarketDatasetStore, key: LogicalBarIdentity): MinuteHistory? {
        val evidence = store.minuteReceipts(key, MAX_CANONICAL_EVIDENCE + 1)
        val revisions = store.minuteRevisions(key, config.schemaVersion, config.canonicalizationVersion,
            MAX_CANONICAL_EVIDENCE + 1)
        if (evidence.size > MAX_CANONICAL_EVIDENCE || revisions.size > MAX_CANONICAL_EVIDENCE) {
            return MinuteHistory(evidence, revisions)
        }
        if (evidence.isEmpty()) return if (revisions.isEmpty()) MinuteHistory(evidence, revisions) else null
        val replay = canonicalizer.canonicalize(evidence, evidence.maxOf { it.availableAt })
        return if (replay.quarantine.isEmpty() && replay.bars == revisions) MinuteHistory(evidence, revisions) else null
    }
}
