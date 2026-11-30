package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.storage.MarketDatasetStore
import java.io.File
import java.lang.reflect.Modifier
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Enforces the 3.a.5 write boundary (finding V1) and keeps the offline collector unwired. */
class CollectorIsolationTest {
    private val app = listOf(File("."), File("app"), File("android/app")).first { File(it, "src/main/kotlin").isDirectory }
    private val main = File(app, "src/main/kotlin")
    private val dataset = File(main, "com/vela/android/lab/core/marketdataset")
    private fun sources(name: String) = File(dataset, name).walkTopDown().filter { it.extension == "kt" }.toList()
    private fun imports(file: File) = Regex("(?m)^import ([^\\r\\n]+)").findAll(file.readText()).map { it.groupValues[1] }.toList()
    private val storageNames = Regex("marketdataset\\.storage|MarketDatasetStore|AndroidMarketDatasetDatabase|MarketAppendBatch|" +
        "MarketReplayContext|MarketSqlConnection|CanonicalMarketBar|BarRevision|BarEvidence|OfflineDatasetBatchIngestor|" +
        "MinuteBarCanonicalizer|StoreBackedEvidenceWriter|\\.append\\(")

    @Test fun `collector cannot name storage canonical revisions or the ingestor`() {
        val collector = sources("collector")
        assertEquals(setOf("CollectorModels.kt", "CollectorStateMachine.kt", "OfflineCollectorSession.kt",
            "OfflineMarketCollector.kt", "TimeAdmission.kt"), collector.map { it.name }.toSet())
        val allowed = listOf("com.vela.android.lab.core.marketdataset.domain.", "com.vela.android.lab.core.marketdataset.quality.",
            "com.vela.android.lab.core.marketdataset.ingestion.")
        for (file in collector) {
            assertFalse(storageNames.containsMatchIn(file.readText()), file.name)
            assertTrue(imports(file).all { import -> allowed.any(import::startsWith) }, "${file.name}: ${imports(file)}")
        }
    }

    @Test fun `collector and quality have no network service clock thread or randomness`() {
        for (file in sources("collector") + sources("quality")) {
            val text = file.readText().replace("com.vela.android.lab.", "vela.")
            assertFalse(Regex("androidx?\\.|okhttp|retrofit|WebSocket\\(|java\\.net|java\\.io|java\\.nio|kotlinx\\.coroutines|" +
                "Thread\\(|Thread\\.|Timer\\(|Executor|Instant\\.now|currentTimeMillis|nanoTime|UUID|Random|WorkManager|" +
                "AlarmManager|ViewModel|data\\.paper|data\\.market|db\\.room|launch\\s*\\{|async\\s*\\{")
                .containsMatchIn(text), file.name)
        }
    }

    @Test fun `quality is pure and depends only on the domain`() {
        val quality = sources("quality")
        assertEquals(setOf("DatasetQualityEvaluator.kt", "DatasetQualityReport.kt", "SessionObservations.kt"),
            quality.map { it.name }.toSet())
        for (file in quality) {
            assertTrue(imports(file).all { it.startsWith("com.vela.android.lab.core.marketdataset.domain.") }, file.name)
            assertFalse(Regex("marketdataset\\.(storage|ingestion|collector)|trainingEligible|BarFinality\\.FINAL")
                .containsMatchIn(file.readText()), file.name)
        }
    }

    @Test fun `no application code constructs or references the collector`() {
        // Since 3.a.7 the durable path composes it, and the Android adapters supply its clock.
        val own = listOf("collector", "durable", "android").map { File(dataset, it).toPath() }
        main.walkTopDown().filter { file -> file.extension == "kt" && own.none { file.toPath().startsWith(it) } }.forEach {
            assertFalse(Regex("marketdataset\\.collector|OfflineMarketCollector|StoreBackedEvidenceWriter\\(")
                .containsMatchIn(it.readText()) && it.name != "StoreBackedEvidenceWriter.kt", it.name)
        }
        assertFalse(File(app, "src/main/AndroidManifest.xml").readText().contains("marketdataset"))
    }

    @Test fun `store backed writer publishes only through the validated ingestor`() {
        val writer = File(dataset, "ingestion/StoreBackedEvidenceWriter.kt").readText()
        assertEquals(1, Regex("ingestor\\.ingest\\(").findAll(writer).count())
        assertFalse(Regex("\\.append\\(|MarketAppendBatch|MarketReplayContext|CanonicalMarketBar\\(|BarRevision\\(|BarEvidence\\(")
            .containsMatchIn(writer))
        assertEquals(listOf("store.readHighWater(session)"),
            Regex("store\\.[A-Za-z]+\\([^)]*\\)").findAll(writer).map { it.value }.distinct().toList())
    }

    @Test fun `write capability accepts only wire text and receipt coordinates`() {
        val inputs: Set<Class<*>?> = setOf(String::class.java, IngestSessionId::class.java, IngestSequence::class.java,
            Int::class.javaPrimitiveType, MarketTimestamp::class.java)
        val outputs: Set<Class<*>> = setOf(DatasetAdapterConfig::class.java, SessionAvailability::class.java,
            FrameInspection::class.java, EvidenceWriteResult::class.java)
        val methods = ValidatedEvidenceWriter::class.java.declaredMethods.filterNot { it.isSynthetic }
        assertEquals(setOf("getConfig", "sessionAvailability", "inspect", "write"), methods.map { it.name }.toSet())
        for (method in methods) {
            assertTrue(method.parameterTypes.all { it in inputs }, method.toString())
            assertTrue(method.returnType in outputs, method.toString())
        }
    }

    @Test fun `neither the writer nor the collector exposes the store`() {
        val exposed = StoreBackedEvidenceWriter::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && !it.isBridge }.map { it.name }.toSet()
        assertEquals(setOf("getConfig", "sessionAvailability", "inspect", "write"), exposed)
        // Static fields are compiler metadata (Compose adds a public `$stable` marker to every class in the module).
        val state = StoreBackedEvidenceWriter::class.java.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
        assertTrue(state.any { it.type == MarketDatasetStore::class.java })
        assertTrue(state.all { Modifier.isPrivate(it.modifiers) })
        val collectorTypes = listOf(OfflineMarketCollector::class.java, OfflineCollectorSession::class.java)
        for (type in collectorTypes) {
            assertTrue(type.declaredFields.none { it.type == MarketDatasetStore::class.java }, type.name)
            assertTrue(type.declaredConstructors.flatMap { it.parameterTypes.toList() }.none { it == MarketDatasetStore::class.java })
            assertTrue(type.declaredMethods.none { it.returnType == MarketDatasetStore::class.java }, type.name)
        }
    }

    @Test fun `schema V1 and Room v9 stay unchanged`() {
        val schema = File(dataset, "storage/MarketDatasetSchema.kt").readText()
        assertTrue(schema.contains("const val VERSION = 1"))
        assertTrue(File(main, "com/vela/android/lab/db/room/VelaDatabase.kt").readText().contains("version = 9,"))
        assertFalse(File(app, "schemas/com.vela.android.lab.db.room.VelaDatabase/10.json").exists())
        assertEquals(7, sources("storage").size)
    }
}
