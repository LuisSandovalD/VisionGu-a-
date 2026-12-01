package com.visionguia.data.telemetry

import android.content.Context
import android.os.Build
import android.util.Base64
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.visionguia.BuildConfig
import com.visionguia.data.local.DatabaseProvider
import com.visionguia.data.local.TelemetryEventEntity
import com.visionguia.data.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class InstallationCredentials(context: Context) {
    private val preferences = context.getSharedPreferences("visionguia_telemetry_credentials", Context.MODE_PRIVATE)
    private val identity by lazy {
        synchronized(credentialsLock) {
            val id = preferences.getString("installation_id", null)
            val token = preferences.getString("installation_token", null)
            if (id != null && token != null) {
                id to token
            } else {
                val newId = UUID.randomUUID().toString()
                val newToken = Base64.encodeToString(
                    ByteArray(32).also(SecureRandom()::nextBytes),
                    Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
                )
                preferences.edit().putString("installation_id", newId).putString("installation_token", newToken).apply()
                newId to newToken
            }
        }
    }
    val id: String get() = identity.first
    val token: String get() = identity.second
    val deletionRequested: Boolean get() = preferences.getBoolean("deletion_requested", false)

    fun requestDeletion(): Boolean = synchronized(credentialsLock) {
        val hasCredentials = preferences.contains("installation_id") && preferences.contains("installation_token")
        if (hasCredentials) preferences.edit().putBoolean("deletion_requested", true).apply()
        hasCredentials
    }

    fun clear() = preferences.edit().clear().apply()

    private companion object {
        val credentialsLock = Any()
    }
}

class TelemetrySyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        syncMutex.withLock { sync() }
    }

    private suspend fun sync(): Result {
        val baseUrl = BuildConfig.VISIONGUIA_API_URL.trim().trimEnd('/')
        var credentials = InstallationCredentials(applicationContext)
        if (baseUrl.isBlank()) return if (credentials.deletionRequested) Result.retry() else Result.success()
        val client = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
        val settings = SettingsRepository(applicationContext)
        if (credentials.deletionRequested) {
            try {
                TelemetryApi(baseUrl, client, credentials).deleteInstallation()
                credentials.clear()
                credentials = InstallationCredentials(applicationContext)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return Result.retry()
            }
        }
        val consent = settings.settings.first()
        if (!consent.telemetryConsent) return Result.success()
        val api = TelemetryApi(baseUrl, client, credentials)
        val dao = DatabaseProvider.get(applicationContext).dao()
        dao.deleteExpiredTelemetry(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(29))
        repeat(MAX_BATCHES_PER_RUN) { index ->
            if (!settings.settings.first().telemetryConsent || credentials.deletionRequested) return Result.success()
            val pending = dao.pendingTelemetry(BATCH_SIZE)
            if (pending.isEmpty()) return Result.success()
            val ids = pending.map { it.id }
            try {
                if (index == 0) api.register(consent.telemetryConsentedAt ?: pending.first().occurredAt)
                if (!settings.settings.first().telemetryConsent || credentials.deletionRequested) return Result.success()
                api.upload(pending)
                dao.deleteTelemetry(ids)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                dao.markTelemetryFailed(ids, "upload_failed")
                return Result.retry()
            }
        }
        return if (dao.pendingTelemetryCount() > 0) Result.retry() else Result.success()
    }

    private class TelemetryApi(
        private val baseUrl: String,
        private val client: OkHttpClient,
        private val credentials: InstallationCredentials,
    ) {
        fun register(consentedAt: Long) {
            val body = JSONObject()
                .put("installation_id", credentials.id)
                .put("consent_version", CONSENT_VERSION)
                .put("consented_at", Instant.ofEpochMilli(consentedAt).toString())
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("os_version", Build.VERSION.RELEASE.take(32))
                .put("device_model", JSONObject.NULL)
            execute("$baseUrl/api/v1/installations", body)
        }

        fun upload(events: List<TelemetryEventEntity>) {
            val body = JSONObject()
                .put("batch_id", UUID.randomUUID().toString())
                .put("installation_id", credentials.id)
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("events", JSONArray().apply {
                    events.forEach { event ->
                        put(
                            JSONObject()
                                .put("id", event.id)
                                .put("event_type", event.eventType)
                                .put("occurred_at", Instant.ofEpochMilli(event.occurredAt).toString())
                                .put("severity", event.severity)
                                .put("source", event.source)
                                .put("payload", JSONObject(event.payloadJson)),
                        )
                    }
                })
            execute("$baseUrl/api/v1/telemetry/batches", body)
        }

        fun deleteInstallation() {
            val request = Request.Builder()
                .url("$baseUrl/api/v1/installations/${credentials.id}")
                .header("Authorization", "Bearer ${credentials.token}")
                .header("X-Request-ID", UUID.randomUUID().toString())
                .delete()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("Telemetry deletion HTTP ${response.code}")
            }
        }

        private fun execute(url: String, body: JSONObject) {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${credentials.token}")
                .header("X-Request-ID", UUID.randomUUID().toString())
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("Telemetry HTTP ${response.code}")
            }
        }
    }

    companion object {
        private const val BATCH_SIZE = 100
        private const val MAX_BATCHES_PER_RUN = 5
        private val syncMutex = Mutex()
        private const val CONSENT_VERSION = "2026-11"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

object TelemetrySyncScheduler {
    private const val PERIODIC_NAME = "visionguia-telemetry-periodic"
    private const val IMMEDIATE_NAME = "visionguia-telemetry-immediate"
    private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun configure(context: Context) {
        val request = PeriodicWorkRequestBuilder<TelemetrySyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun enqueue(context: Context) {
        val request = OneTimeWorkRequestBuilder<TelemetrySyncWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniqueWork(IMMEDIATE_NAME, ExistingWorkPolicy.KEEP, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_NAME)
        WorkManager.getInstance(context).cancelUniqueWork(IMMEDIATE_NAME)
    }
}
