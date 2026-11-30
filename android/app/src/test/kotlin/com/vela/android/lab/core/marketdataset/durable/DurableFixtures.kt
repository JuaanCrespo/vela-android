package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.history.request as historyRequest
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

/** A process that dies: nothing catches it as an ordinary failure, and no cleanup of the protocol runs. */
internal class SimulatedCrash : Error("simulated process death")

/** One disposable V2 file with SQLite's own connections. busyTimeout applies to writing connections. */
internal class JdbcDurableStorage(val file: Path) : DurableDatasetStorage {
    var busyTimeout = 5000
    /** Wraps every writing connection, to inject faults. */
    var wrap: (MarketSqlConnection) -> MarketSqlConnection = { it }
    val reads = JdbcReadSource(file)

    override fun exists(): Boolean = Files.exists(file)
    override fun connect(create: Boolean): MarketSqlConnection {
        check(create || Files.exists(file))
        val connection = JdbcMarketConnection(file)
        connection.execute("PRAGMA busy_timeout=$busyTimeout")
        return wrap(connection)
    }
    override fun readSource(): MarketSqlReadSource = reads
}

/**
 * Trusted time as a test states it. now is in epoch seconds; the elapsed clock moves only when a test moves it. It
 * stands for no real time source.
 */
internal class FakeTrustedClock(now: Long = 0) {
    val now = AtomicLong(now)
    val elapsed = AtomicLong(0)
    @Volatile var available = true
    @Volatile var uncertaintyNanos = 0L
    /** Elapsed time at which the sample claims to have been taken; null follows the elapsed clock. */
    @Volatile var sampledAt: Long? = null

    val source = TrustedTimeSource {
        if (!available) null else TrustedTimeSample(MarketTimestamp(this.now.get(), 0), sampledAt ?: elapsed.get(), uncertaintyNanos)
    }
    val monotonic = ElapsedClock { elapsed.get() }

    fun admission(policy: ClockAdmissionPolicy = testPolicy) = TimeAdmission(policy, source, monotonic)
}

internal const val SECOND = 1_000_000_000L

/** Test values only: no production tolerance has been chosen. */
internal val testPolicy = ClockAdmissionPolicy(version = 1, maxDeclaredAheadNanos = 5 * SECOND,
    maxReceiptBehindNanos = 86_400 * SECOND, maxEventAheadNanos = 120 * SECOND, maxSampleAgeNanos = 60 * SECOND,
    maxUncertaintyNanos = SECOND)

internal val durableDataset = DatasetId("3a7-disposable")

/** One disposable dataset with its reference in a separate directory, a lock and a fake trusted clock. */
internal class DurableRig(directory: Path, name: String = "durable", val datasetId: DatasetId = durableDataset) :
    AutoCloseable {
    val root: Path = Files.createDirectories(directory.resolve(name))
    val storage = JdbcDurableStorage(root.resolve("market-v2.db"))
    val references = FileTrustedReferenceStore(root.resolve("integrity"), datasetId)
    val clock = FakeTrustedClock(1_000)
    val admission = clock.admission()
    private val opened = mutableListOf<DurableDataset>()
    private val readers = mutableListOf<MarketDatasetReader>()

    fun lock(): OwnershipLock = references.ownershipLock()

    private fun track(result: DurableOpen): DurableDataset {
        assertTrue(result is DurableOpen.Opened, "$result")
        return (result as DurableOpen.Opened).dataset.also { opened += it }
    }

    fun create(origin: DatasetOrigin = DatasetOrigin.NATIVE, store: TrustedReferenceStore = references,
        capacity: DurableCapacity = DurableCapacity()): DurableDataset =
        track(DurableDataset.create(storage, store, lock(), datasetId, origin, capacity))

    fun open(store: TrustedReferenceStore = references, lock: OwnershipLock = lock(),
        capacity: DurableCapacity = DurableCapacity()): DurableDataset =
        track(DurableDataset.open(storage, store, lock, datasetId, capacity))

    fun tryOpen(): DurableOpen = DurableDataset.open(storage, references, lock(), datasetId)
        .also { if (it is DurableOpen.Opened) opened += it.dataset }

    fun collector(dataset: DurableDataset, limits: DurableCollectorLimits = DurableCollectorLimits()) =
        DurableCollector(dataset, iexConfig, admission, limits)

    fun reader(capacity: DurableCapacity = DurableCapacity()): MarketDatasetReader {
        val result = DurableDataset.openReader(storage, references, datasetId, capacity)
        assertTrue(result is MarketReaderOpen.Opened, "$result")
        return (result as MarketReaderOpen.Opened).reader.also { readers += it }
    }

    fun repository(limits: HistoryLimits = HistoryLimits(), capacity: DurableCapacity = DurableCapacity()) =
        MarketHistoryRepository(reader(capacity), limits)

    fun reference(): TrustedReference = (references.load() as ReferenceLoad.Loaded).reference

    /** Rows of one table as SQLite holds them. */
    fun rows(table: String, clause: String = ""): List<Map<String, String?>> =
        JdbcMarketConnection(storage.file).use { it.query("SELECT * FROM $table $clause") }

    fun count(table: String): Long = JdbcMarketConnection(storage.file).use { it.count(table) }

    fun dump() = MarketDatasetSchemaV2.tables.keys.associateWith { rows(it, "ORDER BY rowid") }

    /** A change from outside the application: the table's triggers removed and restored, constraints off. */
    fun damage(table: String, statement: String): Int =
        DriverManager.getConnection("jdbc:sqlite:${storage.file.toAbsolutePath()}").use { connection ->
            val triggers = MarketDatasetSchemaV2.triggers.filter { it.value.contains(" ON $table ") }
            connection.createStatement().use { s ->
                s.execute("PRAGMA foreign_keys=OFF"); s.execute("PRAGMA ignore_check_constraints=ON")
                triggers.keys.forEach { s.execute("DROP TRIGGER $it") }
                try { s.executeUpdate(statement) } finally { triggers.values.forEach { s.execute(it) } }
            }
        }

    /** The process holding these objects ends: connections and locks are released and nothing else happens. */
    fun processDeath() {
        readers.forEach { it.close() }; readers.clear()
        opened.forEach { it.close() }; opened.clear()
    }

    override fun close() = processDeath()
}

internal fun DurableCollector.begin(id: String = "S1", at: Long = 1_000): IngestSessionId {
    val result = start(CollectorSessionRequest(IngestSessionId(id), iexConfig.source, iexConfig.assetClass, listOf("SPY")),
        stamp(at))
    assertEquals(DurableStart.Started(IngestSessionId(id)), result)
    return IngestSessionId(id)
}

/** Offers one frame with the trusted clock at its declared availability. */
internal fun DurableCollector.deliver(rig: DurableRig, text: String, at: Long): CollectorOffer {
    rig.clock.now.set(maxOf(rig.clock.now.get(), at))
    return offer(CollectorInput(text, stamp(at), stamp(at)))!!
}

/** Delivers and processes one frame. */
internal fun DurableCollector.store(rig: DurableRig, text: String, at: Long): CollectorFrameResult {
    assertEquals(CollectorOfferStatus.QUEUED, deliver(rig, text, at).status)
    return processBatch(stamp(at)).frames.single()
}

/** A bar of minute m, which starts at second m*60. */
internal fun candle(minute: Long, close: String = "2.00", type: String = "b"): String = minuteBar(minute, close, type)

/** A small history: minute 0 corrected, a quote, a trade and minute 1; one session, then stopped. */
internal fun DurableRig.collectMixed(dataset: DurableDataset, session: String = "S1"): IngestSessionId {
    val collector = collector(dataset)
    val id = collector.begin(session)
    collector.store(this, candle(17, "2.00"), 1_100)
    collector.store(this, candle(17, "3", "u"), 1_160)
    collector.store(this, quote(time = minuteText(17)), 1_165)
    collector.store(this, """{"T":"t","S":"SPY","p":1,"s":1,"i":7,"t":"${minuteText(17)}"}""", 1_170)
    collector.store(this, candle(17, "3", "u"), 1_180)
    collector.store(this, candle(18, "2.5"), 1_200)
    assertTrue(collector.stop(stamp(1_200)).recorded)
    return id
}

internal fun durableRequest(cutoff: Long = 1_000_000) = historyRequest(cutoff = stamp(cutoff), to = stamp(360_000))
