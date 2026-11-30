package com.vela.android.lab.core.marketdataset.android

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteTableLockedException
import android.os.SystemClock
import com.vela.android.lab.core.marketdataset.collector.ElapsedClock
import com.vela.android.lab.core.marketdataset.durable.DurableDatasetStorage
import com.vela.android.lab.core.marketdataset.storage.AndroidMarketDatasetDatabase
import com.vela.android.lab.core.marketdataset.storage.MarketSqlConnection
import com.vela.android.lab.core.marketdataset.storage.MarketSqlReadSource
import com.vela.android.lab.core.marketdataset.storage.MarketStorageError
import com.vela.android.lab.core.marketdataset.storage.MarketStorageException
import java.io.File

/**
 * One V2 dataset file on Android, with the writing configuration of the published V1 factory: rollback journal, full
 * synchronization, foreign keys and recursive triggers, and a corruption handler that preserves the file.
 *
 * Compiled only: none of this has run on Android.
 */
internal class AndroidDurableDatasetStorage(private val file: File) : DurableDatasetStorage {
    override fun exists(): Boolean = file.isFile

    override fun readSource(): MarketSqlReadSource = AndroidMarketReadSource(file)

    override fun connect(create: Boolean): MarketSqlConnection {
        if (!create && !file.isFile) throw MarketStorageException(MarketStorageError.SQL_FAILURE, "MISSING")
        if (create) {
            val directory = file.parentFile
            if (directory == null || !(directory.isDirectory || directory.mkdirs())) {
                throw MarketStorageException(MarketStorageError.SQL_FAILURE, "PRIVATE_DIRECTORY")
            }
        }
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS or
            (if (create) SQLiteDatabase.CREATE_IF_NECESSARY else 0)
        val parameters = SQLiteDatabase.OpenParams.Builder().setOpenFlags(flags)
            .setJournalMode("DELETE").setSynchronousMode("FULL")
            .setErrorHandler(DatabaseErrorHandler {
                throw MarketStorageException(MarketStorageError.DATA_INTEGRITY_ERROR, "SQLITE_CORRUPTION")
            })
            .build()
        try {
            val db = SQLiteDatabase.openDatabase(file, parameters)
            try {
                db.setForeignKeyConstraintsEnabled(true)
                db.execSQL("PRAGMA recursive_triggers=ON")
                val journal = db.rawQuery("PRAGMA journal_mode", null).use { it.moveToFirst(); it.getString(0) }
                val synchronous = db.rawQuery("PRAGMA synchronous", null).use { it.moveToFirst(); it.getInt(0) }
                if (journal != "delete" || synchronous != 2) {
                    throw MarketStorageException(MarketStorageError.INCOMPATIBLE_SCHEMA, "DURABILITY_SETTINGS")
                }
            } catch (failure: Throwable) {
                db.close()
                throw failure
            }
            return AndroidMarketDatasetDatabase.AndroidConnection(db)
        } catch (_: SQLiteDatabaseLockedException) {
            throw MarketStorageException(MarketStorageError.SQL_BUSY)
        } catch (_: SQLiteTableLockedException) {
            throw MarketStorageException(MarketStorageError.SQL_BUSY)
        } catch (_: SQLiteException) {
            throw MarketStorageException(MarketStorageError.SQL_FAILURE)
        }
    }
}

/** Time elapsed since boot, including sleep. It is not a trusted time of day. */
class AndroidElapsedClock : ElapsedClock {
    override fun elapsedNanos(): Long = SystemClock.elapsedRealtimeNanos()
}
