package com.mantra.aamremote

// Marko, 24.12.2026: the version number at the top, a touch on it goes to the update, the app finds a new version by
// itself and starts the update, no question asked. (Until then, 14.11.2026, this kit asked first.)
//   start, and every 30 min while open → GitHub's Latest release of the public repo → tag vN with N > versionCode →
//   the APK into the cache → PackageInstaller session with USER_ACTION_NOT_REQUIRED (Android 12+): Android replaces the
//   app with no touch once "Allow from this source" was given. What was measured: README.md.
// The label is one text ("v2", "v2 · up to date", "v2 → v3 · 40 %"): label() for a native screen, listen() for a page.

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

object AppUpdater {
    private const val REPO = "markoboskoauroville/AAM_REMOTE"   // the app's PUBLIC repo with APK releases
    private const val ACTION = "com.mantra.aamremote.UPDATE_STATUS"
    private const val APP = "AAM Remote (Mantra)"   // the app's name as he sees it
    private const val TAG = "AppUpdater"
    private const val EVERY_MS = 30 * 60 * 1000L        // while open; GitHub allows 60 unsigned reads an hour per address
    private const val QUIET_MS = 30 * 1000L             // the install closes the app: not while his finger is working
    private const val METERED_MAX = 20 * 1000 * 1000L   // a bigger APK waits for Wi-Fi, or for a touch on the number

    private val ui = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<Pair<Activity, (String) -> Unit>>()
    private var act: Activity? = null       // the screen in front, null = the app is not in front
    private var pending: File? = null       // waiting for "Allow from this source"
    private var askedToAllow = false        // that page is opened by itself once per run; a touch opens it again
    private var clear: Runnable? = null
    @Volatile private var busy = false
    @Volatile private var lastTouch = -QUIET_MS
    @Volatile private var lastCheck = 0L

    // ---- the four hooks of the activity ----

    /** onCreate, last line. */
    fun checkAtStart(a: Activity) {
        act = a
        val p = a.getSharedPreferences("updater", Context.MODE_PRIVATE)
        val now = current(a)
        val last = p.getLong("lastRun", 0L)
        p.edit().putLong("lastRun", now).apply()
        File(a.cacheDir, "update").listFiles()?.forEach {      // the installed version and older: no longer needed
            val n = Regex("v(\\d+)").find(it.name)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (n <= now) it.delete()
        }
        say(a, if (last in 1 until now) "updated from v$last" else "", 10_000)
        check(a, false)
    }

    /** onResume: looks again when the last look is old, and carries on after "Allow from this source". */
    fun resume(a: Activity) {
        act = a
        val p = pending
        if (p != null && a.packageManager.canRequestPackageInstalls()) {
            pending = null
            thread(name = "updater") { runCatching { install(a.applicationContext, p) }.onFailure { failed(a, it) } }
        }
        ui.removeCallbacks(again)
        ui.postDelayed(again, maxOf(0L, lastCheck + EVERY_MS - SystemClock.elapsedRealtime()))
    }

    /** onPause. */
    fun pause() { act = null; ui.removeCallbacks(again) }

    /** onUserInteraction: an install found while he is working waits for 30 quiet seconds. */
    fun touched() { lastTouch = SystemClock.elapsedRealtime() }

    // ---- the version at the top ----

    fun current(c: Context): Long =
        runCatching { c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode }.getOrDefault(0L)

    /** Every new text of the label, on the main thread. */
    fun listen(a: Activity, f: (String) -> Unit) { listeners.removeAll { it.first.isDestroyed }; listeners += a to f }

    /** A native label for the top of a screen; the app sets colour and size. */
    fun label(a: Activity): TextView = TextView(a).apply {
        text = "v${current(a)}"
        val d = (12 * a.resources.displayMetrics.density).toInt()
        setPadding(d, d, d, d)
        setOnClickListener { check(a, true) }
        listen(a) { text = it }
    }

    /** What is going on, after the number. forMs > 0: afterwards the number alone again. */
    private fun say(c: Context, what: String, forMs: Long = 0) {
        val v = "v${current(c)}"
        ui.post {
            clear?.let { ui.removeCallbacks(it) }
            clear = null
            val t = if (what.isEmpty()) v else if (what.startsWith("→")) "$v $what" else "$v · $what"
            listeners.forEach { it.second(t) }
            if (forMs > 0) clear = Runnable { listeners.forEach { it.second(v) } }.also { ui.postDelayed(it, forMs) }
        }
        if (what.isNotEmpty()) Log.i(TAG, "$v $what")
    }

    private fun failed(c: Context, e: Throwable) { Log.w(TAG, "failed", e); say(c, "update failed, touch to try again", 10_000) }

    // ---- look, download, install ----

    private val again: Runnable = object : Runnable {
        override fun run() {
            val a = act ?: return
            check(a, false)
            ui.postDelayed(this, EVERY_MS)
        }
    }

    /** byTouch = he touched the number: everything found is shown, nothing waits. */
    fun check(a: Activity, byTouch: Boolean) {
        if (busy) return
        busy = true
        lastCheck = SystemClock.elapsedRealtime()
        if (byTouch) askedToAllow = false
        val c = a.applicationContext
        thread(name = "updater") {
            try { look(c, byTouch) } catch (e: Exception) {
                Log.w(TAG, "check failed: $e")
                say(c, if (byTouch) "GitHub does not answer" else "", 6000)
            } finally { busy = false }
        }
    }

    private fun look(c: Context, byTouch: Boolean) {
        if (byTouch) say(c, "checking…")
        // ?t= : GitHub's cache gives the first reader after a release the OLD answer; its own address gets past it
        val h = URL("https://api.github.com/repos/$REPO/releases/latest?t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection
        h.connectTimeout = 8000; h.readTimeout = 8000
        h.setRequestProperty("Accept", "application/vnd.github+json")
        if (h.responseCode != 200) throw Exception("release info ${h.responseCode}")
        val j = JSONObject(h.inputStream.bufferedReader().readText())
        val v = j.optString("tag_name").filter { it.isDigit() }.toLongOrNull() ?: 0L
        if (v <= current(c)) { Log.i(TAG, "Latest is v$v, nothing newer"); if (byTouch) say(c, "up to date", 6000); return }
        val assets = j.getJSONArray("assets")
        val o = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.optString("name").endsWith(".apk") }
            ?: throw Exception("v$v has no APK")
        val size = o.getLong("size")
        val apk = File(File(c.cacheDir, "update").apply { mkdirs() }, "v$v.apk")
        if (!apk.exists() || apk.length() != size) {
            if (!byTouch && size > METERED_MAX && metered(c)) {
                say(c, "→ v$v · waits for Wi-Fi (%.0f MB), touch to fetch now".format(size / 1e6)); return
            }
            download(c, v, o.getString("browser_download_url"), apk, size)
        }
        while (!byTouch && act != null && SystemClock.elapsedRealtime() - lastTouch < QUIET_MS) {
            say(c, "→ v$v · ready, installs when you pause"); Thread.sleep(2000)
        }
        say(c, "→ v$v · installing")
        install(c, apk)
    }

    private fun metered(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val nc = cm.getNetworkCapabilities(cm.activeNetwork) ?: return true
        return !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun download(c: Context, v: Long, url: String, to: File, size: Long) {
        val part = File(to.path + ".part")
        val h = URL(url).openConnection() as HttpURLConnection
        h.connectTimeout = 10_000; h.readTimeout = 30_000
        var done = 0L; var shown = -1L
        h.inputStream.use { i -> part.outputStream().use { o ->
            val b = ByteArray(64 * 1024)
            while (true) {
                val n = i.read(b); if (n < 0) break
                o.write(b, 0, n); done += n
                val tenth = done * 10 / size
                if (tenth != shown) { shown = tenth; say(c, "→ v$v · ${tenth * 10} %") }
            }
        } }
        if (part.length() != size || !part.renameTo(to)) { part.delete(); throw Exception("download incomplete") }
    }

    private fun install(c: Context, apk: File) {
        if (!c.packageManager.canRequestPackageInstalls()) {   // Android's own switch, once in the life of the app
            pending = apk
            say(c, "switch on \"Allow from this source\"")
            if (!askedToAllow) act?.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}")))
            askedToAllow = true
            return
        }
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("app.apk", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o) }; s.fsync(o) }
            c.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(x: Context, i: Intent) {
                    val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
                    Log.i(TAG, "install status $st ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                    if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {   // Android wants its own confirm after all
                        @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                        if (confirm != null) x.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        return
                    }
                    runCatching { x.unregisterReceiver(this) }
                    if (st != PackageInstaller.STATUS_SUCCESS) say(x, "not installed, touch to try again", 10_000)
                }
            }, IntentFilter(ACTION), Context.RECEIVER_NOT_EXPORTED)
            s.commit(PendingIntent.getBroadcast(c, id, Intent(ACTION).setPackage(c.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
        }
    }

    /** Android closes the app it replaces. Opens it again where Android lets it; else a notification, if allowed. */
    fun reopen(c: Context) {
        val open = c.packageManager.getLaunchIntentForPackage(c.packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return
        Log.i(TAG, "v${current(c)} is installed, opening it")
        runCatching { c.startActivity(open) }.onFailure { Log.w(TAG, "not opened: $it") }
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("update", "Updates", NotificationManager.IMPORTANCE_HIGH))
        nm.notify(4801, Notification.Builder(c, "update").setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("$APP v${current(c)} is installed").setContentText("Tap to open it.")
            .setContentIntent(PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_IMMUTABLE)).setAutoCancel(true).build())
    }
}

/** Manifest: MY_PACKAGE_REPLACED, android:exported="false". */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { if (i.action == Intent.ACTION_MY_PACKAGE_REPLACED) AppUpdater.reopen(c) }
}
