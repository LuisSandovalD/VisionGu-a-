package com.visionguia.data.local

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object DatabaseProvider {
    // Version 2 stopped using conversation_history. Retain the legacy table to avoid deleting data.
    private val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) = Unit
    }

    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS telemetry_events_local (
                    id TEXT NOT NULL PRIMARY KEY,
                    eventType TEXT NOT NULL,
                    occurredAt INTEGER NOT NULL,
                    severity TEXT NOT NULL,
                    source TEXT NOT NULL,
                    payloadJson TEXT NOT NULL,
                    syncState TEXT NOT NULL,
                    attempts INTEGER NOT NULL,
                    lastError TEXT
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_telemetry_events_local_syncState ON telemetry_events_local(syncState)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_telemetry_events_local_occurredAt ON telemetry_events_local(occurredAt)")
        }
    }

    @Volatile private var instance: VisionGuiaDatabase? = null

    fun get(context: Context): VisionGuiaDatabase = instance ?: synchronized(this) {
        instance ?: Room.databaseBuilder(context.applicationContext, VisionGuiaDatabase::class.java, "visionguia.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
            .build()
            .also { instance = it }
    }
}
