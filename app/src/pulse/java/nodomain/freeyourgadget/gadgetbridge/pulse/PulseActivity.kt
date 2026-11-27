/*  Pulse: the start screen. Shows the Pulse dashboard; the watch screens of Gadgetbridge stay one tap away.

    This file is part of a modified version of Gadgetbridge, licensed under the
    GNU Affero General Public License v3 or later. */
package nodomain.freeyourgadget.gadgetbridge.pulse

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.webkit.WebResourceResponse
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import androidx.health.connect.client.PermissionController
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.time.LocalDate
import kotlin.concurrent.thread
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.activities.ControlCenterv2
import nodomain.freeyourgadget.gadgetbridge.model.RecordedDataTypes
import org.json.JSONObject
import org.slf4j.LoggerFactory
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class PulseActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var frame: FrameLayout
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private lateinit var offline: PulseOffline
    private var userAgent = ""
    /** Tapped Sync while the watch was not connected: fetch as soon as it is. */
    private var fetchWhenConnected = false
    private var watchWasBusy = false

    // the watch connects, disconnects, starts or ends a sync; an upload to PulseMatrix starts or ends
    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                GBDevice.ACTION_DEVICE_CHANGED -> {
                    val devs = GBApplication.app().deviceManager.devices
                    val busy = devs.any { it.isBusy }
                    if (fetchWhenConnected && devs.any { it.isInitialized }) {
                        fetchWhenConnected = false
                        GBApplication.deviceService().onFetchRecordedData(RecordedDataTypes.TYPE_SYNC)
                    }
                    // a sync you started has finished on the watch: send it on right away
                    if (watchWasBusy && !busy && System.currentTimeMillis() - PulseUploadWorker.manualSyncAt < 180_000) {
                        PulseUploadWorker.scheduleSoon(this@PulseActivity, 3)
                    }
                    watchWasBusy = busy
                    emit("device", devicesJson().toString())
                }
                PulseUploadWorker.ACTION_UPLOAD -> {
                    val o = JSONObject().put("state", intent.getStringExtra("state"))
                    if (intent.hasExtra("ok")) o.put("ok", intent.getBooleanExtra("ok", false)).put("error", intent.getStringExtra("error") ?: JSONObject.NULL)
                    emit("upload", o.toString())
                }
            }
        }
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        fileCallback?.onReceiveValue(uris.toTypedArray())
        fileCallback = null
    }

    private val saveBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) runBackup(uri)
    }
    // Settings → Export your data: the server builds the zip, you choose where it goes
    private val saveExport = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) runExport(uri)
    }
    private val openBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runRestore(uri)
    }
    // Health Connect connector: Android's own permission screen, then the first upload
    private val hcPermissions = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        thread(name = "pulse-hc") {
            val on = granted.isNotEmpty() || PulseHealthConnect.granted(this).isNotEmpty()
            PulseHealthConnect.setEnabled(on)
            runOnUiThread {
                if (on) {
                    PulseUploadWorker.scheduleSoon(this, 5)
                    Toast.makeText(this, "Health Connect connected · the data follows in about a minute", Toast.LENGTH_LONG).show()
                }
                web.evaluateJavascript("window.pulseHealthConnectChanged && window.pulseHealthConnectChanged()", null)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        frame = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0C0C0E")) }
        web = WebView(this)
        frame.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(frame)
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setBars(dark = true)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = "$userAgentString PulseApp/2"
        }
        userAgent = web.settings.userAgentString
        offline = PulseOffline(this).apply {
            onServerState = { up -> emit("server", JSONObject().put("online", up).toString()) }
            onFresh = { key -> emit("fresh", JSONObject().put("key", key).toString()) }
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(events, IntentFilter().apply {
            addAction(GBDevice.ACTION_DEVICE_CHANGED)
            addAction(PulseUploadWorker.ACTION_UPLOAD)
        })
        web.setBackgroundColor(Color.parseColor("#0C0C0E"))
        web.addJavascriptInterface(Bridge(), "PulseApp")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val host = req.url.host ?: return false
                if (host == Uri.parse(PulseUploadWorker.serverUrl()).host) return false  // 127.0.0.1 in local mode
                startActivity(Intent(Intent.ACTION_VIEW, req.url))  // other sites open in the browser
                return true
            }

            // your own server: answer from the saved copy when it cannot be reached (see PulseOffline)
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                if (PulseUploadWorker.mode() != PulseUploadWorker.MODE_SERVER) return null
                val server = PulseUploadWorker.remoteUrl().ifBlank { return null }
                return try {
                    offline.intercept(req, server, userAgent)
                } catch (e: Exception) {
                    LOG.warn("PulseMatrix offline: {} failed", req.url, e); null
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // WebView ignores the app's trust config: accept only a certificate signed by the home server's own root
                if (signedByHomeCa(error)) handler.proceed() else handler.cancel()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                pickFiles.launch(arrayOf("*/*"))
                return true
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        // starts the watch service (and reconnects the watch) like Gadgetbridge's own start screen does
        GBApplication.deviceService().requestDeviceInfo()
        PulseUploadWorker.schedulePeriodic(this)

        if (savedInstanceState != null && PulseUploadWorker.mode() != null && !PulseUploadWorker.isLocal()) {
            web.restoreState(savedInstanceState)
        } else if (PulseUploadWorker.mode() == null) {
            askWhere(firstStart = true)
        } else {
            loadPulse()
        }
    }

    override fun onDestroy() {
        LocalBroadcastManager.getInstance(this).unregisterReceiver(events)
        super.onDestroy()
    }

    /** Pushes a change to the dashboard (app.js: window.pulseEvent). */
    private fun emit(type: String, json: String) = runOnUiThread {
        if (!isDestroyed) web.evaluateJavascript("window.pulseEvent && window.pulseEvent('$type', $json)", null)
    }

    private fun devicesJson() = org.json.JSONArray(GBApplication.app().deviceManager.devices.map {
        JSONObject().put("name", it.aliasOrName).put("connected", it.isInitialized).put("connecting", it.isConnecting)
            .put("busy", it.isBusy).put("battery", it.getBatteryLevel(0))
    })

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()  // keep the sign-in, also for uploads in the background
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    private fun setBars(dark: Boolean) {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        c.isAppearanceLightStatusBars = !dark
        c.isAppearanceLightNavigationBars = !dark
        frame.setBackgroundColor(Color.parseColor(if (dark) "#0C0C0E" else "#F4F4F2"))
    }

    /** Opens the dashboard: from your server, or from the Pulse that runs inside this app. */
    private fun loadPulse() {
        if (!PulseUploadWorker.isLocal()) {
            if (PulseUploadWorker.remoteUrl().isBlank()) { askWhere(true); return }
            web.loadUrl(PulseUploadWorker.serverUrl())
            return
        }
        thread(name = "pulse-start") {
            val error = try {
                PulseLocal.ensureStarted(this); null
            } catch (e: Exception) {
                LOG.error("Pulse: local server did not start", e); e
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (error != null) {
                    MaterialAlertDialogBuilder(this).setTitle("PulseMatrix could not start")
                        .setMessage(error.message ?: error.javaClass.simpleName)
                        .setPositiveButton("Try again") { _, _ -> loadPulse() }.show()
                    return@runOnUiThread
                }
                CookieManager.getInstance().setCookie(PulseLocal.URL, "pulse_token=${PulseLocal.token()}; path=/; SameSite=Strict")
                CookieManager.getInstance().flush()
                web.loadUrl(PulseLocal.URL)
            }
        }
    }

    /** Where Pulse keeps your data: on this phone, or on your own Pulse server. */
    private fun askWhere(firstStart: Boolean) {
        val current = PulseUploadWorker.mode()
        val options = arrayOf(
            "On this phone only",
            "PulseMatrix cloud · coming soon",
            "My own server (self-hosted)",
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(if (firstStart) "Where should PulseMatrix keep your data?" else "Where PulseMatrix keeps your data")
            .setSingleChoiceItems(options, when (current) { PulseUploadWorker.MODE_LOCAL -> 0; PulseUploadWorker.MODE_SERVER -> 2; else -> -1 }) { d, which ->
                d.dismiss()
                when (which) {
                    0 -> choose(PulseUploadWorker.MODE_LOCAL, firstStart)
                    1 -> {
                        Toast.makeText(this, "PulseMatrix cloud is coming soon. Until then, keep your data on this phone or on your own server.", Toast.LENGTH_LONG).show()
                        askWhere(firstStart)
                    }
                    else -> askServer(firstStart)
                }
            }
            .setCancelable(!firstStart)
            .show()
    }

    private fun askServer(firstStart: Boolean) {
        val input = EditText(this).apply {
            setText(PulseUploadWorker.remoteUrl())
            setSingleLine()
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        input.hint = "http://192.168.1.10:8770"
        MaterialAlertDialogBuilder(this).setTitle("Your PulseMatrix server")
            .setMessage("The address of your own PulseMatrix server, as you open it in a browser.")
            .setView(box)
            .setCancelable(!firstStart)
            .setPositiveButton("Use this server") { _, _ ->
                var url = input.text.toString().trim().ifBlank { PulseUploadWorker.DEFAULT_SERVER }
                if (url.isNotBlank() && !url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
                if (url.isBlank()) { askServer(firstStart); return@setPositiveButton }
                if (url.trimEnd('/') != PulseUploadWorker.remoteUrl()) offline.clear()
                PulseUploadWorker.setRemoteUrl(url)
                choose(PulseUploadWorker.MODE_SERVER, firstStart)
            }
            .setNegativeButton("Back") { _, _ -> askWhere(firstStart) }
            .show()
    }

    private fun choose(mode: String, firstStart: Boolean) {
        val changed = mode != PulseUploadWorker.mode()
        if (changed) offline.clear()
        PulseUploadWorker.setMode(mode)
        loadPulse()
        if (changed) PulseUploadWorker.scheduleSoon(this, 5)
        if (firstStart && GBApplication.getPrefs().getBoolean("first_run", true)) openWatch()
    }

    private fun runBackup(uri: Uri) = thread(name = "pulse-backup") {
        val tmp = File(cacheDir, "pulse-backup.zip")
        val msg = try {
            PulseLocal.backup(this, tmp)
            contentResolver.openOutputStream(uri, "wt")!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
            "Backup saved"
        } catch (e: Exception) {
            LOG.error("Pulse: backup failed", e); "Backup failed: ${e.message}"
        } finally {
            tmp.delete()
        }
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    private fun runExport(uri: Uri) = thread(name = "pulse-export") {
        runOnUiThread { Toast.makeText(this, "Preparing your export…", Toast.LENGTH_SHORT).show() }
        val base = PulseUploadWorker.serverUrl().trimEnd('/')
        val msg = try {
            val req = okhttp3.Request.Builder().url("$base/api/export").header("User-Agent", userAgent).apply {
                if (PulseUploadWorker.isLocal()) header("X-Pulse-Token", PulseLocal.token())
                else CookieManager.getInstance().getCookie(base)?.let { header("Cookie", it) }
            }.build()
            val client = okhttp3.OkHttpClient.Builder().connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(10, java.util.concurrent.TimeUnit.MINUTES).build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("the server answered ${r.code}")
                contentResolver.openOutputStream(uri, "wt")!!.use { out -> r.body!!.byteStream().use { it.copyTo(out) } }
            }
            "Export saved"
        } catch (e: Exception) {
            LOG.error("Pulse: export failed", e); "Export failed: ${e.message}"
        }
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    private fun runRestore(uri: Uri) = thread(name = "pulse-restore") {
        val tmp = File(cacheDir, "pulse-restore.zip")
        val error = try {
            contentResolver.openInputStream(uri)!!.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
            PulseLocal.stageRestore(this, tmp); null
        } catch (e: Exception) {
            LOG.error("Pulse: restore failed", e); e.message ?: e.javaClass.simpleName
        } finally {
            tmp.delete()
        }
        runOnUiThread {
            if (error != null) {
                Toast.makeText(this, "Restore failed: $error", Toast.LENGTH_LONG).show()
                return@runOnUiThread
            }
            MaterialAlertDialogBuilder(this).setTitle("Backup ready")
                .setMessage("PulseMatrix restarts now to load your backup.")
                .setCancelable(false)
                .setPositiveButton("Restart") { _, _ -> restartApp() }.show()
        }
    }

    private fun restartApp() {
        val intent = packageManager.getLaunchIntentForPackage(packageName)!!.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = android.app.PendingIntent.getActivity(this, 0, intent, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_CANCEL_CURRENT)
        (getSystemService(ALARM_SERVICE) as android.app.AlarmManager).set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 800, pi)
        finishAffinity()
        Runtime.getRuntime().exit(0)
    }

    private fun openWatch() {
        startActivity(Intent(this, ControlCenterv2::class.java))
    }

    private fun signedByHomeCa(error: SslError): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val leaf = error.certificate.x509Certificate ?: return false
            // only in a private build that ships its own server's root certificate (src/pulseDebug, not in git)
            val res = resources.getIdentifier("private_ca", "raw", packageName)
            if (res == 0) return false
            val ca = resources.openRawResource(res).use {
                CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
            }
            leaf.checkValidity()
            leaf.verify(ca.publicKey)
            Uri.parse(error.url).host == Uri.parse(PulseUploadWorker.serverUrl()).host
        } catch (e: Exception) {
            LOG.warn("Pulse: refused certificate for {}", error.url, e)
            false
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun openWatch() = runOnUiThread { this@PulseActivity.openWatch() }

        /** Ask the watch for new data now; the upload follows by itself once the sync is done.
         *  Answers "syncing", "connecting" (watch not connected: connect first) or "none" (no watch paired). */
        @JavascriptInterface
        fun syncNow(): String {
            val devs = GBApplication.app().deviceManager.devices
            PulseUploadWorker.manualSyncAt = System.currentTimeMillis()
            val state = when {
                devs.isEmpty() -> "none"
                devs.any { it.isInitialized } -> "syncing"
                else -> "connecting"
            }
            runOnUiThread {
                when (state) {
                    "syncing" -> GBApplication.deviceService().onFetchRecordedData(RecordedDataTypes.TYPE_SYNC)
                    "connecting" -> { fetchWhenConnected = true; GBApplication.deviceService().connect() }
                }
                // also sends Health Connect data, and is the safety net when the watch never reports back
                PulseUploadWorker.scheduleSoon(this@PulseActivity, if (state == "none") 2 else 60)
            }
            return state
        }

        @JavascriptInterface
        fun clearOffline() = offline.clear()

        @JavascriptInterface
        fun exportData() = runOnUiThread { saveExport.launch("pulsematrix-export-${LocalDate.now()}.zip") }

        @JavascriptInterface
        fun devices(): String = devicesJson().toString()

        @JavascriptInterface
        fun changeStorage() = runOnUiThread { askWhere(firstStart = false) }

        @JavascriptInterface
        fun healthConnectStatus(): String = PulseHealthConnect.statusJson(this@PulseActivity)

        @JavascriptInterface
        fun healthConnect() = runOnUiThread {
            if (!PulseHealthConnect.available(this@PulseActivity)) {
                Toast.makeText(this@PulseActivity, "Health Connect is not available on this phone", Toast.LENGTH_LONG).show()
            } else {
                hcPermissions.launch(PulseHealthConnect.permissions(this@PulseActivity))
            }
        }

        @JavascriptInterface
        fun healthConnectOff() = PulseHealthConnect.setEnabled(false)

        @JavascriptInterface
        fun exportBackup() = runOnUiThread { saveBackup.launch("pulse-backup-${LocalDate.now()}.zip") }

        @JavascriptInterface
        fun restoreBackup() = runOnUiThread {
            MaterialAlertDialogBuilder(this@PulseActivity).setTitle("Restore a backup?")
                .setMessage("Everything PulseMatrix now has on this phone is replaced by the backup.")
                .setPositiveButton("Choose backup") { _, _ -> openBackup.launch(arrayOf("application/zip", "application/octet-stream")) }
                .setNegativeButton("Cancel", null).show()
        }

        @JavascriptInterface
        fun setTheme(theme: String) = runOnUiThread { setBars(dark = theme != "light") }

        @JavascriptInterface
        fun status(): String {
            val p = GBApplication.getPrefs()
            return JSONObject()
                .put("lastUpload", p.getLong(PulseUploadWorker.PREF_LAST_UPLOAD, 0))
                .put("lastAttempt", p.getLong(PulseUploadWorker.PREF_LAST_ATTEMPT, 0))
                .put("lastError", p.getString(PulseUploadWorker.PREF_LAST_ERROR, null) ?: JSONObject.NULL)
                .put("mode", PulseUploadWorker.mode() ?: JSONObject.NULL)
                .put("server", PulseUploadWorker.remoteUrl())
                .put("devices", devicesJson())
                .put("uploading", PulseUploadWorker.running)
                .toString()
        }
    }

    companion object {
        private val LOG = LoggerFactory.getLogger(PulseActivity::class.java)
    }
}
