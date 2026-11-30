package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals

/** Fixed offline inputs. A minute bar of minute m starts at second m*60. */
internal fun minuteBar(minute: Long, close: String = "2.00", type: String = "b", symbol: String = "SPY"): String =
    """{"T":"$type","S":"$symbol","o":1.00,"h":3,"l":1,"c":$close,"t":"${Instant.ofEpochSecond(minute * 60)}","v":10,"n":2,"vw":1.50}"""

internal fun input(text: String, received: Long, available: Long = received) = CollectorInput(text, stamp(received), stamp(available))

internal fun request(id: String = "S1", config: DatasetAdapterConfig = iexConfig, symbols: List<String> = listOf("SPY")) =
    CollectorSessionRequest(IngestSessionId(id), config.source, config.assetClass, symbols)

internal fun OfflineMarketCollector.created(request: CollectorSessionRequest = request(), at: Long = 0): OfflineCollectorSession =
    (start(request, stamp(at)) as CollectorStart.Started).session

internal fun OfflineMarketCollector.active(request: CollectorSessionRequest = request(), at: Long = 0): OfflineCollectorSession =
    created(request, at).also { assertEquals(CollectorTransition.APPLIED, it.activate(stamp(at))) }

internal fun OfflineCollectorSession.feed(text: String, received: Long, available: Long = received): CollectorFrameResult {
    assertEquals(CollectorOfferStatus.QUEUED, offer(input(text, received, available)).status)
    return processNext()!!
}

/** Every offered input is accounted for exactly once. */
internal fun OfflineCollectorSession.assertBalanced() {
    val snapshot = snapshot()
    with(snapshot.counters) {
        assertEquals(offered, committedFrames + controlFrames + rejectedFrames + overflowFrames + discardedFrames +
            outsideCollectionFrames + reconciliationFrames + unconfirmedFrames + abortedFrames + snapshot.pendingFrames)
    }
}

/** Storage-free double for lifecycle rules. Text protocol: "market", "market:N", "control", "error". */
internal class FakeEvidenceWriter(override val config: DatasetAdapterConfig = iexConfig) : ValidatedEvidenceWriter {
    var availability = SessionAvailability.UNUSED
    var rejection: EvidenceRejection? = null
    var failInspect = false
    var failWrite = false
    var acknowledgementShift = 0L
    var stateChange: EvidenceWriteResult.StateChanged? = null
    val writes = mutableListOf<IngestPosition>()

    private fun count(text: String) = text.substringAfter(':', "1").toInt()

    override fun sessionAvailability(session: IngestSessionId) = availability

    override fun inspect(text: String, receivedAt: MarketTimestamp, availableAt: MarketTimestamp): FrameInspection {
        check(!failInspect)
        fun control(kind: DatasetControlKind) = FrameInspection(listOf(InspectedElement.Control(kind)))
        return when {
            text == "control" -> control(DatasetControlKind.SUBSCRIPTION)
            text == "error" -> control(DatasetControlKind.PROVIDER_ERROR)
            text.startsWith("market") -> FrameInspection(List(count(text)) {
                InspectedElement.Market("SPY", RawMarketEventType.BAR, stamp(0))
            })
            else -> FrameInspection(emptyList(), DatasetIngestionReason.MALFORMED_JSON)
        }
    }

    override fun write(session: IngestSessionId, firstSequence: IngestSequence, inputOrdinal: Int, text: String,
        receivedAt: MarketTimestamp, availableAt: MarketTimestamp): EvidenceWriteResult {
        check(!failWrite)
        writes += IngestPosition(session, firstSequence)
        stateChange?.let { return it }
        rejection?.let { return EvidenceWriteResult.Rejected(it) }
        return EvidenceWriteResult.Committed(List(count(text)) {
            AcknowledgedReceipt(IngestPosition(session, IngestSequence(firstSequence.value + it + acknowledgementShift)), "SPY",
                RawMarketEventType.BAR, stamp(0), availableAt, AcknowledgedKind.DUPLICATE_BAR)
        })
    }
}
