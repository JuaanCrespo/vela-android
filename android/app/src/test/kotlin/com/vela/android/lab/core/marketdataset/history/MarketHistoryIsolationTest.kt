package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.storage.MarketDatasetReader
import com.vela.android.lab.core.marketdataset.storage.MarketDatasetStore
import com.vela.android.lab.core.marketdataset.storage.MarketReadView
import java.io.File
import java.lang.reflect.Modifier
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Enforces the 3.a.6 read-only boundary and keeps historical reading unwired in the application. */
class MarketHistoryIsolationTest {
    private val app = listOf(File("."), File("app"), File("android/app")).first { File(it, "src/main/kotlin").isDirectory }
    private val main = File(app, "src/main/kotlin")
    private val dataset = File(main, "com/vela/android/lab/core/marketdataset")
    private fun sources(name: String) = File(dataset, name).walkTopDown().filter { it.extension == "kt" }.toList()
    private fun code(file: File) = file.readText().replace(Regex("(?s)/\\*.*?\\*/|(?m)//[^\\r\\n]*"), "")
    private fun imports(file: File) = Regex("(?m)^import ([^\\r\\n]+)").findAll(file.readText()).map { it.groupValues[1] }.toList()

    @Test fun `history consumers cannot name any write capability`() {
        val history = sources("history")
        assertEquals(setOf("HistoryModels.kt", "MarketHistoryRepository.kt", "MarketHistorySummary.kt",
            "MarketReplayClock.kt", "MarketSnapshot.kt", "MinuteGroupVerifier.kt", "SemanticIntegritySweep.kt",
            "SnapshotHistory.kt", "VerifiedScope.kt"), history.map { it.name }.toSet())
        val writes = Regex("MarketDatasetStore|AndroidMarketDatasetDatabase|MarketAppendBatch|MarketReplayContext|" +
            "MarketSqlConnection|OfflineDatasetBatchIngestor|StoreBackedEvidenceWriter|ValidatedEvidenceWriter|" +
            "\\.append\\(|\\.execute\\(|\\.insert\\(|AlpacaDatasetParser|marketdataset\\.collector")
        for (file in history) {
            assertFalse(writes.containsMatchIn(code(file)), file.name)
            for (import in imports(file).filter { it.startsWith("com.vela") }) {
                val short = import.removePrefix("com.vela.android.lab.core.marketdataset.")
                assertTrue(short.startsWith("domain.") || short == "storage.*" || short.startsWith("storage.Stored") ||
                    short.startsWith("storage.Market") || short in setOf("ingestion.DatasetAdapterConfig",
                    "ingestion.DatasetIngestionReason", "ingestion.MinuteBarCanonicalizer"), "${file.name}: $import")
            }
            assertFalse(Regex("androidx?\\.|okhttp|retrofit|java\\.net|java\\.io|java\\.nio|kotlinx\\.coroutines|" +
                "Thread\\(|Timer\\(|Instant\\.now|currentTimeMillis|nanoTime|ZoneId|TimeZone|systemDefault|LocalDate\\.now|" +
                "UUID|Random|\\bDouble\\b|\\bFloat\\b|toDouble\\(|WorkManager|ViewModel|data\\.paper|db\\.room")
                .containsMatchIn(code(file).replace("com.vela.android.lab.", "vela.")), file.name)
        }
    }

    @Test fun `the reader file issues only bounded reads and no schema or data statement`() {
        val reader = code(File(dataset, "storage/MarketDatasetReader.kt"))
        assertFalse(Regex("\"[^\"]*\\b(INSERT|UPDATE|DELETE|CREATE|DROP|ALTER|REPLACE|ATTACH|VACUUM|BEGIN|COMMIT)\\b")
            .containsMatchIn(reader))
        assertFalse(Regex("sql\\.execute|\\.insert\\(|MarketDatasetStore|MarketAppendBatch").containsMatchIn(reader))
        val statements = Regex("\"(SELECT|PRAGMA)[^\"]*\"").findAll(reader).map { it.value }.toList()
        assertTrue(statements.size > 10)
        assertTrue(statements.filter { it.startsWith("\"PRAGMA") }.all { it.startsWith("\"PRAGMA integrity_check(") },
            statements.toString())
    }

    @Test fun `neither the reader nor the repository exposes a way to write`() {
        val write = setOf(MarketDatasetStore::class.java)
        for (type in listOf(MarketDatasetReader::class.java, MarketReadView::class.java, MarketHistoryRepository::class.java,
            SemanticIntegritySweep::class.java, SnapshotHistory::class.java, MarketReplayClock::class.java)) {
            val methods = type.declaredMethods.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && !it.isBridge }
            assertTrue(methods.none { it.name.startsWith("append") || it.name.startsWith("insert") || it.name == "execute" },
                type.name)
            assertTrue(methods.none { it.returnType in write || it.parameterTypes.any { parameter -> parameter in write } }, type.name)
            assertTrue(type.declaredFields.none { it.type in write }, type.name)
        }
        assertEquals(listOf(MarketDatasetReader::class.java, HistoryLimits::class.java),
            MarketHistoryRepository::class.java.constructors.maxByOrNull { it.parameterCount }!!.parameterTypes.toList()
                .take(2))
    }

    @Test fun `no application code opens a reader or constructs the history boundary`() {
        // Since 3.a.7 the durable path and the explicit Android factory open readers; neither is wired.
        val owners = listOf("history", "storage", "durable", "android").map { File(dataset, it).toPath() }
        main.walkTopDown().filter { file -> file.extension == "kt" && owners.none { file.toPath().startsWith(it) } }.forEach {
            assertFalse(Regex("MarketDatasetReader|MarketHistoryRepository\\(|SemanticIntegritySweep\\(|MarketSqlReadSource|" +
                "MarketHistorySummaries").containsMatchIn(it.readText()), it.name)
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
