/*  Pulse: "Keep everything on this phone". Runs the Pulse server inside the app (embedded Python),
    reachable only from this phone and only with the app's own token.

    This file is part of a modified version of Gadgetbridge, licensed under the
    GNU Affero General Public License v3 or later. */
package nodomain.freeyourgadget.gadgetbridge.pulse

import android.content.Context
import androidx.core.content.edit
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import org.slf4j.LoggerFactory
import java.io.File
import java.security.SecureRandom

object PulseLocal {
    private val LOG = LoggerFactory.getLogger(PulseLocal::class.java)
    const val PORT = 8771
    const val URL = "http://127.0.0.1:$PORT"
    private const val PREF_TOKEN = "pulse_local_token"

    @Volatile
    private var started = false

    fun dataDir(context: Context) = File(context.filesDir, "pulse")

    /** A secret only this app knows: other apps on the phone cannot read the local Pulse. */
    @JvmStatic
    fun token(): String {
        val prefs = GBApplication.getPrefs()
        prefs.getString(PREF_TOKEN, null)?.takeIf { it.isNotEmpty() }?.let { return it }
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val t = bytes.joinToString("") { "%02x".format(it) }
        prefs.preferences.edit { putString(PREF_TOKEN, t) }
        return t
    }

    /** Starts the local Pulse once per app process; blocks until it answers (a few seconds the first time). */
    @JvmStatic
    @Synchronized
    fun ensureStarted(context: Context) {
        if (started) return
        val app = context.applicationContext
        val dir = dataDir(app)
        applyPendingRestore(dir)
        if (!Python.isStarted()) Python.start(AndroidPlatform(app))
        val t0 = System.currentTimeMillis()
        Python.getInstance().getModule("pulse_android").callAttr("start", dir.absolutePath, PORT, token())
        started = true
        LOG.info("Pulse: local server ready in {} ms", System.currentTimeMillis() - t0)
    }

    /** Writes a backup zip (database + FIT files) to [out]. */
    @JvmStatic
    fun backup(context: Context, out: File) {
        ensureStarted(context)
        Python.getInstance().getModule("pulse_android").callAttr("backup", out.absolutePath)
    }

    /** Unpacks a backup next to the data; it replaces the data at the next start of the app. */
    @JvmStatic
    fun stageRestore(context: Context, zip: File) {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        Python.getInstance().getModule("pulse_android")
            .callAttr("stage_restore", zip.absolutePath, File(dataDir(context).parentFile, "pulse-restore").absolutePath)
    }

    private fun applyPendingRestore(dir: File) {
        val pending = File(dir.parentFile, "pulse-restore")
        if (!File(pending, "pulse.db").exists()) return
        LOG.info("Pulse: restoring backup")
        val old = File(dir.parentFile, "pulse-before-restore")
        old.deleteRecursively()
        if (dir.exists()) dir.renameTo(old)
        pending.renameTo(dir)
    }
}
