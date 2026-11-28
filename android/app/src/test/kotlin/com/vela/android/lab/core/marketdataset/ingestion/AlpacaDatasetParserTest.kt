package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import java.time.Instant
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class AlpacaDatasetParserTest {
    @Test fun `quote preserves adjacent decimals and lexical scale`() {
        val first = event(quote()); val payload = first.payload as RawMarketPayload.Quote
        assertEquals("0.100000000000000001", payload.bid.text)
        assertEquals("0.100000000000000002", payload.ask.text)
        assertNotEquals(payload.bid.exact, payload.ask.exact)
        val one = event(quote("1.0", "2")); val two = event(quote("1.00", "2"))
        assertEquals((one.payload as RawMarketPayload.Quote).bid.exact, (two.payload as RawMarketPayload.Quote).bid.exact)
        assertNotEquals(one.contentFingerprint, two.contentFingerprint)
    }
    @Test fun `quote sizes and trade native identity are represented without floats`() {
        val q = event(quote().replace("\"t\":", "\"bs\":12,\"as\":0,\"t\":"))
        assertEquals("12", (q.payload as RawMarketPayload.Quote).bidSize!!.text)
        assertEquals("0", q.payload.askSize!!.text)
        val t = event("""{"T":"t","S":"SPY","p":1.00,"s":12,"i":9223372036854775807,"t":"1970-01-01T00:00:00Z"}""")
        assertEquals(RawMarketPayload.Trade(RawMarketDecimal("1.00"), RawMarketDecimal("12")), t.payload)
        assertEquals(MarketEventIdentityProvenance.PROVIDER_ID, t.eventIdentity.provenance)
        assertEquals("9223372036854775807", t.providerEventId!!.value)
    }
    @ParameterizedTest @ValueSource(strings = ["b", "u"])
    fun `bars preserve supported optional fields and distinguish update`(type: String) {
        val e = event(bar(type)); val p = e.payload as RawMarketPayload.Bar
        assertEquals(if (type == "b") RawMarketEventType.BAR else RawMarketEventType.BAR_UPDATE, e.eventType)
        assertEquals("1.00", p.open.text); assertEquals("10", p.volume!!.text)
        assertEquals(2L, p.tradeCount); assertEquals("1.50", p.vwap!!.text)
    }
    @Test fun `missing ancillary bar values stay absent`() {
        val p = event(bar(extras = "")).payload as RawMarketPayload.Bar
        assertNull(p.volume); assertNull(p.tradeCount); assertNull(p.vwap)
    }
    @ParameterizedTest @ValueSource(strings = ["1e0", "1E+2", "1e-2", "0e999999999"])
    fun `valid exponent tokens are explicitly unrepresentable in published raw V1`(number: String) {
        assertEquals(DatasetIngestionReason.EXPONENT_UNREPRESENTABLE_V1, reason(quote(number)))
    }
    @ParameterizedTest @ValueSource(strings = ["01", "+1", ".1", "1.", "1e", "--1", "NaN", "Infinity", "-Infinity", "0x10"])
    fun `non JSON numeric syntax is rejected`(number: String) {
        assertEquals(DatasetIngestionReason.MALFORMED_JSON, reason(quote(number)))
    }
    @ParameterizedTest @ValueSource(strings = ["\"1.0\"", "null", "true", "-1", "0"])
    fun `non numeric or nonpositive prices never become evidence`(number: String) {
        assertTrue(reason(quote(number)) in setOf(DatasetIngestionReason.INVALID_DECIMAL, DatasetIngestionReason.INVALID_FIELD))
    }
    @ParameterizedTest @ValueSource(strings = ["bs", "as"])
    fun `sizes require nonnegative integer tokens`(key: String) {
        assertEquals(DatasetIngestionReason.INVALID_DECIMAL, reason(quote().replace("\"t\":", "\"$key\":1.5,\"t\":")))
    }
    @Test fun `nanoseconds clocks and negative epoch are independent`() {
        val first = event(quote(time = "1969-12-31T23:59:59.000000001Z"), receipt(received = 10, available = 20))
        val second = event(quote(time = "1969-12-31T23:59:59.000000002Z"))
        assertEquals(stamp(-1, 1), first.eventTime); assertEquals(stamp(-1, 2), second.eventTime)
        assertEquals(stamp(10), first.receivedAt); assertEquals(stamp(20), first.availableAt)
    }
    @ParameterizedTest @ValueSource(strings = ["1970-01-01T01:00:00+01:00", "1969-12-31T19:00:00-05:00", "1970-01-01T00:00:00Z"])
    fun `UTC offsets across date boundaries resolve exactly`(time: String) { assertEquals(stamp(0), event(quote(time = time)).eventTime) }
    @ParameterizedTest @ValueSource(strings = ["2023-02-29T00:00:00Z", "1970-01-01T24:00:00Z", "1970-01-01T00:00:60Z",
        "1970-01-01T00:00:00", "1970-01-01T00:00:00.1234567890Z", "1970-01-01T00:00:00-00:00", "x"])
    fun `invalid or unknown offset timestamps are quarantined`(time: String) {
        assertEquals(DatasetIngestionReason.INVALID_TIMESTAMP, reason(quote(time = time)))
    }
    @Test fun `event clock is not bounded by receipt clock and replay is deterministic`() {
        val f = frame(quote(time = "2026-01-01T00:00:00.999999999Z"))
        val parser = AlpacaDatasetParser(iexConfig)
        assertEquals(parser.parse(f), parser.parse(f))
        assertEquals(Instant.parse("2026-01-01T00:00:00.999999999Z").nano, (parser.parse(f).single() as DatasetParseOutcome.Market).envelope.eventTime.nanoAdjustment)
    }
    @Test fun `availability before receipt is explicit quarantine`() {
        val result = AlpacaDatasetParser(iexConfig).parse(frame(quote(), receipt(received = 60, available = 59)))
        assertEquals(DatasetIngestionReason.INVALID_AVAILABILITY, (result.single() as DatasetParseOutcome.Quarantined).diagnostic.reason)
    }
    @Test fun `source is caller supplied not inferred from symbol`() {
        val real = event(quote()); val synthetic = event(quote(), config = testConfig)
        assertNotEquals(real.eventIdentity, synthetic.eventIdentity)
        assertNotEquals(real.instrument, synthetic.instrument)
        assertTrue(DatasetSourcePolicy.isCandidate(real.instrument, real.source))
        assertFalse(DatasetSourcePolicy.isCandidate(synthetic.instrument, synthetic.source))
        val unknown = iexConfig.copy(source = MarketSourceIdentity(MarketProviderId.ALPACA, MarketFeedId.UNKNOWN, MarketSourceClass.UNKNOWN), assetClass = DatasetAssetClass.UNKNOWN)
        val e = event(quote(), config = unknown)
        assertFalse(DatasetSourcePolicy.isCandidate(e.instrument, e.source))
    }
    @Test fun `wrong source and versions fail closed`() {
        assertEquals(DatasetIngestionReason.WRONG_SOURCE, reason(quote(), iexConfig.copy(source = testConfig.source)))
        assertEquals(DatasetIngestionReason.WRONG_SOURCE, reason(quote(), iexConfig.copy(source = iexConfig.source.copy(provider = MarketProviderId.LOCAL))))
        assertEquals(DatasetIngestionReason.UNSUPPORTED_VERSION, reason(quote(), iexConfig.copy(parserVersion = ParserVersion(2))))
        assertEquals(DatasetIngestionReason.UNSUPPORTED_VERSION, reason(quote(), iexConfig.copy(schemaVersion = DatasetSchemaVersion(2))))
    }
    @ParameterizedTest @ValueSource(strings = ["bx", "ax", "c", "z", "unknown", "feed", "secret"])
    fun `unsupported material fields are never silently omitted`(key: String) {
        val f = quote().dropLast(1) + ",\"$key\":\"DO_NOT_ECHO_SECRET\"}"
        val q = AlpacaDatasetParser(iexConfig).parse(frame(f)).single() as DatasetParseOutcome.Quarantined
        assertEquals(DatasetIngestionReason.MATERIAL_FIELDS_UNSUPPORTED_V1, q.diagnostic.reason)
        assertFalse(q.toString().contains("DO_NOT_ECHO_SECRET"))
        assertEquals(iexConfig.source, q.diagnostic.source); assertEquals(receipt().position, q.diagnostic.receipt)
        assertEquals(0, q.diagnostic.inputOrdinal); assertEquals(ParserVersion(1), q.diagnostic.parserVersion)
    }
    @Test fun `controls are classified without retaining provider messages or secrets`() {
        val cases = mapOf("""{"T":"success","msg":"connected"}""" to DatasetControlKind.CONNECTED,
            """{"T":"success","msg":"authenticated"}""" to DatasetControlKind.AUTHENTICATED,
            """{"T":"success","msg":"other"}""" to DatasetControlKind.CONNECTION_STATUS,
            """{"T":"subscription","quotes":["SPY"]}""" to DatasetControlKind.SUBSCRIPTION,
            """{"T":"error","code":401,"msg":"DO_NOT_ECHO_SECRET"}""" to DatasetControlKind.PROVIDER_ERROR)
        cases.forEach { (text, expected) ->
            val result = AlpacaDatasetParser(iexConfig).parse(frame(text)).single() as DatasetParseOutcome.Control
            assertEquals(expected, result.kind); assertFalse(result.toString().contains("DO_NOT_ECHO_SECRET"))
        }
    }
    @ParameterizedTest @ValueSource(strings = ["d", "c", "x", "s", "future"])
    fun `unimplemented provider events receive safe deterministic quarantine`(type: String) {
        assertEquals(DatasetIngestionReason.UNKNOWN_EVENT_TYPE, reason("""{"T":"$type","msg":"DO_NOT_ECHO_SECRET"}"""))
    }
    @Test fun `batched wire arrays require one explicit context per element`() {
        val text = "[${quote()},${bar()}]"
        val p = AlpacaDatasetParser(iexConfig)
        val parsed = p.parse(DatasetInputFrame(text, listOf(receipt(), receipt(1))))
        assertEquals(listOf(0L, 1L), parsed.map { (it as DatasetParseOutcome.Market).envelope.ingestPosition.sequence.value })
        assertEquals(DatasetIngestionReason.CONTEXT_COUNT, (p.parse(frame(text)).single() as DatasetParseOutcome.Quarantined).diagnostic.reason)
        assertEquals(DatasetIngestionReason.CONTEXT_COUNT, reason("[]"))
    }
    @ParameterizedTest @ValueSource(strings = ["{", "[null]", "{}", "{\"T\":\"q\",\"T\":\"b\"}", "{\"T\":\"q\",\"\\u0054\":\"b\"}", "{\"T\":\"q\",}", "[{},]", "{} false", "{\"x\":\"\\uD800\"}"])
    fun `malformed structure and ambiguous duplicate keys are rejected`(text: String) {
        assertTrue(AlpacaDatasetParser(iexConfig).parse(frame(text)).single() is DatasetParseOutcome.Quarantined)
    }
    @Test fun `missing symbol is not invented`() { assertEquals(DatasetIngestionReason.MISSING_SYMBOL, reason(quote().replace("\"S\":\"SPY\",", ""))) }
    @Test fun `explicit null is not confused with absent field`() { assertEquals(DatasetIngestionReason.INVALID_DECIMAL, reason(bar(extras = ",\"v\":null"))) }
    @Test fun `bounds include text nesting numeric token and wire event count`() {
        val p = AlpacaDatasetParser(iexConfig)
        listOf(" ".repeat(MAX_FRAME_CHARS + 1), "[".repeat(10) + "0" + "]".repeat(10), quote("1".repeat(513)),
            "[" + List(129) { "{}" }.joinToString() + "]").forEach {
            assertEquals(DatasetIngestionReason.LIMIT_EXCEEDED, (p.parse(frame(it)).single() as DatasetParseOutcome.Quarantined).diagnostic.reason)
        }
    }
    @Test fun `diagnostics fingerprint bounded inputs without exposing payload and lists are immutable`() {
        val p = AlpacaDatasetParser(iexConfig); val f = frame("{DO_NOT_ECHO_SECRET")
        assertEquals(p.parse(f), p.parse(f)); assertFalse(p.parse(f).toString().contains("DO_NOT_ECHO_SECRET"))
        val mutable = mutableListOf(receipt()); val input = DatasetInputFrame(quote(), mutable); mutable.clear()
        assertEquals(1, p.parse(input).size)
        assertThrows(UnsupportedOperationException::class.java) { (p.parse(input) as MutableList).clear() }
    }
    @Test fun `malformed unicode diagnostics do not collapse distinct input code units`() {
        assertNotEquals(safeFrameFingerprint("\uD800"), safeFrameFingerprint("\uD801"))
        assertNotEquals(safeFrameFingerprint("abc"), safeFrameFingerprint("abcd"))
        assertEquals(safeFrameFingerprint("abc"), safeFrameFingerprint("abc"))
    }
}
