package io.b8z.splatstudio

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Remote for Stage, the projection playback app (splat-recorder/stage), running on
 * the laptop wired to the projector. Finds it on the Wi-Fi (mDNS `_splatstage._tcp`),
 * or takes an address, then shows Stage's own remote page.
 */
class StageActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private var web: WebView? = null
    private var nsd: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    private val found = linkedMapOf<String, String>()
    private val resolver = Executors.newSingleThreadExecutor()

    private val bg = Color.rgb(16, 17, 20)
    private val card = Color.rgb(30, 32, 38)
    private val accent = Color.rgb(98, 160, 255)
    private val dim = Color.rgb(150, 155, 165)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showPicker()
    }

    private fun showPicker() {
        web?.destroy()
        web = null
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(dp(16) + b.left, dp(16) + b.top, dp(16) + b.right, b.bottom)
                insets
            }
        }
        root.addView(text("Stage", 26f, Color.WHITE, bold = true))
        root.addView(text("Control the projector laptop. Start Stage there, on the same Wi-Fi.", 14f, dim).apply {
            setPadding(0, dp(2), 0, dp(14))
        })
        status = text("Looking for Stage on this network…", 14f, accent)
        root.addView(status)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        root.addView(list)

        root.addView(text("Or type its address", 13f, dim, bold = true).apply { setPadding(0, dp(22), 0, dp(6)) })
        val last = Actions.prefs(this).getString("stage_address", "") ?: ""
        val address = EditText(this).apply {
            hint = "192.168.1.20:7350"
            setText(last)
            setTextColor(Color.WHITE)
            setHintTextColor(dim)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        root.addView(address)
        root.addView(pill("Connect", filled = true) { open(address.text.toString()) }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(text(
            "Stage shows its address and a QR code in its window. The phone and the laptop need to be on the same network.",
            12f, dim,
        ).apply { setPadding(0, dp(18), 0, 0) })
        setContentView(root)
        startDiscovery()
    }

    private fun open(raw: String) {
        var url = raw.trim()
        if (url.isEmpty()) return
        if (!url.startsWith("http")) url = "http://$url"
        if (Regex("""^https?://[^/:]+/?$""").matches(url)) url = url.trimEnd('/') + ":7350"
        if (!url.endsWith("/")) url += "/"
        Actions.prefs(this).edit().putString("stage_address", url.removePrefix("http://").removeSuffix("/")).apply()
        stopDiscovery()
        @SuppressLint("SetJavaScriptEnabled")
        val w = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            setBackgroundColor(bg)
            webViewClient = object : WebViewClient() {}
            loadUrl(url)
        }
        web = w
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                insets
            }
            addView(w, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
    }

    @Deprecated("Plain Activity back handling")
    override fun onBackPressed() {
        if (web != null) {
            showPicker()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ------------------------------------------------------------------ discovery

    private fun startDiscovery() {
        stopDiscovery()
        found.clear()
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicast = wifi.createMulticastLock("stage-discovery").apply { setReferenceCounted(false); acquire() }
        val manager = getSystemService(Context.NSD_SERVICE) as NsdManager
        nsd = manager
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runOnUiThread { status.text = "Can't search this network (error $errorCode). Type the address instead." }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) = resolve(manager, info)
            override fun onServiceLost(info: NsdServiceInfo) {
                runOnUiThread {
                    found.remove(info.serviceName)
                    render()
                }
            }
        }
        discovery = listener
        manager.discoverServices("_splatstage._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        list.postDelayed({
            if (found.isEmpty() && web == null) status.text = "No Stage found yet. Is it running on the laptop, on this Wi-Fi?"
        }, 6000)
    }

    @Suppress("DEPRECATION")
    private fun resolve(manager: NsdManager, info: NsdServiceInfo) {
        // Older resolve API allows one resolve at a time: serialise them.
        resolver.execute {
            val done = java.util.concurrent.CountDownLatch(1)
            manager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) = done.countDown()
                override fun onServiceResolved(si: NsdServiceInfo) {
                    val host = if (Build.VERSION.SDK_INT >= 34) {
                        si.hostAddresses.firstOrNull { it is java.net.Inet4Address }?.hostAddress ?: si.hostAddresses.firstOrNull()?.hostAddress
                    } else {
                        si.host?.hostAddress
                    }
                    if (host != null) {
                        runOnUiThread {
                            found[si.serviceName] = "$host:${si.port}"
                            render()
                        }
                    }
                    done.countDown()
                }
            })
            done.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private fun render() {
        if (web != null) return
        list.removeAllViews()
        status.text = if (found.isEmpty()) "Looking for Stage on this network…" else "Found ${found.size}:"
        for ((name, addr) in found) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(card)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                addView(text(name, 16f, Color.WHITE, bold = true))
                addView(text(addr, 13f, dim))
                setOnClickListener { open(addr) }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
            }
            list.addView(row)
        }
    }

    private fun stopDiscovery() {
        discovery?.let { d -> try { nsd?.stopServiceDiscovery(d) } catch (_: Exception) {} }
        discovery = null
        multicast?.let { if (it.isHeld) it.release() }
        multicast = null
    }

    override fun onDestroy() {
        stopDiscovery()
        resolver.shutdownNow()
        web?.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ views

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun rounded(color: Int, radius: Int = 14) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(label: String, filled: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(if (filled) Color.BLACK else Color.WHITE)
        background = rounded(if (filled) accent else card, 22)
        minHeight = dp(48)
        stateListAnimator = null
        visibility = View.VISIBLE
        setOnClickListener { onClick() }
    }
}
