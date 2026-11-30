package com.vela.android.lab.core.marketdataset.ingestion

import java.io.File
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DatasetIngestionIsolationTest {
    private val app = listOf(File("."), File("app"), File("android/app")).first { File(it, "src/main/kotlin").isDirectory }
    private val main = File(app, "src/main/kotlin")
    private val root = File(main, "com/vela/android/lab/core/marketdataset/ingestion")
    @Test fun `new ingestion is explicit offline pure and has no operational consumers`() {
        val sources = root.walkTopDown().filter { it.extension == "kt" }.toList()
        // 3.a.4 sources, the 3.a.5 writer contract and its writer, and the admission rules 3.a.7 shares between writers.
        assertEquals(8, sources.size)
        sources.forEach {
            val text = it.readText().replace("com.vela.android.lab.", "vela.")
            assertFalse(Regex("androidx?\\.|okhttp|retrofit|java\\.net|java\\.io|java\\.nio|db\\.room|data\\.paper|data\\.market|VelaLabApplication|WorkManager|AlarmManager|ViewModel").containsMatchIn(text), it.name)
            assertFalse(Regex("Instant\\.now|System\\.(currentTimeMillis|nanoTime)|UUID|Random|\\bDouble\\b|\\bFloat\\b|toDouble\\(|getDouble\\(|toEpochMilli|JSONObject|JSONArray|launch\\s*\\{|async\\s*\\{").containsMatchIn(text), it.name)
        }
        // The only consumers are the unwired collector, the read-only history package, which uses the pure
        // canonicalizer, and since 3.a.7 the unwired durable path and its Android factory.
        val consumers = listOf("collector", "history", "durable", "android")
            .map { File(main, "com/vela/android/lab/core/marketdataset/$it") }
        main.walkTopDown().filter { file -> file.extension == "kt" && !file.toPath().startsWith(root.toPath()) &&
            consumers.none { file.toPath().startsWith(it.toPath()) } }.forEach {
            assertFalse(it.readText().contains("marketdataset.ingestion"), "Unexpected runtime consumer: ${it.name}")
        }
    }
    @Test fun `versions and V1 schema remain frozen and quarantine is explicitly nondurable`() {
        val source = File(root, "DatasetIngestionModels.kt").readText()
        assertTrue(source.contains("ParserVersion(1)")); assertTrue(source.contains("DatasetSchemaVersion(1)"))
        assertTrue(source.contains("CanonicalizationVersion(1)")); assertTrue(source.contains("In-memory quarantine only"))
        val schema = File(main, "com/vela/android/lab/core/marketdataset/storage/MarketDatasetSchema.kt").readText()
        assertTrue(schema.contains("const val VERSION = 1"))
        assertTrue(File(main, "com/vela/android/lab/db/room/VelaDatabase.kt").readText().contains("version = 9,"))
    }
    @Test fun `boundary has one explicit append and no retry scheduler or production opening`() {
        val text = File(root, "OfflineDatasetBatchIngestor.kt").readText()
        assertEquals(1, Regex("store\\.append\\(").findAll(text).count())
        assertFalse(text.contains("AndroidMarketDatasetDatabase")); assertFalse(text.contains("Thread.sleep"))
        assertFalse(text.contains("while (")); assertFalse(text.contains("GlobalScope"))
    }
}
