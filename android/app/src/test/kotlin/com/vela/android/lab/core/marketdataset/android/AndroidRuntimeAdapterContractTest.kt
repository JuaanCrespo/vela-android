package com.vela.android.lab.core.marketdataset.android

import com.vela.android.lab.core.marketdataset.domain.MarketSourceClass
import com.vela.android.lab.core.marketdataset.integrity.ReferenceAssurance
import java.io.File
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Source contracts and the pure blocker rule only: nothing here executes Android or proves its behavior. */
class AndroidRuntimeAdapterContractTest {
    private val app = listOf(File("."), File("app"), File("android/app")).first { File(it, "src/main/kotlin").isDirectory }
    private val main = File(app, "src/main/kotlin")
    private val root = File(main, "com/vela/android/lab/core/marketdataset")
    private fun code(name: String) = File(root, "android/$name.kt").readText().replace(Regex("(?s)/\\*.*?\\*/|(?m)//[^\\r\\n]*"), "")

    @Test fun `the read source opens read only, never creates and preserves a corrupt file`() {
        val reader = code("AndroidMarketReadSource")
        for (required in listOf("override fun exists(): Boolean = file.isFile", "SQLiteDatabase.OPEN_READONLY",
            "SQLiteDatabase.NO_LOCALIZED_COLLATORS", "setErrorHandler(DatabaseErrorHandler", "SQLITE_CORRUPTION",
            "db.isReadOnly", "db.isWriteAheadLoggingEnabled", ".use { cursor ->", "SAVEPOINT market_read",
            "RELEASE market_read", "ANDROID_READ_ROW_BOUND", "COLUMN_TYPE",
            "NULL_ARGUMENT", "SQL_BUSY", "\"SELECT \"", "\"PRAGMA \"")) {
            assertTrue(reader.contains(required), required)
        }
        assertFalse(Regex("CREATE_IF_NECESSARY|OPEN_READWRITE|execSQL\\(\"(INSERT|UPDATE|DELETE|CREATE|DROP|ALTER)|" +
            "\\.insert\\(|\\.update\\(|enableWriteAheadLogging|mkdirs|createNewFile|deleteDatabase|getDouble|getFloat|" +
            "getLong\\(|getBlob|PRAGMA user_version=|beginTransaction").containsMatchIn(reader), "a write path")
        assertFalse(reader.contains("MarketSqlConnection"), "no statement execution is offered")
        // The only execSQL statements open and release the read transaction.
        assertEquals(2, Regex("execSQL\\(").findAll(reader).count())
    }

    @Test fun `the writing adapter matches the published durability settings and creates only on request`() {
        val writer = code("AndroidDurableDatasetStorage")
        for (required in listOf("SQLiteDatabase.OPEN_READWRITE", "if (create) SQLiteDatabase.CREATE_IF_NECESSARY else 0",
            ".setJournalMode(\"DELETE\").setSynchronousMode(\"FULL\")", "db.setForeignKeyConstraintsEnabled(true)",
            "PRAGMA recursive_triggers=ON", "setErrorHandler(DatabaseErrorHandler", "if (!create && !file.isFile)",
            "journal != \"delete\" || synchronous != 2", "SystemClock.elapsedRealtimeNanos()",
            "AndroidMarketDatasetDatabase.AndroidConnection(db)")) {
            assertTrue(writer.contains(required), required)
        }
        assertFalse(Regex("currentTimeMillis|System\\.nanoTime|Instant\\.now|deleteDatabase").containsMatchIn(writer))
    }

    @Test fun `the factories are explicit, keep the reference outside backups and block real collection`() {
        val factory = code("MarketDatasetRuntimeFactory")
        assertTrue(factory.contains("noBackupFilesDir"))
        assertFalse(Regex("startService|startForeground|WorkManager|AlarmManager|\\.start\\(|WebSocket|okhttp|ContentProvider|" +
            "Application\\(\\)").containsMatchIn(factory))
        for (source in MarketSourceClass.values()) for (configured in listOf(true, false)) {
            for (assurance in ReferenceAssurance.values()) {
                val blockers = MarketDatasetRuntimeFactory.blockers(source, configured, assurance)
                if (source != MarketSourceClass.SYNTHETIC) {
                    assertTrue(RuntimeBlocker.REAL_COLLECTION_NOT_APPROVED in blockers, "$source")
                    assertTrue(RuntimeBlocker.ANDROID_RUNTIME_NOT_VALIDATED in blockers, "$source")
                    assertEquals(assurance != ReferenceAssurance.AUTHENTICATED,
                        RuntimeBlocker.REFERENCE_NOT_AUTHENTICATED in blockers)
                } else assertEquals(if (configured) emptySet<RuntimeBlocker>()
                    else setOf(RuntimeBlocker.TRUSTED_TIME_NOT_CONFIGURED), blockers)
                assertEquals(!configured, RuntimeBlocker.TRUSTED_TIME_NOT_CONFIGURED in blockers)
            }
        }
    }

    @Test fun `nothing outside the dataset package names a runtime entry point, and nothing ships a trusted time`() {
        val outside = main.walkTopDown().filter { it.extension == "kt" && !it.toPath().startsWith(root.toPath()) }.toList()
        assertTrue(outside.size > 50)
        for (file in outside) {
            assertFalse(Regex("MarketDatasetRuntimeFactory|DurableCollector\\(|DurableDataset\\.|AndroidDurableDatasetStorage|" +
                "AndroidMarketReadSource").containsMatchIn(file.readText()), file.name)
        }
        for (file in main.walkTopDown().filter { it.extension == "kt" }) {
            assertFalse(Regex(":\\s*TrustedTimeSource|:\\s*ReferenceAuthenticator\\b(?!\\?)").containsMatchIn(
                file.readText().replace("private val source: TrustedTimeSource", "")
                    .replace("private val authenticator: ReferenceAuthenticator? = null", "")
                    .replace("authenticator: ReferenceAuthenticator? = null", "")), "an implementation ships: ${file.name}")
        }
        assertFalse(File(app, "src/main/AndroidManifest.xml").readText().contains("marketdataset"))
    }
}
