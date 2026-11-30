package com.vela.android.lab.core.marketdataset.android

import android.content.Context
import com.vela.android.lab.core.marketdataset.collector.TimeAdmission
import com.vela.android.lab.core.marketdataset.domain.DatasetId
import com.vela.android.lab.core.marketdataset.domain.MarketSourceClass
import com.vela.android.lab.core.marketdataset.durable.DurableCollector
import com.vela.android.lab.core.marketdataset.durable.DurableDataset
import com.vela.android.lab.core.marketdataset.durable.DurableOpen
import com.vela.android.lab.core.marketdataset.durable.DurableRefusal
import com.vela.android.lab.core.marketdataset.ingestion.DatasetAdapterConfig
import com.vela.android.lab.core.marketdataset.integrity.FileTrustedReferenceStore
import com.vela.android.lab.core.marketdataset.integrity.ReferenceAssurance
import com.vela.android.lab.core.marketdataset.storage.MarketDatasetReader
import com.vela.android.lab.core.marketdataset.storage.MarketDatasetSchema
import com.vela.android.lab.core.marketdataset.storage.MarketDatasetSchemaV2
import com.vela.android.lab.core.marketdataset.storage.MarketReaderOpen
import java.io.File

/** Why a runtime collector is not created. */
enum class RuntimeBlocker {
    TRUSTED_TIME_NOT_CONFIGURED,
    /** The reference store of this build is protected by file permissions only. */
    REFERENCE_NOT_AUTHENTICATED,
    /** Nothing of the Android path has been validated on a device. */
    ANDROID_RUNTIME_NOT_VALIDATED,
    /** Collecting real provider data needs the owner's explicit approval, which this build does not carry. */
    REAL_COLLECTION_NOT_APPROVED,
}

sealed class RuntimeCollector {
    class Ready(val dataset: DurableDataset, val collector: DurableCollector) : RuntimeCollector()
    data class Blocked(val blockers: Set<RuntimeBlocker>) : RuntimeCollector()
    data class Unavailable(val refusal: DurableRefusal) : RuntimeCollector()
}

/**
 * The explicit entry points of the market dataset on Android. Nothing in the application calls them: no startup, screen,
 * service or navigation opens, creates or collects anything.
 *
 * A collector for a real provider source is always blocked in this build. Only synthetic sources, for the separately
 * authorized runtime tests, can obtain one, and then only with a time admission their caller supplies.
 */
object MarketDatasetRuntimeFactory {
    private const val REFERENCE_DIRECTORY = "market-integrity"

    /** A read of the published V1 dataset. It creates nothing and writes nothing. */
    fun openLegacyHistory(context: Context, datasetId: DatasetId): MarketReaderOpen = MarketDatasetReader.open(
        AndroidMarketReadSource(databaseFile(context, MarketDatasetSchema.DATABASE_NAME)), datasetId)

    /** A read of the V2 dataset, authenticated against its trusted reference on every read. */
    fun openHistory(context: Context, datasetId: DatasetId): MarketReaderOpen = DurableDataset.openReader(
        AndroidDurableDatasetStorage(databaseFile(context, MarketDatasetSchemaV2.DATABASE_NAME)),
        references(context, datasetId), datasetId)

    /** Everything that keeps a collector from being created. Pure. */
    fun blockers(source: MarketSourceClass, admissionConfigured: Boolean,
        assurance: ReferenceAssurance): Set<RuntimeBlocker> = buildSet {
        if (!admissionConfigured) add(RuntimeBlocker.TRUSTED_TIME_NOT_CONFIGURED)
        if (source != MarketSourceClass.SYNTHETIC) {
            add(RuntimeBlocker.REAL_COLLECTION_NOT_APPROVED)
            add(RuntimeBlocker.ANDROID_RUNTIME_NOT_VALIDATED)
            if (assurance != ReferenceAssurance.AUTHENTICATED) add(RuntimeBlocker.REFERENCE_NOT_AUTHENTICATED)
        }
    }

    /**
     * Opens, or on explicit request creates, the V2 dataset and wraps it in a collector. Nothing is started. The caller
     * owns the returned dataset and closes it.
     */
    fun createCollector(context: Context, datasetId: DatasetId, config: DatasetAdapterConfig, admission: TimeAdmission?,
        create: Boolean): RuntimeCollector {
        val references = references(context, datasetId)
        val blockers = blockers(config.source.sourceClass, admission != null, references.assurance)
        if (blockers.isNotEmpty() || admission == null) {
            return RuntimeCollector.Blocked(blockers)
        }
        val storage = AndroidDurableDatasetStorage(databaseFile(context, MarketDatasetSchemaV2.DATABASE_NAME))
        val lock = references.ownershipLock()
        val opened = if (create) DurableDataset.create(storage, references, lock, datasetId)
        else DurableDataset.open(storage, references, lock, datasetId)
        return when (opened) {
            is DurableOpen.Refused -> RuntimeCollector.Unavailable(opened.reason)
            is DurableOpen.Opened -> RuntimeCollector.Ready(opened.dataset,
                DurableCollector(opened.dataset, config, admission))
        }
    }

    /** Kept outside the database directory and outside anything a backup agent may copy. */
    private fun references(context: Context, datasetId: DatasetId) = FileTrustedReferenceStore(
        File(context.applicationContext.noBackupFilesDir, REFERENCE_DIRECTORY).toPath(), datasetId)

    private fun databaseFile(context: Context, name: String): File = context.applicationContext.getDatabasePath(name)
}
