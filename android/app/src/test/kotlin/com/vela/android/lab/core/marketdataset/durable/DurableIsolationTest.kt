package com.vela.android.lab.core.marketdataset.durable

import java.io.File
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** 3.a.7: the new packages stay offline, clock free, unwired and separate from execution. */
class DurableIsolationTest {
    private val app = listOf(File("."), File("app"), File("android/app")).first { File(it, "src/main/kotlin").isDirectory }
    private val main = File(app, "src/main/kotlin")
    private val dataset = File(main, "com/vela/android/lab/core/marketdataset")
    private fun sources(name: String) = File(dataset, name).walkTopDown().filter { it.extension == "kt" }.toList()
    private fun code(file: File) = file.readText().replace(Regex("(?s)/\\*.*?\\*/|(?m)//[^\\r\\n]*"), "")
        .replace("com.vela.android.lab.", "vela.")

    @Test fun `the packages are the declared files`() {
        assertEquals(setOf("FullEnvelope.kt", "ReferenceStore.kt", "TrustedReference.kt"), sources("integrity").map { it.name }.toSet())
        assertEquals(setOf("DurableCollector.kt", "DurableDataset.kt", "DurableEvidenceWriter.kt", "DurableModels.kt",
            "LedgerAudit.kt", "SessionJournal.kt"), sources("durable").map { it.name }.toSet())
        assertEquals(setOf("CollectionReadiness.kt"), sources("readiness").map { it.name }.toSet())
        assertEquals(setOf("AndroidDurableDatasetStorage.kt", "AndroidMarketReadSource.kt", "MarketDatasetRuntimeFactory.kt"),
            sources("android").map { it.name }.toSet())
    }

    @Test fun `no network, service, background work, wall clock, randomness or execution code`() {
        for (file in sources("integrity") + sources("durable") + sources("readiness") + sources("android")) {
            assertFalse(Regex("okhttp|retrofit|java\\.net|WebSocket\\(|WorkManager|AlarmManager|startForeground|ViewModel|" +
                "kotlinx\\.coroutines|Thread\\(|Executor|Instant\\.now|currentTimeMillis|System\\.nanoTime|LocalDate\\.now|" +
                "UUID|Random|data\\.paper|data\\.market|db\\.room|RiskCore|\\bDouble\\b|\\bFloat\\b|toDouble\\(|" +
                "BuildConfig|credential|ALPACA_TEST").containsMatchIn(code(file)), file.name)
        }
        for (file in sources("integrity") + sources("durable") + sources("readiness")) {
            assertFalse(Regex("(?m)^import android").containsMatchIn(file.readText()), file.name)
        }
    }

    @Test fun `integrity and readiness depend only on the domain`() {
        for (file in sources("integrity") + sources("readiness")) {
            val used = Regex("(?m)^import vela\\.core\\.marketdataset\\.([a-z]+)").findAll(code(file)).map { it.groupValues[1] }
            assertTrue(used.all { it == "domain" }, "${file.name}: ${used.toList()}")
        }
    }

    @Test fun `only the durable path writes a V2 dataset and only through its commit protocol`() {
        val durable = sources("durable")
        for (file in durable) {
            if (file.name != "DurableDataset.kt") {
                assertFalse(Regex("appendWithin|insertRow|\\.append\\(|\\.insert\\(").containsMatchIn(code(file)), file.name)
            }
        }
        val dataset = code(durable.single { it.name == "DurableDataset.kt" })
        assertEquals(1, Regex("appendWithin\\(").findAll(dataset).count())
        assertEquals(1, Regex("fun commit\\(").findAll(dataset).count())
        assertFalse(dataset.contains("ALTER TABLE"))
    }
}
