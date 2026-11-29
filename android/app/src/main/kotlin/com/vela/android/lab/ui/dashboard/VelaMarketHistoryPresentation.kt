package com.vela.android.lab.ui.dashboard

import com.vela.android.lab.core.marketdataset.history.MarketHistoryDateProblem
import com.vela.android.lab.core.marketdataset.history.MarketHistoryDates
import com.vela.android.lab.core.marketdataset.history.MarketHistoryOutcome
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** UX-03 wording. None of it is data: dates, counts and statuses come only from an actual outcome. */
internal object VelaMarketHistoryContent {
    const val title = "Historial de mercado"
    const val description = "Consultá la información que VELA tiene almacenada."
    const val firstLabel = "Primer dato disponible"
    const val lastLabel = "Último dato disponible"
    const val rangeLabel = "Período histórico"
    const val fromLabel = "Desde"
    const val toLabel = "Hasta"
    const val dateHint = "AAAA-MM-DD, en horario UTC"
    const val action = "Consultar historial"
    const val unavailable = "No disponible"

    const val notEvaluated = "Historial no evaluado"
    const val noData = "Sin datos disponibles"
    const val incomplete = "Información incompleta"
    const val inconsistent = "Se detectaron inconsistencias"
    const val consulted = "Historial consultado"

    const val noReader = "Todavía no hay una lectura del historial conectada en la app."
    const val ready = "Elegí un período y tocá «Consultar historial»."
    const val failed = "No se pudo consultar el historial."
    const val tooLarge = "El período tiene demasiada información para revisarlo completo. Elegí uno más corto."
    const val empty = "No hay datos por minuto guardados para ese período."
    const val contradicts = "Parte de lo guardado no coincide, así que no se muestra como historial confiable."
    const val gaps = "Hay minutos sin datos entre registros. VELA no sabe si el mercado estaba cerrado."
    const val noGaps = "No se detectaron inconsistencias en lo consultado. Esto no confirma que estén todos los datos del mercado."

    const val disabledNoReader = "La consulta todavía no está disponible: la app no tiene una lectura segura del historial."
    const val disabledDates = "Completá un período válido para consultar."

    const val missingStart = "Ingresá la fecha inicial."
    const val missingEnd = "Ingresá la fecha final."
    const val invalidStart = "La fecha inicial no es válida. Usá AAAA-MM-DD."
    const val invalidEnd = "La fecha final no es válida. Usá AAAA-MM-DD."
    const val outOfBounds = "Solo se admiten fechas entre 2000 y 2099."
    const val startAfterEnd = "La fecha inicial no puede ser posterior a la final."
    const val tooLong = "El período puede abarcar hasta 366 días."

    const val excludedSource = "Datos de prueba o de origen no verificado: no se usan para aprender del mercado real."
    const val assessed = "Solo se revisan los minutos entre el primer y el último registro de cada activo."
    const val noPermission = "Consultar el historial no habilita operar ni entrenar modelos."
}

internal data class VelaMarketHistoryModel(
    val status: String,
    val explanation: String,
    val firstAvailable: String,
    val lastAvailable: String,
    val availableRange: String,
    val dateProblem: String?,
    val startInvalid: Boolean,
    val endInvalid: Boolean,
    val queryEnabled: Boolean,
    val disabledReason: String?,
    val details: List<String>,
)

/** Pure mapping of dates and an actual query outcome. It reads, collects and opens nothing. */
internal object VelaMarketHistoryPresentation {
    private val text = VelaMarketHistoryContent
    private val instantFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC)

    fun model(from: String, to: String, outcome: MarketHistoryOutcome?, readerConnected: Boolean): VelaMarketHistoryModel {
        val dates = MarketHistoryDates.parse(from, to)
        val problem = (dates as? MarketHistoryDates.Invalid)?.problem
        // Nothing is shown as a mistake until the person has typed something.
        val shown = problem?.takeIf { from.isNotBlank() || to.isNotBlank() }
        val enabled = readerConnected && dates is MarketHistoryDates.Valid
        val (status, explanation) = status(outcome, readerConnected)
        val available = outcome?.takeIf { readerConnected }?.available
        val first = available?.let { format(it.first.epochSecond) }
        val last = available?.let { format(it.last.epochSecond) }
        return VelaMarketHistoryModel(
            status, explanation,
            line(text.firstLabel, first), line(text.lastLabel, last),
            line(text.rangeLabel, if (first != null && last != null) "desde $first hasta $last" else null),
            shown?.let(::wording),
            shown in START_PROBLEMS, shown in END_PROBLEMS,
            enabled,
            when { !readerConnected -> text.disabledNoReader; !enabled -> text.disabledDates; else -> null },
            if (readerConnected && outcome != null) details(outcome) else emptyList(),
        )
    }

    private fun status(outcome: MarketHistoryOutcome?, connected: Boolean): Pair<String, String> = when {
        !connected -> text.notEvaluated to text.noReader
        outcome == null -> text.notEvaluated to text.ready
        else -> when (outcome) {
            is MarketHistoryOutcome.Failed -> text.notEvaluated to text.failed
            is MarketHistoryOutcome.TooLarge -> text.notEvaluated to text.tooLarge
            is MarketHistoryOutcome.NoData -> text.noData to text.empty
            is MarketHistoryOutcome.Inconsistent -> text.inconsistent to text.contradicts
            is MarketHistoryOutcome.Observed ->
                if (outcome.missingMinutes > 0) text.incomplete to text.gaps else text.consulted to text.noGaps
        }
    }

    private fun details(outcome: MarketHistoryOutcome): List<String> {
        val observed = outcome as? MarketHistoryOutcome.Observed
        val records = when {
            observed != null -> observed.records.toString()
            outcome is MarketHistoryOutcome.NoData -> "0"
            else -> null
        }
        val missing = observed?.let {
            if (it.missingMinutes == 0L) "ninguna entre el primer y el último registro"
            else "${count(it.missingRanges, "período", "períodos")} sin datos (${count(it.missingMinutes, "minuto", "minutos")})"
        }
        val consistency = when (outcome) {
            is MarketHistoryOutcome.Observed -> "sin inconsistencias en lo consultado"
            is MarketHistoryOutcome.Inconsistent -> "se detectaron inconsistencias"
            else -> null
        }
        return listOfNotNull(
            "Período consultado: ${outcome.period.from} a ${outcome.period.to} (UTC)",
            line("Registros de un minuto observados", records),
            line("Información faltante", missing),
            line("Revisión de consistencia", consistency),
            if (observed != null && !observed.realProviderCandidate) text.excludedSource else null,
            if (observed != null) text.assessed else null,
            text.noPermission,
        )
    }

    private fun wording(problem: MarketHistoryDateProblem) = when (problem) {
        MarketHistoryDateProblem.MISSING_START -> text.missingStart
        MarketHistoryDateProblem.MISSING_END -> text.missingEnd
        MarketHistoryDateProblem.INVALID_START -> text.invalidStart
        MarketHistoryDateProblem.INVALID_END -> text.invalidEnd
        MarketHistoryDateProblem.OUT_OF_BOUNDS -> text.outOfBounds
        MarketHistoryDateProblem.START_AFTER_END -> text.startAfterEnd
        MarketHistoryDateProblem.TOO_LONG -> text.tooLong
    }

    private val START_PROBLEMS = setOf(MarketHistoryDateProblem.MISSING_START, MarketHistoryDateProblem.INVALID_START,
        MarketHistoryDateProblem.OUT_OF_BOUNDS, MarketHistoryDateProblem.START_AFTER_END, MarketHistoryDateProblem.TOO_LONG)
    private val END_PROBLEMS = setOf(MarketHistoryDateProblem.MISSING_END, MarketHistoryDateProblem.INVALID_END,
        MarketHistoryDateProblem.OUT_OF_BOUNDS, MarketHistoryDateProblem.START_AFTER_END, MarketHistoryDateProblem.TOO_LONG)

    private fun line(label: String, value: String?) = "$label: ${value ?: text.unavailable}"
    private fun count(value: Long, one: String, many: String) = "$value ${if (value == 1L) one else many}"
    private fun format(epochSecond: Long) = instantFormat.format(Instant.ofEpochSecond(epochSecond))
}
