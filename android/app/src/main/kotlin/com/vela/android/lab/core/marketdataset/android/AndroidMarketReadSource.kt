package com.vela.android.lab.core.marketdataset.android

import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteTableLockedException
import com.vela.android.lab.core.marketdataset.storage.MarketSqlReadConnection
import com.vela.android.lab.core.marketdataset.storage.MarketSqlReadSource
import com.vela.android.lab.core.marketdataset.storage.MarketStorageError
import com.vela.android.lab.core.marketdataset.storage.MarketStorageException
import java.io.File

/**
 * Read only access to one dataset file on Android. The file is opened with OPEN_READONLY and without
 * CREATE_IF_NECESSARY, so a missing path is never created and SQLite itself refuses writes. It performs no schema
 * initialization and offers no statement execution.
 *
 * Compiled only: none of this has run on Android.
 */
internal class AndroidMarketReadSource(private val file: File) : MarketSqlReadSource {
    override fun exists(): Boolean = file.isFile

    override fun connect(): MarketSqlReadConnection {
        if (!file.isFile) throw MarketStorageException(MarketStorageError.SQL_FAILURE, "MISSING")
        val parameters = SQLiteDatabase.OpenParams.Builder()
            .setOpenFlags(SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            // Android's default corruption handler can delete files. Evidence must be preserved.
            .setErrorHandler(DatabaseErrorHandler {
                throw MarketStorageException(MarketStorageError.DATA_INTEGRITY_ERROR, "SQLITE_CORRUPTION")
            })
            .build()
        val db = mapped { SQLiteDatabase.openDatabase(file, parameters) }
        try {
            mapped {
                // Connection settings the schema verification requires. They write nothing to the file.
                setting(db, "PRAGMA foreign_keys=ON")
                setting(db, "PRAGMA recursive_triggers=ON")
            }
            if (!db.isReadOnly || db.isWriteAheadLoggingEnabled) {
                // One read transaction relies on one connection; write ahead logging would allow several.
                throw MarketStorageException(MarketStorageError.INCOMPATIBLE_SCHEMA, "READ_CONNECTION")
            }
        } catch (failure: Throwable) {
            db.close()
            throw failure
        }
        return AndroidReadConnection(db)
    }

    private fun setting(db: SQLiteDatabase, statement: String) {
        db.rawQuery(statement, null).use { it.moveToFirst() }
    }
}

/** The most rows one query materializes. Every query of the reader asks for far fewer or counts. */
internal const val ANDROID_READ_ROW_BOUND = 4_096

private class AndroidReadConnection(private val db: SQLiteDatabase) : MarketSqlReadConnection {
    override fun query(sql: String, arguments: List<String?>): List<Map<String, String?>> = mapped {
        if (!sql.startsWith("SELECT ") && !sql.startsWith("PRAGMA ")) {
            throw MarketStorageException(MarketStorageError.SQL_FAILURE, "READ_ONLY")
        }
        val bound = Array(arguments.size) {
            arguments[it] ?: throw MarketStorageException(MarketStorageError.SQL_FAILURE, "NULL_ARGUMENT")
        }
        db.rawQuery(sql, bound).use { cursor ->
            val names = cursor.columnNames
            val rows = ArrayList<Map<String, String?>>()
            while (cursor.moveToNext()) {
                if (rows.size >= ANDROID_READ_ROW_BOUND) {
                    throw MarketStorageException(MarketStorageError.SQL_FAILURE, "ROW_BOUND")
                }
                rows.add(names.indices.associate { index ->
                    names[index] to when (cursor.getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        // Integers read back as their exact decimal text.
                        Cursor.FIELD_TYPE_STRING, Cursor.FIELD_TYPE_INTEGER -> cursor.getString(index)
                        // Every query selects text and integers. A float or a blob is never converted.
                        else -> throw MarketStorageException(MarketStorageError.DATA_INTEGRITY_ERROR, "COLUMN_TYPE")
                    }
                })
            }
            rows
        }
    }

    /**
     * A savepoint opens a deferred transaction, which holds one view of the database until it is released. The platform
     * transaction methods before API 35 start immediate or exclusive transactions, which a read only database refuses.
     * That every query runs on the same connection, and sees the same state, has to be validated on a device.
     */
    override fun <T> readTransaction(block: () -> T): T {
        mapped { db.execSQL("SAVEPOINT market_read") }
        var done = false
        try {
            val result = block()
            done = true
            return result
        } finally {
            // A read has nothing to roll back: releasing the outermost savepoint ends the transaction either way.
            try {
                mapped { db.execSQL("RELEASE market_read") }
            } catch (failure: MarketStorageException) {
                // A failure while ending an already failed read must not replace the first one.
                if (done) throw failure
            }
        }
    }

    override fun close() = db.close()
}

private inline fun <T> mapped(block: () -> T): T = try {
    block()
} catch (_: SQLiteDatabaseLockedException) {
    throw MarketStorageException(MarketStorageError.SQL_BUSY)
} catch (_: SQLiteTableLockedException) {
    throw MarketStorageException(MarketStorageError.SQL_BUSY)
} catch (_: SQLiteException) {
    throw MarketStorageException(MarketStorageError.SQL_FAILURE)
}
