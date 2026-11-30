package com.vela.android.lab.core.marketdataset.runtime.phase3a7

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Process
import android.os.StrictMode
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import com.vela.android.lab.BuildConfig
import com.vela.android.lab.core.marketdataset.android.AndroidDurableDatasetStorage
import com.vela.android.lab.core.marketdataset.android.AndroidElapsedClock
import com.vela.android.lab.core.marketdataset.collector.ClockAdmissionPolicy
import com.vela.android.lab.core.marketdataset.collector.CollectorInput
import com.vela.android.lab.core.marketdataset.collector.CollectorSessionRequest
import com.vela.android.lab.core.marketdataset.collector.TimeAdmission
import com.vela.android.lab.core.marketdataset.collector.TrustedTimeSample
import com.vela.android.lab.core.marketdataset.collector.TrustedTimeSource
import com.vela.android.lab.core.marketdataset.domain.DatasetAssetClass
import com.vela.android.lab.core.marketdataset.domain.DatasetId
import com.vela.android.lab.core.marketdataset.domain.IngestSessionId
import com.vela.android.lab.core.marketdataset.domain.MarketFeedId
import com.vela.android.lab.core.marketdataset.domain.MarketProviderId
import com.vela.android.lab.core.marketdataset.domain.MarketSourceClass
import com.vela.android.lab.core.marketdataset.domain.MarketSourceIdentity
import com.vela.android.lab.core.marketdataset.domain.MarketTimestamp
import com.vela.android.lab.core.marketdataset.durable.DurableCapacity
import com.vela.android.lab.core.marketdataset.durable.DurableCollector
import com.vela.android.lab.core.marketdataset.durable.DurableCollectorLimits
import com.vela.android.lab.core.marketdataset.durable.DurableDataset
import com.vela.android.lab.core.marketdataset.durable.DurableOpen
import com.vela.android.lab.core.marketdataset.durable.DurableStart
import com.vela.android.lab.core.marketdataset.ingestion.DatasetAdapterConfig
import com.vela.android.lab.core.marketdataset.integrity.FileTrustedReferenceStore
import com.vela.android.lab.core.marketdataset.runtime.MarketDatasetR1StoragePaths
import com.vela.android.lab.core.marketdataset.storage.MarketDatasetSchemaV2
import com.vela.android.lab.core.marketdataset.storage.MarketReaderOpen
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/** One exact test class per run with its own authorization value. Never a broad or combined selection. */
internal object Phase3a7Authorization {
    const val ARGUMENT = "vela3a7Authorization"
    const val VALUE = "PHASE_3A7_RUNTIME_EXPLICITLY_AUTHORIZED"
    private const val PACKAGE = "com.vela.android.lab.core.marketdataset.runtime.phase3a7"
    val CLASSES = setOf("$PACKAGE.Phase3a7StorageRuntimeTest", "$PACKAGE.Phase3a7DurableRuntimeTest",
        "$PACKAGE.Phase3a7PerformanceRuntimeTest")

    fun validate(arguments: Map<String, String?>) {
        require(arguments.keys == setOf("class", ARGUMENT)) { "3.a.7 requires exactly one class and its authorization" }
        require(arguments["class"] in CLASSES) { "3.a.7 rejects broad, combined or unrelated selections" }
        require(arguments[ARGUMENT] == VALUE) { "3.a.7 authorization does not match" }
    }
}

/** Test APK only. Starts a plain Application, so nothing of VELA's startup runs. */
class Phase3a7Runner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, Application::class.java.name, context)

    override fun onCreate(arguments: Bundle) {
        Phase3a7Authorization.validate(arguments.keySet().associateWith(arguments::getString))
        super.onCreate(arguments)
    }
}

/**
 * One newly created directory under the target application's cache, owned by one test. It holds only disposable
 * databases and references. Cleanup deletes only what the test created there, never recursively beyond it.
 */
internal class Phase3a7Sandbox : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target: Context = instrumentation.targetContext
    private val previousPolicy: StrictMode.ThreadPolicy = StrictMode.getThreadPolicy()
    val owner: String = UUID.randomUUID().toString()
    val directory: File

    init {
        assertEquals(Phase3a7Runner::class.java, instrumentation.javaClass)
        Phase3a7Authorization.validate(InstrumentationRegistry.getArguments().keySet()
            .associateWith { InstrumentationRegistry.getArguments().getString(it) })
        assertEquals(Application::class.java, target.applicationContext.javaClass)
        assertFalse(BuildConfig.MANUAL_PAPER_SUBMIT_COMPILED)
        assertEquals("", BuildConfig.ALPACA_TEST_KEY_ID)
        assertEquals("", BuildConfig.ALPACA_TEST_SECRET)
        check(target.packageName == "com.vela.android.lab" && target.applicationInfo.uid == Process.myUid())
        StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectNetwork().penaltyDeathOnNetwork().build())
        val cache = MarketDatasetR1StoragePaths.establishCacheParent(target.dataDir.canonicalFile, target.cacheDir)
        directory = Files.createTempDirectory(cache.toPath(), "vela-3a7-").toFile().canonicalFile
        check(directory.parentFile == cache)
        assertTrue(File(directory, MARKER).createNewFile())
        File(directory, MARKER).writeText(owner)
        val databases = File(target.dataDir, "databases").canonicalFile
        check(!directory.toPath().startsWith(databases.toPath()))
    }

    fun file(name: String): File {
        require(name.matches(Regex("[a-z0-9._-]{1,64}")) && name != MARKER)
        return File(directory, name)
    }

    /** A context whose database path is a file inside this directory, for the published V1 factory. */
    fun databaseContext(file: File): Context = object : ContextWrapper(target) {
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File {
            require(name == "vela_market_dataset.db") { "unexpected database name" }
            return file
        }
    }

    override fun close() {
        try {
            check(File(directory, MARKER).readText() == owner)
            // Depth first, only inside the owned directory, refusing links.
            directory.walkBottomUp().forEach { entry ->
                check(entry.canonicalFile.toPath().startsWith(directory.toPath()) && !Files.isSymbolicLink(entry.toPath()))
                Files.delete(entry.toPath())
            }
        } finally { StrictMode.setThreadPolicy(previousPolicy) }
    }

    private companion object { const val MARKER = ".owner-3a7" }
}

/** Synthetic evidence only: the test feed, a fake symbol and a stated test time. None of it is market data. */
internal object Phase3a7Fixtures {
    val source = MarketSourceIdentity(MarketProviderId.ALPACA, MarketFeedId.TEST, MarketSourceClass.SYNTHETIC)
    val config = DatasetAdapterConfig(source, DatasetAssetClass.SYNTHETIC)
    val dataset = DatasetId("3a7-runtime-synthetic")
    const val SYMBOL = "FAKEPACA"
    /** 2020-01-01T00:00:00Z. A fixed test epoch. */
    const val EPOCH = 1_577_836_800L

    fun time(second: Long) = MarketTimestamp(EPOCH + second, 0)

    /** A stand in for trusted time. It states the test time and is not a time source of any kind. */
    class TestTime(@Volatile var second: Long = 0) {
        private val elapsed = AndroidElapsedClock()
        val admission = TimeAdmission(ClockAdmissionPolicy(1, 5_000_000_000, 86_400_000_000_000, 600_000_000_000,
            60_000_000_000, 1_000_000_000),
            TrustedTimeSource { TrustedTimeSample(time(second), elapsed.elapsedNanos(), 0) }, elapsed)
    }

    fun bar(minute: Long, close: String = "2.00", type: String = "b") = "{\"T\":\"$type\",\"S\":\"$SYMBOL\",\"o\":1.00," +
        "\"h\":3,\"l\":1,\"c\":$close,\"t\":\"${Instant.ofEpochSecond(EPOCH + minute * 60)}\",\"v\":10}"

    fun quote(index: Int, minute: Long) = "{\"T\":\"q\",\"S\":\"$SYMBOL\",\"bp\":1.${index % 1000},\"ap\":2.5," +
        "\"t\":\"${Instant.ofEpochSecond(EPOCH + minute * 60)}\"}"
}

/** One disposable V2 dataset in a sandbox, with the Android storage adapter and the file reference store. */
internal class Phase3a7Dataset(val sandbox: Phase3a7Sandbox, name: String) : AutoCloseable {
    val database: File = sandbox.file("$name.db")
    val storage = AndroidDurableDatasetStorage(database)
    val references = FileTrustedReferenceStore(sandbox.file("$name-integrity").toPath(), Phase3a7Fixtures.dataset)
    val time = Phase3a7Fixtures.TestTime()
    private val owners = mutableListOf<DurableDataset>()

    private fun track(result: DurableOpen): DurableDataset {
        assertTrue("$result", result is DurableOpen.Opened)
        return (result as DurableOpen.Opened).dataset.also { owners += it }
    }

    fun create(capacity: DurableCapacity = DurableCapacity()): DurableDataset = track(DurableDataset.create(storage,
        references, references.ownershipLock(), Phase3a7Fixtures.dataset, capacity = capacity))
    fun open(capacity: DurableCapacity = DurableCapacity()): DurableDataset = track(DurableDataset.open(storage,
        references, references.ownershipLock(), Phase3a7Fixtures.dataset, capacity))
    fun tryOpen(): DurableOpen = DurableDataset.open(storage, references, references.ownershipLock(),
        Phase3a7Fixtures.dataset).also { if (it is DurableOpen.Opened) owners += it.dataset }

    fun reader(): MarketReaderOpen = DurableDataset.openReader(storage, references, Phase3a7Fixtures.dataset)

    fun collector(dataset: DurableDataset, limits: DurableCollectorLimits = DurableCollectorLimits()) =
        DurableCollector(dataset, Phase3a7Fixtures.config, time.admission, limits)

    fun begin(collector: DurableCollector, id: String, second: Long) {
        time.second = maxOf(time.second, second)
        val started = collector.start(CollectorSessionRequest(IngestSessionId(id), Phase3a7Fixtures.source,
            DatasetAssetClass.SYNTHETIC, listOf(Phase3a7Fixtures.SYMBOL)), Phase3a7Fixtures.time(second))
        assertEquals(DurableStart.Started(IngestSessionId(id)), started)
    }

    fun input(text: String, second: Long): CollectorInput {
        time.second = maxOf(time.second, second)
        return CollectorInput(text, Phase3a7Fixtures.time(second), Phase3a7Fixtures.time(second))
    }

    fun schemaFingerprint(): String = MarketDatasetSchemaV2.fingerprint

    /** Ends the owners as a process death would for locks and connections. Nothing else is written. */
    fun closeOwners() { owners.forEach { it.close() }; owners.clear() }

    override fun close() = closeOwners()
}
