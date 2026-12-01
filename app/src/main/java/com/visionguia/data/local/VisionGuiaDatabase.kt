package com.visionguia.data.local

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "emergency_contacts")
data class EmergencyContactEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val phone: String,
    val isPrimary: Boolean = false,
)

@Entity(tableName = "saved_places")
data class SavedPlaceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val latitude: Double,
    val longitude: Double,
)

@Entity(
    tableName = "telemetry_events_local",
    indices = [Index("syncState"), Index("occurredAt")],
)
data class TelemetryEventEntity(
    @PrimaryKey val id: String,
    val eventType: String,
    val occurredAt: Long,
    val severity: String,
    val source: String,
    val payloadJson: String,
    val syncState: String = "PENDING",
    val attempts: Int = 0,
    val lastError: String? = null,
)


@Dao
interface VisionGuiaDao {
    @Query("SELECT * FROM emergency_contacts ORDER BY isPrimary DESC, name") fun contacts(): Flow<List<EmergencyContactEntity>>
    @Query("SELECT * FROM emergency_contacts WHERE isPrimary = 1 LIMIT 1") suspend fun primaryContact(): EmergencyContactEntity?
    @Upsert suspend fun saveContact(contact: EmergencyContactEntity)
    @Query("UPDATE emergency_contacts SET isPrimary = 0") suspend fun clearPrimaryContacts()
    @Transaction suspend fun savePrimaryContact(contact: EmergencyContactEntity) {
        clearPrimaryContacts()
        saveContact(contact.copy(isPrimary = true))
    }
    @Delete suspend fun deleteContact(contact: EmergencyContactEntity)
    @Query("DELETE FROM emergency_contacts WHERE isPrimary = 1") suspend fun deletePrimaryContact()
    @Query("DELETE FROM saved_places") suspend fun clearPlaces()
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun enqueueTelemetry(event: TelemetryEventEntity): Long
    @Query("SELECT * FROM telemetry_events_local WHERE syncState = 'PENDING' ORDER BY occurredAt LIMIT :limit")
    suspend fun pendingTelemetry(limit: Int): List<TelemetryEventEntity>
    @Query("UPDATE telemetry_events_local SET attempts = attempts + 1, lastError = :error WHERE id IN (:ids)")
    suspend fun markTelemetryFailed(ids: List<String>, error: String)
    @Query("DELETE FROM telemetry_events_local WHERE id IN (:ids)")
    suspend fun deleteTelemetry(ids: List<String>)
    @Query("DELETE FROM telemetry_events_local WHERE occurredAt < :before")
    suspend fun deleteExpiredTelemetry(before: Long)
    @Query("DELETE FROM telemetry_events_local") suspend fun clearTelemetry()
    @Query("SELECT COUNT(*) FROM telemetry_events_local WHERE syncState = 'PENDING'") suspend fun pendingTelemetryCount(): Int
}

@Database(
    entities = [EmergencyContactEntity::class, SavedPlaceEntity::class, TelemetryEventEntity::class],
    version = 3,
    exportSchema = true,
)
abstract class VisionGuiaDatabase : RoomDatabase() { abstract fun dao(): VisionGuiaDao }
