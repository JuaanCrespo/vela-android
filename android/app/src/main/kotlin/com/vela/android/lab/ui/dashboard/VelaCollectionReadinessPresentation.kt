package com.vela.android.lab.ui.dashboard

import com.vela.android.lab.core.marketdataset.readiness.CollectionPhase
import com.vela.android.lab.core.marketdataset.readiness.CollectionReadiness
import com.vela.android.lab.core.marketdataset.readiness.CollectionReadinessSnapshot
import com.vela.android.lab.core.marketdataset.readiness.IntegrityReadiness
import com.vela.android.lab.core.marketdataset.readiness.ReadinessBlocker
import com.vela.android.lab.core.marketdataset.readiness.RecoveryReadiness
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** UX-04 wording. None of it is data: counts, times and states come only from a readiness snapshot. */
internal object VelaCollectionReadinessContent {
    const val title = "Recolección de datos"
    const val notStarted = "Sin iniciar"
    const val preparing = "Preparando la recolección"
    const val active = "Recolección activa"
    const val stopped = "Recolección detenida"
    const val review = "La recolección requiere revisión"
    const val rotating = "Recolección activa: cambiando de tramo"
    const val stopRequested = "Detención solicitada"
    const val stopping = "Deteniendo la recolección"

    const val notStartedExplanation = "VELA no está recopilando datos de mercado para el aprendizaje."
    const val preparingExplanation = "Se está preparando la recolección. Todavía no se confirmó ningún dato."
    const val activeExplanation = "La recolección está en marcha."
    const val stoppedExplanation = "La recolección está detenida."
    const val reviewExplanation = "Hay algo que revisar antes de continuar. VELA no reinicia la recolección por su cuenta."
    const val rotatingExplanation = "La recolección sigue en marcha mientras pasa a un tramo nuevo."
    const val stopRequestedExplanation = "Se pidió detener la recolección. Todavía no se confirmó que haya terminado."
    const val stoppingExplanation = "La recolección se está cerrando. Todavía no se confirmó que haya terminado."
    const val reviewRunningExplanation = "La recolección sigue en marcha y hay algo que revisar."
    const val reviewEndingExplanation =
        "Hay algo que revisar y todavía no se confirmó que la recolección haya terminado."

    const val lastLabel = "Última información recibida"
    const val storedLabel = "Datos almacenados"
    const val recoveryLabel = "Recuperación tras reinicio"
    const val integrityLabel = "Integridad de los datos"
    const val unavailable = "No disponible"
    const val recoveryNotNeeded = "no hace falta"
    const val recoveryRequired = "requiere revisión"
    const val recoveryVerified = "verificada"
    const val integrityVerified = "verificada"
    const val integrityUnverified = "sin verificar"
    const val integrityViolation = "se detectaron inconsistencias"

    const val start = "Iniciar recolección"
    const val stop = "Detener recolección"

    const val noControl = "La app todavía no puede iniciar ni detener una recolección."
    const val alreadyRunning = "La recolección ya está en marcha."
    const val nothingRunning = "No hay una recolección en marcha."
    const val alreadyStopping = "La detención ya fue solicitada."
    const val notEnded = "La recolección todavía no terminó."
    const val capacityExhausted =
        "El almacenamiento llegó a su límite y no admite otra recolección. Lo guardado se puede seguir consultando."
    const val unknownPersistence =
        "No se pudo confirmar qué quedó guardado. La recolección requiere revisión antes de continuar."
    const val integrityProblem = "Se detectaron inconsistencias en lo guardado."
    const val notVerified = "No se pudo verificar lo guardado."
    const val recoveryNeeded = "La recolección anterior no terminó correctamente y todavía no se recuperó."
    const val reviewPending = "La recolección quedó marcada para revisión."
    const val sessionFailed = "La última recolección terminó por una falla."
    const val notInitialized = "Todavía no hay un almacenamiento preparado para la recolección."
    const val databaseMissing = "No se encontró el almacenamiento de los datos."
    const val readinessUnavailable = "No se pudo comprobar si todo está listo."
    const val ownedElsewhere = "El almacenamiento está en uso por otra tarea."
    const val clockUnavailable = "No hay una hora de referencia confiable para validar los datos."
    const val notApproved = "La recolección todavía no está aprobada en este dispositivo."

    const val nextWait = "Próximo paso seguro: no hace falta hacer nada. La recolección nunca empieza sola."
    const val nextStart = "Próximo paso seguro: iniciala solo cuando quieras recopilar datos."
    const val nextPreparing = "Próximo paso seguro: esperá a que termine la preparación."
    const val nextActive = "Próximo paso seguro: podés detenerla cuando quieras."
    const val nextStopped = "Próximo paso seguro: revisá lo guardado antes de usarlo."
    const val nextUnknown = "Próximo paso seguro: no continúes hasta revisar qué quedó guardado."
    const val nextIntegrity = "Próximo paso seguro: no uses estos datos hasta revisarlos."
    const val nextRecovery = "Próximo paso seguro: revisá la recolección interrumpida antes de iniciar otra."
    const val nextReview = "Próximo paso seguro: revisá lo ocurrido antes de continuar."
    const val nextStopping = "Próximo paso seguro: esperá la confirmación antes de usar lo guardado."
    const val nextReviewRunning = "Próximo paso seguro: detenela y revisá lo ocurrido."
    const val nextCapacity = "Próximo paso seguro: no borres nada; consultá lo guardado."

    const val simulated = "Simulación de prueba: no son datos reales del mercado."
    const val noPermission = "La recolección no habilita operar ni entrenar modelos."
}

internal data class VelaCollectionReadinessModel(
    val status: String,
    val explanation: String,
    val facts: List<String>,
    val nextStep: String,
    val startEnabled: Boolean,
    val startUnavailableReason: String?,
    val stopEnabled: Boolean,
    val stopUnavailableReason: String?,
    val notes: List<String>,
)

/** Pure mapping of a readiness snapshot. It reads, starts, recovers and opens nothing. */
internal object VelaCollectionReadinessPresentation {
    private val text = VelaCollectionReadinessContent
    private val instantFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC)

    /** What the application can truthfully show: it observes no collector, so nothing is known. */
    fun withoutCollector(): VelaCollectionReadinessModel =
        model(CollectionReadiness.assess(null), startConnected = false, stopConnected = false)

    fun model(snapshot: CollectionReadinessSnapshot, startConnected: Boolean,
        stopConnected: Boolean): VelaCollectionReadinessModel {
        val running = snapshot.session?.running == true
        val ending = snapshot.session?.ending == true
        val (status, explanation) = when (snapshot.phase) {
            CollectionPhase.NOT_STARTED -> text.notStarted to text.notStartedExplanation
            CollectionPhase.PREPARING -> text.preparing to text.preparingExplanation
            CollectionPhase.ACTIVE -> text.active to text.activeExplanation
            CollectionPhase.ROTATING -> text.rotating to text.rotatingExplanation
            CollectionPhase.STOP_REQUESTED -> text.stopRequested to text.stopRequestedExplanation
            CollectionPhase.STOPPING -> text.stopping to text.stoppingExplanation
            CollectionPhase.STOPPED -> text.stopped to text.stoppedExplanation
            CollectionPhase.REVIEW_REQUIRED -> text.review to when {
                running -> text.reviewRunningExplanation
                ending -> text.reviewEndingExplanation
                else -> text.reviewExplanation
            }
        }
        val facts = listOf(
            line(text.lastLabel, snapshot.lastInformationAt?.let { instantFormat.format(Instant.ofEpochSecond(it.epochSecond)) }),
            line(text.storedLabel, snapshot.storedReceipts?.let { if (it == 1L) "1 registro" else "$it registros" }),
            line(text.recoveryLabel, when (snapshot.recovery) {
                RecoveryReadiness.NOT_NEEDED -> text.recoveryNotNeeded
                RecoveryReadiness.REQUIRED -> text.recoveryRequired
                RecoveryReadiness.VERIFIED -> text.recoveryVerified
                RecoveryReadiness.UNKNOWN -> null
            }),
            line(text.integrityLabel, when (snapshot.integrity) {
                IntegrityReadiness.VERIFIED -> text.integrityVerified
                IntegrityReadiness.UNVERIFIED -> text.integrityUnverified
                IntegrityReadiness.VIOLATION -> text.integrityViolation
                IntegrityReadiness.UNKNOWN -> null
            }),
        )
        val startEnabled = startConnected && snapshot.canStart
        val stopEnabled = stopConnected && snapshot.canStop
        // The most serious obstacle first: an unresolved write explains more than a missing clock.
        val blocker = ORDER.firstOrNull { it in snapshot.blockers }
        val startReason = when {
            startEnabled -> null
            running -> text.alreadyRunning
            ending -> text.notEnded
            blocker != null -> reason(blocker)
            else -> text.noControl
        }
        val stopReason = when {
            stopEnabled -> null
            ending -> text.alreadyStopping
            !snapshot.canStop -> text.nothingRunning
            else -> text.noControl
        }
        return VelaCollectionReadinessModel(status, explanation, facts, next(snapshot, startEnabled), startEnabled,
            startReason, stopEnabled, stopReason,
            listOfNotNull(if (snapshot.simulated) text.simulated else null, text.noPermission))
    }

    private fun next(snapshot: CollectionReadinessSnapshot, startEnabled: Boolean): String = when (snapshot.phase) {
        CollectionPhase.PREPARING -> text.nextPreparing
        CollectionPhase.ACTIVE, CollectionPhase.ROTATING -> text.nextActive
        CollectionPhase.STOP_REQUESTED, CollectionPhase.STOPPING -> text.nextStopping
        CollectionPhase.REVIEW_REQUIRED -> when {
            snapshot.session?.running == true -> text.nextReviewRunning
            snapshot.session?.ending == true -> text.nextStopping
            ReadinessBlocker.UNKNOWN_PERSISTENCE in snapshot.blockers -> text.nextUnknown
            ReadinessBlocker.INTEGRITY_VIOLATION in snapshot.blockers ||
                ReadinessBlocker.INTEGRITY_UNVERIFIED in snapshot.blockers -> text.nextIntegrity
            ReadinessBlocker.SESSION_RECOVERY_REQUIRED in snapshot.blockers -> text.nextRecovery
            else -> text.nextReview
        }
        CollectionPhase.STOPPED -> if (ReadinessBlocker.CAPACITY_EXHAUSTED in snapshot.blockers) text.nextCapacity
            else text.nextStopped
        CollectionPhase.NOT_STARTED -> when {
            startEnabled -> text.nextStart
            ReadinessBlocker.CAPACITY_EXHAUSTED in snapshot.blockers -> text.nextCapacity
            else -> text.nextWait
        }
    }

    private fun reason(blocker: ReadinessBlocker) = when (blocker) {
        ReadinessBlocker.UNKNOWN_PERSISTENCE -> text.unknownPersistence
        ReadinessBlocker.INTEGRITY_VIOLATION -> text.integrityProblem
        ReadinessBlocker.INTEGRITY_UNVERIFIED -> text.notVerified
        ReadinessBlocker.SESSION_RECOVERY_REQUIRED -> text.recoveryNeeded
        ReadinessBlocker.REVIEW_REQUIRED -> text.reviewPending
        ReadinessBlocker.SESSION_FAILED -> text.sessionFailed
        ReadinessBlocker.CAPACITY_EXHAUSTED -> text.capacityExhausted
        ReadinessBlocker.NOT_INITIALIZED -> text.notInitialized
        ReadinessBlocker.DATABASE_MISSING -> text.databaseMissing
        ReadinessBlocker.READINESS_UNAVAILABLE -> text.readinessUnavailable
        ReadinessBlocker.OWNED_ELSEWHERE -> text.ownedElsewhere
        ReadinessBlocker.TRUSTED_CLOCK_UNAVAILABLE -> text.clockUnavailable
        ReadinessBlocker.RUNTIME_NOT_APPROVED -> text.notApproved
    }

    private val ORDER = listOf(ReadinessBlocker.UNKNOWN_PERSISTENCE, ReadinessBlocker.INTEGRITY_VIOLATION,
        ReadinessBlocker.INTEGRITY_UNVERIFIED, ReadinessBlocker.SESSION_RECOVERY_REQUIRED, ReadinessBlocker.REVIEW_REQUIRED,
        ReadinessBlocker.SESSION_FAILED, ReadinessBlocker.CAPACITY_EXHAUSTED, ReadinessBlocker.RUNTIME_NOT_APPROVED,
        ReadinessBlocker.NOT_INITIALIZED,
        ReadinessBlocker.DATABASE_MISSING, ReadinessBlocker.READINESS_UNAVAILABLE, ReadinessBlocker.OWNED_ELSEWHERE,
        ReadinessBlocker.TRUSTED_CLOCK_UNAVAILABLE)

    private fun line(label: String, value: String?) = "$label: ${value ?: text.unavailable}"
}
