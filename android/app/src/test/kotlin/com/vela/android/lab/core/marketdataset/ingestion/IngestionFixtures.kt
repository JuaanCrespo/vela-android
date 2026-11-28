package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*

internal val iexConfig = DatasetAdapterConfig(MarketSourceIdentity(MarketProviderId.ALPACA, MarketFeedId.IEX,
    MarketSourceClass.REAL_PROVIDER), DatasetAssetClass.EQUITY)
internal val testConfig = DatasetAdapterConfig(MarketSourceIdentity(MarketProviderId.ALPACA, MarketFeedId.TEST,
    MarketSourceClass.SYNTHETIC), DatasetAssetClass.SYNTHETIC)
internal fun stamp(seconds: Long, nanos: Int = 0) = MarketTimestamp(seconds, nanos)
internal fun receipt(sequence: Long = 0, received: Long = 60, available: Long = received, session: String = "A") =
    DatasetReceiptContext(IngestPosition(IngestSessionId(session), IngestSequence(sequence)), stamp(received), stamp(available), sequence.toInt())
internal fun frame(text: String, context: DatasetReceiptContext = receipt()) = DatasetInputFrame(text, listOf(context))
internal fun quote(bid: String = "0.100000000000000001", ask: String = "0.100000000000000002",
    time: String = "1970-01-01T00:00:00Z") = """{"T":"q","S":"SPY","bp":$bid,"ap":$ask,"t":"$time"}"""
internal fun bar(type: String = "b", close: String = "2.00", extras: String = ",\"v\":10,\"n\":2,\"vw\":1.50",
    time: String = "1970-01-01T00:00:00Z") =
    """{"T":"$type","S":"SPY","o":1.00,"h":3,"l":1,"c":$close,"t":"$time"$extras}"""
internal fun event(text: String = bar(), context: DatasetReceiptContext = receipt(), config: DatasetAdapterConfig = iexConfig) =
    (AlpacaDatasetParser(config).parse(frame(text, context)).single() as DatasetParseOutcome.Market).envelope
internal fun reason(text: String, config: DatasetAdapterConfig = iexConfig): DatasetIngestionReason =
    (AlpacaDatasetParser(config).parse(frame(text)).single() as DatasetParseOutcome.Quarantined).diagnostic.reason
