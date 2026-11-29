package com.vela.android.lab.ui.dashboard

/** Truthful static capability statements, NOT a snapshot of synchronous AppState.mode. */
internal object VelaStatusOverviewContent {
    const val title = "Estado de VELA"
    const val safety = "Este resumen es de solo lectura: no envía órdenes ni inicia operaciones."
    const val learning = "Los datos para el aprendizaje todavía no se recopilan automáticamente."
    const val next = "Próximo paso seguro: consultá Mercado para ver sus controles. Abrir esa pantalla no inicia la recopilación para el aprendizaje."
    const val advanced = "Los detalles técnicos siguen disponibles en Más → Diagnóstico."

    /** UX-02 wording. The mapper chooses among these; none of them is a snapshot by itself. */
    object Quality {
        const val title = "Calidad de los datos"
        const val showDetails = "Ver detalles"
        const val hideDetails = "Ocultar detalles"
        const val detailsShown = "Detalles visibles"
        const val detailsHidden = "Detalles ocultos"

        const val noData = "Sin datos para evaluar"
        const val notEvaluated = "Calidad todavía no evaluada"
        const val incomplete = "Datos incompletos"
        const val problems = "Se detectaron problemas"
        const val evaluated = "Datos evaluados"

        const val noReport = "Todavía no hay una evaluación disponible en la app."
        const val unconfirmed = "No se pudo confirmar el guardado"
        const val review = "La recolección requiere revisión."
        const val beforeStart = "La evaluación es anterior al inicio de la recopilación."
        const val empty = "La evaluación no encontró datos de mercado guardados."
        const val pending = "Hay datos recibidos que todavía no se revisaron."
        const val open = "La recopilación todavía no terminó."
        const val missingData = "Faltan datos en algunos períodos o activos."
        const val noMinuteData = "No hay datos por minuto para revisar los períodos."
        const val failed = "La recopilación terminó antes de tiempo por una falla o interrupción."
        const val connection = "Hubo cortes o errores de conexión; pueden faltar datos."
        const val overflow = "Llegaron más datos de los que se podían procesar."
        const val refused = "Algunos datos no se pudieron validar o guardar."
        const val clock = "La hora de recepción de algunos datos no es consistente."
        const val alsoRefused = "Además, hay datos que no se guardaron."
        const val timesInconsistent = "Las horas no coinciden: no se puede saber qué había pasado en ese momento."
        const val complete = "No se detectaron problemas en lo recibido. Esto no confirma que estén todos los datos del mercado."

        const val receivedLabel = "Datos recibidos"
        const val rejectedLabel = "Datos rechazados"
        const val missingLabel = "Períodos sin información"
        const val unavailable = "No disponible"
        const val noGaps = "ninguno entre el primer y el último dato"

        const val nextNoReport = "Próximo paso seguro: no tomes decisiones con estos datos mientras no exista una evaluación."
        const val nextUnconfirmed = "Próximo paso seguro: no uses estos datos hasta revisar qué quedó guardado."
        const val nextEmpty = "Próximo paso seguro: esperá a tener datos guardados antes de evaluarlos."
        const val nextIncomplete = "Próximo paso seguro: revisá lo que falta antes de usar estos datos."
        const val nextProblems = "Próximo paso seguro: no te bases en estos datos hasta resolver los problemas."
        const val nextEvaluated = "Próximo paso seguro: podés seguir revisándolos. Esto no habilita operar ni entrenar modelos."
    }
}
