/*  Pulse: send the watch data straight to the Pulse server (replaces Syncthing).

    This file is part of a modified version of Gadgetbridge, licensed under the
    GNU Affero General Public License v3 or later. */
package nodomain.freeyourgadget.gadgetbridge.pulse

import android.content.Context
import android.content.Intent
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import android.net.Uri
import androidx.core.content.edit
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import nodomain.freeyourgadget.gadgetbridge.BuildConfig
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import nodomain.freeyourgadget.gadgetbridge.model.RecordedDataTypes
import androidx.work.Data
import nodomain.freeyourgadget.gadgetbridge.util.backup.ZipBackupCallback
import nodomain.freeyourgadget.gadgetbridge.util.backup.ZipBackupExportJob
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.TimeUnit

class PulseUploadWorker(private val ctx: Context, params: WorkerParameters) : Worker(ctx, params) {

    override fun doWork(): Result {
        running = true
        try {
            return work()
        } finally {
            running = false
        }
    }

    private fun work(): Result {
        if (!BuildConfig.PULSE) return Result.success()
        if (inputData.getBoolean(KEY_FETCH, false)) {
            // the periodic run also asks the watch for new data; the upload of that data follows via NewDataReceiver
            try {
                GBApplication.deviceService().onFetchRecordedData(RecordedDataTypes.TYPE_SYNC)
            } catch (e: Exception) {
                LOG.warn("Pulse: could not ask the watch for new data", e)
            }
        }
        if (mode() == null) return Result.success()  // nothing chosen yet (first start)
        if (isLocal()) {
            try {
                PulseLocal.ensureStarted(ctx)
            } catch (e: Exception) {
                LOG.error("Pulse: local server did not start", e)
                remember(false, "PulseMatrix on this phone did not start")
                return Result.retry()
            }
        }
        val base = serverUrl().trimEnd('/')
        announce(null)
        val zip = File(ctx.cacheDir, "pulse-upload.zip")
        val ok = BooleanArray(1)
        var error: String? = null
        ZipBackupExportJob(ctx, object : ZipBackupCallback {
            override fun onProgress(progress: Int, message: String?) {}
            override fun onSuccess(warnings: String?) { ok[0] = true }
            override fun onFailure(errorMessage: String?) { error = errorMessage }
            override fun onConfirmationRequired(message: String) {}
        }, Uri.fromFile(zip)).run()
        if (!ok[0]) {
            LOG.warn("Pulse: export failed: {}", error)
            remember(false, "Export failed: ${error ?: "unknown"}")
            return Result.retry()
        }
        return try {
            // food, weight and workouts from other apps, if the Health Connect connector is on
            val hc = PulseHealthConnect.export(ctx)
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("files", "Gadgetbridge.zip", zip.asRequestBody("application/zip".toMediaType()))
                .apply { if (hc != null) addFormDataPart("files", PulseHealthConnect.FILENAME, hc.toRequestBody("application/json".toMediaType())) }
                .build()
            val req = Request.Builder().url("$base/api/upload").post(body).header("User-Agent", "Pulse-Android")
                .apply {
                    if (isLocal()) header("X-Pulse-Token", PulseLocal.token())
                    else serverCookie(base)?.let { header("Cookie", it) }  // the sign-in of the PulseMatrix screen
                }.build()
            var needsSignIn = false
            client.newCall(req).execute().use { r ->
                if (r.code == 401) { needsSignIn = true; return@use }
                if (!r.isSuccessful) throw IllegalStateException("server answered ${r.code}")
                LOG.info("Pulse: uploaded {} bytes: {}", zip.length(), r.body?.string()?.take(200))
            }
            if (needsSignIn) {
                // no point retrying every few minutes: it works again after signing in on the PulseMatrix screen
                remember(false, "Sign in to PulseMatrix")
                return Result.success()
            }
            if (hc != null) PulseHealthConnect.markFullDone()
            remember(true, null)
            Result.success()
        } catch (e: Exception) {
            LOG.warn("Pulse: upload failed, will retry", e)
            remember(false, e.message ?: e.javaClass.simpleName)
            if (runAttemptCount < 20) Result.retry() else Result.failure()
        } finally {
            zip.delete()
        }
    }

    private fun serverCookie(base: String): String? = try {
        android.webkit.CookieManager.getInstance().getCookie(base)
    } catch (e: Exception) {
        LOG.warn("Pulse: no cookie store", e)
        null
    }

    private fun remember(success: Boolean, error: String?) {
        GBApplication.getPrefs().preferences.edit {
            if (success) putLong(PREF_LAST_UPLOAD, System.currentTimeMillis())
            putLong(PREF_LAST_ATTEMPT, System.currentTimeMillis())
            putString(PREF_LAST_ERROR, error)
        }
        announce(success, error)
    }

    /** Tells the open PulseMatrix screen that an upload started (ok = null) or ended. */
    private fun announce(ok: Boolean?, error: String? = null) {
        val i = Intent(ACTION_UPLOAD).putExtra("state", if (ok == null) "start" else "done")
        if (ok != null) i.putExtra("ok", ok).putExtra("error", error)
        LocalBroadcastManager.getInstance(ctx).sendBroadcast(i)
    }

    companion object {
        private val LOG = LoggerFactory.getLogger(PulseUploadWorker::class.java)
        const val ACTION_UPLOAD = "eu.macromatrix.pulse.UPLOAD_STATE"
        /** Set when you tap Sync: the upload after the watch sync then follows within seconds instead of half a minute. */
        @Volatile @JvmField var manualSyncAt = 0L
        @Volatile @JvmField var running = false
        const val PREF_SERVER = "pulse_server_url"
        const val PREF_LAST_UPLOAD = "pulse_last_upload"
        const val PREF_LAST_ATTEMPT = "pulse_last_attempt"
        const val PREF_LAST_ERROR = "pulse_last_error"
        /** Empty in a public build: the app asks for your server's address. */
        @JvmField val DEFAULT_SERVER: String = runCatching {
            BuildConfig::class.java.getField("PULSE_DEFAULT_SERVER").get(null) as String
        }.getOrDefault("")
        private const val WORK_NOW = "pulse_upload"
        private const val WORK_PERIODIC = "pulse_sync_periodic"
        private const val KEY_FETCH = "fetch"

        private val client by lazy {
            OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS).readTimeout(300, TimeUnit.SECONDS).build()
        }

        const val PREF_MODE = "pulse_mode"
        const val MODE_SERVER = "server"
        const val MODE_LOCAL = "local"

        /** "server" (your own Pulse server), "local" (everything on this phone) or null (not chosen yet). */
        @JvmStatic
        fun mode(): String? = GBApplication.getPrefs().getString(PREF_MODE, null)

        @JvmStatic
        fun isLocal(): Boolean = mode() == MODE_LOCAL

        @JvmStatic
        fun setMode(value: String) = GBApplication.getPrefs().preferences.edit { putString(PREF_MODE, value) }

        @JvmStatic
        fun remoteUrl(): String =
            GBApplication.getPrefs().getString(PREF_SERVER, DEFAULT_SERVER).ifBlank { DEFAULT_SERVER }

        @JvmStatic
        fun setRemoteUrl(value: String) = GBApplication.getPrefs().preferences.edit { putString(PREF_SERVER, value.trim().trimEnd('/')) }

        @JvmStatic
        fun serverUrl(): String = if (isLocal()) PulseLocal.URL else remoteUrl()

        private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** After a sync: wait until the fetch has settled, then upload once. */
        @JvmStatic
        @JvmOverloads
        fun scheduleSoon(context: Context, delaySeconds: Long = if (System.currentTimeMillis() - manualSyncAt < 180_000) 5 else 30) {
            if (!BuildConfig.PULSE) return
            val req = OneTimeWorkRequest.Builder(PulseUploadWorker::class.java)
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            // REPLACE would cancel an upload that is already under way; then queue behind it instead
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NOW,
                if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, req)
        }

        /** Every 15 minutes: sync the watch and send what is new (also a safety net for a missed sync signal). */
        @JvmStatic
        fun schedulePeriodic(context: Context) {
            if (!BuildConfig.PULSE) return
            val req = PeriodicWorkRequest.Builder(PulseUploadWorker::class.java, 15, TimeUnit.MINUTES)
                .setInputData(Data.Builder().putBoolean(KEY_FETCH, true).build())
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
