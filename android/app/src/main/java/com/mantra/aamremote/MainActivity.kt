package com.mantra.aamremote

// AAM Remote: a full-screen shell around the page of the relay `aamremote` on the Mac (port 8857). No pairing, no login:
// at start every road is tried at once (Bonjour, the Tailscale name, the last address that worked, the networks this
// phone shares, e.g. its own hotspot) and the first that answers is opened. Lost = it looks again by itself.

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import kotlin.concurrent.thread

private const val PORT = 8857
private const val SERVICE = "_aamremote._tcp."
private const val TAG = "AAM"

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var waiting: TextView
    private lateinit var number: TextView        // the version while there is no page
    @Volatile private var shownText = ""
    private val ui = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(32)
    private var nsd: NsdManager? = null
    private var listener: NsdManager.DiscoveryListener? = null
    private var lock: WifiManager.MulticastLock? = null
    @Volatile private var open: String? = null    // the address on screen, null = looking
    @Volatile private var running = false
    private var failures = 0

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            setBackgroundColor(Color.rgb(0x17, 0x14, 0x11))
            visibility = View.INVISIBLE
            addJavascriptInterface(Shell(), "Shell")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, url: String) {
                    if (open == null || !url.startsWith(open!!)) return
                    waiting.visibility = View.GONE
                    number.visibility = View.GONE    // the page carries the number in its own top line
                    visibility = View.VISIBLE
                    Log.i(TAG, "page shown $url")
                }
                override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) {
                    if (r.isForMainFrame) lost("page error ${e.description}")
                }
            }
        }
        waiting = TextView(this).apply {
            text = "Looking for your Mac…"
            textSize = 20f
            setTextColor(Color.rgb(0xe9, 0x85, 0x3b))
            gravity = Gravity.CENTER
        }
        number = AppUpdater.label(this).apply { textSize = 16f; setTextColor(Color.rgb(0xe9, 0x85, 0x3b)) }
        AppUpdater.listen(this) { shownText = it; web.evaluateJavascript("window.appVersion && appVersion(${JSONObject.quote(it)})", null) }
        val root = FrameLayout(this).apply {
            fitsSystemWindows = true    // targetSdk 35 draws edge to edge: keep the page off the bars
            addView(web)
            addView(waiting)
            addView(number, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        }
        setContentView(root)
        AppUpdater.checkAtStart(this)
    }

    override fun onResume() { super.onResume(); AppUpdater.resume(this) }
    override fun onPause() { AppUpdater.pause(); super.onPause() }
    override fun onUserInteraction() { super.onUserInteraction(); AppUpdater.touched() }

    /** What the page may ask of the app: the version at the top, and a touch on it. */
    inner class Shell {
        @JavascriptInterface fun version(): String = shownText.ifEmpty { "v${AppUpdater.current(this@MainActivity)}" }
        @JavascriptInterface fun check() { ui.post { AppUpdater.check(this@MainActivity, true) } }
    }

    override fun onStart() {
        super.onStart()
        running = true
        lock = applicationContext.getSystemService(WifiManager::class.java)
            .createMulticastLock(TAG).apply { setReferenceCounted(false); acquire() }
        if (open == null) look() 
        ui.postDelayed(beat, 3000)
    }

    override fun onStop() {
        running = false
        ui.removeCallbacksAndMessages(null)
        stopNsd()
        lock?.release()
        super.onStop()
    }

    // every 3 s: looking = try the roads again; open = is it still there (two misses = lost)
    private val beat: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            val now = open
            if (now == null) probeAll() else pool.execute {
                val ok = answers(now)
                ui.post {
                    if (open != now) return@post
                    failures = if (ok) 0 else failures + 1
                    if (failures >= 2) lost("no answer")
                }
            }
            ui.postDelayed(this, 3000)
        }
    }

    private fun look() { startNsd(); probeAll() }

    private fun lost(why: String) {
        Log.i(TAG, "lost ($why), looking again")
        open = null
        failures = 0
        web.visibility = View.INVISIBLE
        waiting.visibility = View.VISIBLE
        number.visibility = View.VISIBLE
        stopNsd()
        if (running) look()
    }

    private fun found(base: String) = ui.post {
        if (!running || open != null) return@post
        open = base
        failures = 0
        stopNsd()
        getPreferences(MODE_PRIVATE).edit().putString("last", base).apply()
        Log.i(TAG, "open $base")
        web.loadUrl(base)
    }

    private fun base(host: String) = if (':' in host) "http://[$host]:$PORT/" else "http://$host:$PORT/"

    private fun answers(base: String): Boolean = runCatching {
        val c = URL(base).openConnection() as HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 2000
        try { c.responseCode == 200 } finally { c.disconnect() }
    }.getOrDefault(false)

    private fun probe(base: String) = pool.execute { if (open == null && answers(base)) found(base) }

    private fun probeAll() {
        getPreferences(MODE_PRIVATE).getString("last", null)?.let { probe(it) }
        val ts = BuildConfig.TS_HOST
        if (ts.isNotEmpty()) { probe(base(ts)); probe(base(ts.substringBefore('.'))) }
        thread { sweep() }
    }

    /** The /24 of every local network (Wi-Fi or this phone's hotspot; never mobile data): who listens on the port. */
    private fun sweep() = runCatching {
        for (i in NetworkInterface.getNetworkInterfaces().toList()) {
            if (!i.isUp || i.isLoopback || !listOf("wlan", "ap", "swlan", "eth").any { i.name.startsWith(it) }) continue
            for (a in i.interfaceAddresses) {
                val own = (a.address as? Inet4Address) ?: continue
                val prefix = own.address.take(3).joinToString(".") { (it.toInt() and 255).toString() }
                for (n in 1..254) pool.execute {
                    val host = "$prefix.$n"
                    if (open == null && runCatching { Socket().use { it.connect(InetSocketAddress(host, PORT), 600) } }.isSuccess
                        && answers(base(host))) found(base(host))
                }
            }
        }
    }

    private fun startNsd() {
        val m = getSystemService(NsdManager::class.java).also { nsd = it }
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { Log.w(TAG, "nsd start $e") }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceLost(s: NsdServiceInfo) {}
            override fun onServiceFound(s: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                m.resolveService(s, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo, e: Int) {}
                    override fun onServiceResolved(s: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        s.host?.hostAddress?.let { probe(base(it.substringBefore('%'))) }
                    }
                })
            }
        }
        runCatching { m.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, l); listener = l }
    }

    private fun stopNsd() {
        listener?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        listener = null
    }
}
