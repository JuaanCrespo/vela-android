package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.7, audit finding N18: the row count of a verified traversal has its own test. A read source silently loses the last
 * row of one traversal, as a faulty adapter could, while SQLite reports nothing; the lost row is damaged, so any answer
 * would be an answer over unjudged damage. Only the count can object.
 */
class TraversalCountTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()

    @AfterEach fun close() = rigs.forEach { it.close() }

    private class RowLosing(private val real: JdbcReadSource, private val prefix: String) : MarketSqlReadSource {
        var lost = 0
        override fun exists() = real.exists()
        override fun connect(): MarketSqlReadConnection {
            val connection = real.connect()
            return object : MarketSqlReadConnection {
                override fun query(sql: String, arguments: List<String?>): List<Map<String, String?>> {
                    val rows = connection.query(sql, arguments)
                    return if (sql.startsWith(prefix) && rows.isNotEmpty()) { lost++; rows.dropLast(1) } else rows
                }
                override fun <T> readTransaction(block: () -> T): T = connection.readTransaction(block)
                override fun close() = connection.close()
            }
        }
    }

    private fun scenario(name: String, prefix: String, damage: HistoryRig.() -> Unit) {
        val rig = HistoryRig(temp, name).also { rigs += it }
        rig.original(0, session = "A"); rig.original(1, session = "B"); rig.original(2, session = "Z")
        rig.damage()
        val source = RowLosing(rig.source, prefix)
        val reader = (MarketDatasetReader.open(source, historyDataset) as MarketReaderOpen.Opened).reader
        reader.use {
            val repository = MarketHistoryRepository(reader, HistoryLimits())
            val results = listOf("sessions" to repository.sessions(), "instruments" to repository.instruments(),
                "storedRange" to repository.storedRange(iexConfig.source), "capture" to repository.capture(request()),
                "verified" to repository.verified { it.sessions() }.value())
            assertTrue(source.lost > 0, "$name: no row was lost")
            assertEquals(emptyList<String>(), results.filter { it.second.answered() }.map { it.first }, "$name: reads answered")
            for ((read, result) in results) {
                assertTrue(result is HistoryResult.IntegrityFailure, "$name $read: $result")
            }
        }
    }

    @Test fun `a damaged receipt lost from its traversal refuses every current read`() =
        scenario("receipts", "SELECT raw_receipts.rowid AS anchor") {
            assertEquals(1, damage("raw_receipts",
                "UPDATE raw_receipts SET event_type=CAST(X'41FF' AS TEXT) WHERE session_id='Z'"))
        }

    @Test fun `a damaged revision lost from its traversal refuses every current read`() =
        scenario("revisions", "SELECT canonical_revisions.rowid AS anchor") {
            assertEquals(1, damage("canonical_revisions", "UPDATE canonical_revisions SET close_value=CAST(X'41FF' AS TEXT) " +
                "WHERE rowid=(SELECT MAX(rowid) FROM canonical_revisions)"))
        }

    @Test fun `a damaged session lost from its traversal refuses every current read`() =
        scenario("sessions", "SELECT ingest_sessions.rowid AS anchor") {
            assertEquals(1, damage("ingest_sessions",
                "INSERT INTO ingest_sessions VALUES('ZZ',CAST(X'41FF' AS TEXT),'IEX','REAL_PROVIDER')"))
            assertEquals(1, damage("session_high_water", "INSERT INTO session_high_water VALUES('ZZ',NULL)"))
        }
}
