package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** New offline adapter only; never delegates to or replaces the operational stream parser. */
class AlpacaDatasetParser(val config: DatasetAdapterConfig) {
    fun parse(frame: DatasetInputFrame): List<DatasetParseOutcome> {
        val fingerprint = safeFrameFingerprint(frame.text)
        fun failure(reason: DatasetIngestionReason, context: DatasetReceiptContext? = frame.contexts.firstOrNull()) =
            DatasetParseOutcome.Quarantined(diagnostic(reason, fingerprint, context, config))
        if (!supportedSource(config)) return listOf(failure(DatasetIngestionReason.WRONG_SOURCE))
        if (config.parserVersion.value != 1 || config.schemaVersion.value != 1) return listOf(failure(DatasetIngestionReason.UNSUPPORTED_VERSION))
        if (frame.contextLimitExceeded) return listOf(failure(DatasetIngestionReason.LIMIT_EXCEEDED))
        val elements = try {
            when (val root = LosslessDatasetJson(frame.text).parse()) {
                is LosslessDatasetJson.Value.ArrayValue -> root.items
                is LosslessDatasetJson.Value.ObjectValue -> listOf(root)
                else -> reject(DatasetIngestionReason.MALFORMED_JSON)
            }
        } catch (rejection: IngestionRejection) { return listOf(failure(rejection.reason)) }
        if (elements.isEmpty() || elements.size != frame.contexts.size) return listOf(failure(DatasetIngestionReason.CONTEXT_COUNT))
        return frozenList(elements.mapIndexed { index, value ->
            val context = frame.contexts[index]
            try {
                val obj = (value as? LosslessDatasetJson.Value.ObjectValue)?.fields ?: reject(DatasetIngestionReason.INVALID_FIELD)
                parseObject(obj, context, fingerprint)
            } catch (rejection: IngestionRejection) { failure(rejection.reason, context) }
            catch (invalid: DatasetValidationException) {
                failure(when (invalid.error) {
                    DatasetValidationError.INVALID_DECIMAL -> DatasetIngestionReason.INVALID_DECIMAL
                    DatasetValidationError.INVALID_AVAILABILITY -> DatasetIngestionReason.INVALID_AVAILABILITY
                    DatasetValidationError.INVALID_SYMBOL -> DatasetIngestionReason.MISSING_SYMBOL
                    else -> DatasetIngestionReason.INVALID_FIELD
                }, context)
            }
        })
    }
    private fun parseObject(obj: Map<String, LosslessDatasetJson.Value>, context: DatasetReceiptContext,
        fingerprint: MarketFingerprint): DatasetParseOutcome {
        val type = text(obj, "T")
        val control = when (type) {
            "success" -> when ((obj["msg"] as? LosslessDatasetJson.Value.Text)?.value) {
                "connected" -> DatasetControlKind.CONNECTED
                "authenticated" -> DatasetControlKind.AUTHENTICATED
                else -> DatasetControlKind.CONNECTION_STATUS
            }
            "subscription" -> DatasetControlKind.SUBSCRIPTION
            "error" -> DatasetControlKind.PROVIDER_ERROR
            else -> null
        }
        if (control != null) return DatasetParseOutcome.Control(control, fingerprint, context.inputOrdinal, config.source)
        if (type !in setOf("q", "t", "b", "u")) return DatasetParseOutcome.Quarantined(
            diagnostic(DatasetIngestionReason.UNKNOWN_EVENT_TYPE, fingerprint, context, config))
        val fields = when (type) {
            "q" -> setOf("T", "S", "t", "bp", "ap", "bs", "as")
            "t" -> setOf("T", "S", "t", "p", "s", "i")
            else -> setOf("T", "S", "t", "o", "h", "l", "c", "v", "n", "vw")
        }
        // Exchange/conditions/tape/unknown fields are material, not silently discarded evidence.
        if (obj.keys.any { it !in fields }) reject(DatasetIngestionReason.MATERIAL_FIELDS_UNSUPPORTED_V1)
        val symbol = (obj["S"] as? LosslessDatasetJson.Value.Text)?.value
            ?.takeIf { it.isNotBlank() && it == it.trim() } ?: reject(DatasetIngestionReason.MISSING_SYMBOL)
        val instrument = MarketInstrumentIdentity(config.assetClass, config.source.provider, config.source.feed,
            CanonicalMarketSymbol(symbol), ProviderMarketSymbol(symbol))
        val eventTime = timestamp(text(obj, "t"))
        val payload = when (type) {
            "q" -> RawMarketPayload.Quote(decimal(obj, "bp"), decimal(obj, "ap"), optionalDecimal(obj, "bs", true), optionalDecimal(obj, "as", true))
            "t" -> RawMarketPayload.Trade(decimal(obj, "p"), decimal(obj, "s", true))
            else -> RawMarketPayload.Bar(decimal(obj, "o"), decimal(obj, "h"), decimal(obj, "l"), decimal(obj, "c"),
                optionalDecimal(obj, "v", true), optionalInteger(obj, "n"), optionalDecimal(obj, "vw"),
                if (type == "u") RawMarketEventType.BAR_UPDATE else RawMarketEventType.BAR)
        }
        val providerId = if (type == "t" && "i" in obj) ProviderEventId(integer(obj, "i").toString()) else null
        return DatasetParseOutcome.Market(RawMarketEventEnvelope(instrument, config.source, eventTime, context.receivedAt,
            context.availableAt, context.position, config.parserVersion, config.schemaVersion, payload, providerId))
    }
    private fun text(obj: Map<String, LosslessDatasetJson.Value>, key: String): String =
        (obj[key] as? LosslessDatasetJson.Value.Text)?.value ?: reject(DatasetIngestionReason.INVALID_FIELD)
    private fun numeric(obj: Map<String, LosslessDatasetJson.Value>, key: String): String =
        (obj[key] as? LosslessDatasetJson.Value.Numeric)?.lexeme ?: reject(DatasetIngestionReason.INVALID_DECIMAL)
    private fun decimal(obj: Map<String, LosslessDatasetJson.Value>, key: String, integral: Boolean = false): RawMarketDecimal {
        val value = numeric(obj, key)
        if ('e' in value || 'E' in value) reject(DatasetIngestionReason.EXPONENT_UNREPRESENTABLE_V1)
        if (integral && !Regex("[0-9]+").matches(value)) reject(DatasetIngestionReason.INVALID_DECIMAL)
        return RawMarketDecimal(value)
    }
    private fun optionalDecimal(obj: Map<String, LosslessDatasetJson.Value>, key: String, integral: Boolean = false) =
        if (key in obj) decimal(obj, key, integral) else null
    private fun integer(obj: Map<String, LosslessDatasetJson.Value>, key: String): Long {
        val value = numeric(obj, key)
        if (!Regex("[0-9]+").matches(value)) reject(DatasetIngestionReason.INVALID_FIELD)
        return value.toLongOrNull() ?: reject(DatasetIngestionReason.INVALID_FIELD)
    }
    private fun optionalInteger(obj: Map<String, LosslessDatasetJson.Value>, key: String) = if (key in obj) integer(obj, key) else null
    private fun timestamp(value: String): MarketTimestamp {
        if (!Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})").matches(value) || value.endsWith("-00:00"))
            reject(DatasetIngestionReason.INVALID_TIMESTAMP)
        val instant = try { OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant() }
        catch (_: DateTimeParseException) { reject(DatasetIngestionReason.INVALID_TIMESTAMP) }
        return MarketTimestamp(instant.epochSecond, instant.nano)
    }
}
