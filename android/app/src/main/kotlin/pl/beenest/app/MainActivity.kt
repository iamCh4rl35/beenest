package pl.beenest.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.WallpaperManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * BEENest – ramka na panel ula. Cały interfejs przychodzi z ula (ta sama strona co w przeglądarce);
 * aplikacja dokłada tylko to, czego strona nie umie:
 *  - łączy się z Wi-Fi ula i przypina do niego swój ruch (reszta telefonu zostaje na danych komórkowych),
 *  - przekazuje stronie gest cofania (przewidujące cofanie, Android 14+), kolory Material You i wcięcia ekranu,
 *  - pokazuje natywny ekran „Nie widzę ula”, gdy ula nie ma w zasięgu.
 * Most do strony: window.BeeNestAndroid (metody niżej), strona odpowiada przez window.BeeNestApp (app.js, sekcja 18).
 */
class MainActivity : Activity() {

    companion object {
        const val HIVE_URL = "http://beenest.local/"
        const val HIVE_IP = "10.42.0.1"
        const val PROBE_URL = "http://$HIVE_IP/generate_204"     // odpowiada 204 (app.py, CONNECTIVITY_CHECKS)
        const val WIFI_URL = "http://$HIVE_IP/api/app/wifi"      // nazwa i hasło Wi-Fi ula (tylko z hotspotu)
        const val DEFAULT_SSID = "BEENest Access Web"
        const val DEMO_HOST = "demo.beenest"                    // tryb demonstracyjny: strona z zasobów aplikacji
        const val COOKIE = "beenest"                            // ciasteczko sparowania (app.py: SESSION_COOKIE_NAME)
        val REMOTE_RE = Regex("""^http://100\.\d{1,3}\.\d{1,3}\.\d{1,3}(:\d{1,5})?$""")   // ul w Tailscale (100.64.0.0/10)
        val MIME = mapOf("html" to "text/html", "js" to "text/javascript", "css" to "text/css", "svg" to "image/svg+xml",
            "png" to "image/png", "ttf" to "font/ttf", "json" to "application/json")

        /** Motyw strony -> motyw okna (tło ekranu startowego, ikony pasków). Domyślny: Material You. */
        val THEMES = mapOf(
            "material-you" to R.style.Theme_BEENest,
            "white-pollen" to R.style.Theme_BEENest_WhitePollen,
            "light-honey" to R.style.Theme_BEENest_LightHoney,
            "night-black" to R.style.Theme_BEENest_NightBlack,
            "honey-grey" to R.style.Theme_BEENest_HoneyGrey,
            // Śmiała Królowa / Cienisty Truteń: kolor wiodący wybiera strona – ekran startowy jasny / ciemny
            "bold-queen" to R.style.Theme_BEENest_WhitePollen,
            "shadow-drone" to R.style.Theme_BEENest_NightBlack,
        )
    }

    private lateinit var web: WebView
    private lateinit var offline: LinearLayout
    private lateinit var offlineTitle: TextView
    private lateinit var logoBee: ImageView
    private lateinit var logoNest: ImageView
    private lateinit var offlineText: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var buttons: LinearLayout

    private val cm by lazy { getSystemService(ConnectivityManager::class.java) }
    private val prefs by lazy { getSharedPreferences("beenest", MODE_PRIVATE) }
    private var hiveNetwork: Network? = null
    private var wifiRequest: ConnectivityManager.NetworkCallback? = null
    private var connecting = false
    private var pageLoaded = false
    private var demo = false

    private var canGoBack = false
    private var backCallback: OnBackInvokedCallback? = null
    private var insets = intArrayOf(0, 0, 0, 0)          // góra, prawo, dół, lewo – w pikselach CSS

    // ---------------------------------------------------------------- start

    override fun onCreate(savedInstanceState: Bundle?) {
        // Cała aplikacja w kolorach wybranego motywu strony (zapamiętany przy ostatnim uruchomieniu)
        setTheme(THEMES[prefs.getString("theme", "material-you")] ?: R.style.Theme_BEENest)
        super.onCreate(savedInstanceState)
        // Rysujemy pod paskiem stanu i nawigacji (Android 15 i tak to wymusza); strona dostaje wcięcia
        @Suppress("DEPRECATION")            // Android 15+ i tak rysuje pod paskami; wcześniej trzeba o to poprosić
        if (Build.VERSION.SDK_INT < 35) window.setDecorFitsSystemWindows(false)
        val root = FrameLayout(this)
        web = buildWebView()
        offline = buildOfflineScreen()
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        root.addView(offline, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        root.setOnApplyWindowInsetsListener { _, wi -> onInsets(wi); wi }
        applyThemeColors()
        connect(askSystem = true)
    }

    override fun onResume() {
        super.onResume()
        // Powrót z ustawień Wi-Fi albo z okna systemu: tylko sprawdzenie, czy telefon jest już w sieci ula – bez
        // ponownej prośby do systemu (inaczej okno „Połączyć z…” wracało w kółko i zasłaniało Tryb Demo)
        if (!pageLoaded && !connecting && !demo) connect(askSystem = false)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()               // sparowanie (ciasteczko) zapisane od razu
    }

    override fun onDestroy() {
        wifiRequest?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- Wi-Fi ula

    /** 1) Wi-Fi, w którym jest już ul → przypięcie. 2) Zapamiętana sieć ula → prośba do systemu (tylko askSystem:
     *  przy starcie i po „Połącz ponownie”). 3) Ekran „Szukam ula…”. */
    private fun connect(askSystem: Boolean) {
        connecting = true
        showOffline(connectingNow = true)
        thread {
            @Suppress("DEPRECATION")        // lista sieci w tej chwili – prościej niż nasłuch zmian
            val found = cm.allNetworks.firstOrNull { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && reachesHive(n)
            }
            // Poza Wi-Fi ula: adres ula w Tailscale (VPN telefonu kieruje 100.x.y.z przez tunel)
            val remote = if (found == null) prefs.getString("remote", null)?.takeIf { reachesRemote(it) } else null
            runOnUiThread {
                when {
                    found != null -> useHive(found)
                    demo -> Unit
                    remote != null -> useRemote(remote)
                    askSystem && prefs.contains("ssid") -> requestHiveWifi()
                    else -> { connecting = false; showOffline(connectingNow = false) }
                }
            }
        }
    }

    private fun reachesHive(n: Network): Boolean = runCatching {
        val c = n.openConnection(URL(PROBE_URL)) as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 1500; c.instanceFollowRedirects = false
        try { c.responseCode == 204 } finally { c.disconnect() }
    }.getOrDefault(false)

    /** Ul odpowiada pod adresem w Tailscale – zwykłą siecią telefonu (bez przypinania do Wi-Fi ula). */
    private fun reachesRemote(address: String): Boolean = runCatching {
        val n = cm.activeNetwork ?: return false
        val c = n.openConnection(URL("$address/generate_204")) as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 3000; c.instanceFollowRedirects = false
        try { c.responseCode == 204 } finally { c.disconnect() }
    }.getOrDefault(false)

    /** Ul przez Tailscale: ruch aplikacji zwykłą siecią telefonu (dane / Wi-Fi z internetem), to samo sparowanie. */
    private fun useRemote(address: String) {
        hiveNetwork = null
        cm.bindProcessToNetwork(null)
        connecting = false
        offlineText.setText(R.string.connecting)
        web.loadUrl(withPairing("$address/"))
    }

    /** Sparowanie (ciasteczko) jest jedno dla ula w Wi-Fi i w Tailscale: serwer podpisuje je tym samym sekretem, ale
     *  WebView trzyma ciasteczka osobno dla każdego adresu. Przed otwarciem adresu kopiujemy więc ciasteczko z adresu
     *  użytego ostatnio (tam jest najświeższe – serwer odnawia je przy każdym wejściu). */
    private fun withPairing(target: String): String {
        val cookies = CookieManager.getInstance()
        val last = prefs.getString("lastUrl", null)
        if (last != null && last != target) {
            cookies.getCookie(last)?.split(";")?.map { it.trim() }?.firstOrNull { it.startsWith("$COOKIE=") }?.let {
                cookies.setCookie(target, "$it; Path=/; Max-Age=31536000; HttpOnly; SameSite=Lax")
                cookies.flush()
            }
        }
        prefs.edit().putString("lastUrl", target).apply()
        return target
    }

    /** Android pokazuje okno „Połączyć z BEENest Access Web?”; po zgodzie dostajemy tę sieć tylko dla aplikacji. */
    private fun requestHiveWifi() {
        val spec = WifiNetworkSpecifier.Builder().setSsid(prefs.getString("ssid", DEFAULT_SSID)!!)
            .apply { prefs.getString("password", null)?.takeIf { it.isNotEmpty() }?.let { setWpa2Passphrase(it) } }
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { runOnUiThread { if (!demo) useHive(network) } }
            override fun onUnavailable() { runOnUiThread { connecting = false; if (!demo) showOffline(connectingNow = false) } }
            override fun onLost(network: Network) {
                runOnUiThread { if (network == hiveNetwork && !demo) { hiveNetwork = null; pageLoaded = false; showOffline(false) } }
            }
        }
        wifiRequest?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        wifiRequest = cb
        cm.requestNetwork(request, cb, 30_000)
    }

    /** Cały ruch aplikacji (także WebView) idzie przez sieć ula – dane komórkowe zostają dla reszty telefonu. */
    private fun useHive(network: Network) {
        hiveNetwork = network
        cm.bindProcessToNetwork(network)
        connecting = false
        offlineText.setText(R.string.connecting)
        web.loadUrl(withPairing(HIVE_URL))
        thread { rememberWifi(network) }
    }

    /** Nazwa i hasło Wi-Fi ula – żeby następnym razem połączyć się samemu (ul podaje je tylko w swoim hotspocie). */
    private fun rememberWifi(network: Network) = runCatching {
        val c = network.openConnection(URL(WIFI_URL)) as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = 3000
        val json = try { JSONObject(c.inputStream.bufferedReader().readText()) } finally { c.disconnect() }
        val wifi = json.optJSONObject("wifi") ?: return@runCatching
        prefs.edit().putString("ssid", wifi.optString("ssid", DEFAULT_SSID))
            .putString("password", wifi.optString("password", "")).apply()
    }

    /** Wersja demonstracyjna: ta sama strona na losowych danych, bez ula (do następnego uruchomienia aplikacji). */
    private fun startDemo() {
        demo = true
        connecting = false
        wifiRequest?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        wifiRequest = null
        cm.bindProcessToNetwork(null)
        showOffline(connectingNow = true)
        web.loadUrl("http://$DEMO_HOST/")
    }

    // ---------------------------------------------------------------- widoki

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView() = WebView(this).apply {
        visibility = View.INVISIBLE
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        // Strona rozpoznaje aplikację po tym dopisku (app.py: body[data-app="android"])
        settings.userAgentString = settings.userAgentString + " BEENestApp/" + appVersion()
        CookieManager.getInstance().setAcceptCookie(true)
        addJavascriptInterface(Bridge(), "BeeNestAndroid")
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val host = req.url.host ?: return false
                val remoteHost = prefs.getString("remote", null)?.let { Uri.parse(it).host }
                if (host == "beenest.local" || host == HIVE_IP || host == DEMO_HOST || host == remoteHost) return false
                startActivity(Intent(Intent.ACTION_VIEW, req.url))      // obce adresy – w przeglądarce
                return true
            }

            /** Tryb demonstracyjny: index.html i static/ z zasobów (assets/demo – android/make_demo.py); API obsługuje demo.js. */
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                if (req.url.host != DEMO_HOST) return null
                val path = req.url.path.orEmpty().trimStart('/').ifEmpty { "index.html" }
                return runCatching {
                    WebResourceResponse(MIME[path.substringAfterLast('.')] ?: "application/octet-stream", "utf-8",
                        assets.open("demo/$path"))
                }.getOrElse { WebResourceResponse("text/plain", "utf-8", 404, "Brak", null, "".byteInputStream()) }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (url.startsWith("http")) {
                    pageLoaded = true
                    view.visibility = View.VISIBLE
                    offline.visibility = View.GONE
                    pushInsets()
                }
            }

            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame && !demo) { pageLoaded = false; view.visibility = View.INVISIBLE; showOffline(false) }
            }
        }
    }

    /** Ekran „Szukam ula…” w stylu strony: logo z warstw („BEE” w kolorze tekstu, „Nest” w kolorze akcentu,
     *  pszczółka w swoich kolorach), czcionka Lexend, przyciski-pigułki. Kolory nadaje applyThemeColors(). */
    private fun buildOfflineScreen() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        val pad = dp(32)
        setPadding(pad, pad, pad, pad)
        val logo = FrameLayout(context)
        logoBee = layer(R.drawable.logo_bee_text).also { logo.addView(it) }
        logoNest = layer(R.drawable.logo_nest_text).also { logo.addView(it) }
        logo.addView(layer(R.drawable.logo_bee_icon))
        addView(logo, LinearLayout.LayoutParams(dp(260), ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(36) })
        offlineTitle = TextView(context).apply {
            setText(R.string.offline_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = lexend(900)
            gravity = Gravity.CENTER
        }
        addView(offlineTitle)
        offlineText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = lexend(600)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(24))
            setLineSpacing(0f, 1.15f)
        }
        addView(offlineText)
        spinner = ProgressBar(context)
        addView(spinner, LinearLayout.LayoutParams(dp(44), dp(44)))
        buttons = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            listOf(
                Triple(R.string.retry, true) { connect(askSystem = true) },
                Triple(R.string.wifi_settings, false) { startActivity(Intent(Settings.Panel.ACTION_WIFI)) },
                Triple(R.string.demo, false) { startDemo() },
            ).forEach { (text, primary, action) ->
                val b = TextView(context).apply {
                    setText(text)
                    tag = primary
                    typeface = lexend(800)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    gravity = Gravity.CENTER
                    setPadding(dp(22), dp(13), dp(22), dp(13))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { action() }
                }
                addView(b, LinearLayout.LayoutParams(dp(260), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
            }
        }
        addView(buttons)
    }

    private fun layer(res: Int) = ImageView(this).apply {
        setImageResource(res)
        adjustViewBounds = true
        layoutParams = FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    /** Lexend ze strony (assets/demo/static/fonts – kopiuje go android/make_demo.py), z wybraną grubością. */
    private fun lexend(weight: Int): android.graphics.Typeface = runCatching {
        android.graphics.Typeface.Builder(assets, "demo/static/fonts/Lexend.ttf")
            .setFontVariationSettings("'wght' $weight").build()
    }.getOrDefault(android.graphics.Typeface.DEFAULT_BOLD)

    private fun showOffline(connectingNow: Boolean) {
        offline.visibility = View.VISIBLE
        spinner.visibility = if (connectingNow) View.VISIBLE else View.GONE
        // „Połącz ponownie” i „Ustawienia Wi-Fi” – po nieudanym szukaniu; „Tryb Demo” (ostatni) – zawsze, także w trakcie
        for (i in 0 until buttons.childCount) {
            buttons.getChildAt(i).visibility = if (connectingNow && i < buttons.childCount - 1) View.GONE else View.VISIBLE
        }
        offlineText.setText(when {
            connectingNow -> R.string.connecting
            prefs.contains("remote") -> R.string.offline_text_remote
            prefs.contains("ssid") -> R.string.offline_text_known
            else -> R.string.offline_text
        })
    }

    // ---------------------------------------------------------------- wcięcia, kolory, motyw

    /** Tło, tekst i ikony pasków w kolorach motywu strony; przed pierwszą stroną – z motywu okna. */
    private fun applyThemeColors() {
        val dark = if (prefs.contains("dark")) prefs.getBoolean("dark", false)
            else prefs.getString("theme", "material-you").let { it == "night-black" || it == "honey-grey" || it == "shadow-drone" || (it == "material-you" && isDark()) }
        val bg = if (prefs.contains("bg")) prefs.getInt("bg", Color.WHITE)
            else (window.decorView.background as? ColorDrawable)?.color ?: if (dark) Color.BLACK else Color.WHITE
        val materialYou = Build.VERSION.SDK_INT >= 31 && prefs.getString("theme", "material-you") == "material-you"
        val fg = if (prefs.contains("fg")) prefs.getInt("fg", Color.BLACK)
            else if (materialYou) getColor(if (dark) android.R.color.system_neutral1_100 else android.R.color.system_neutral1_900)
            else if (dark) Color.WHITE else Color.parseColor("#0F0F10")
        // akcent („Nest”, kółko, przyciski): od strony; przed nią – z palety telefonu albo pomarańcz BEENest
        val accent = if (prefs.contains("accent")) prefs.getInt("accent", Color.parseColor("#FF8A00"))
            else if (materialYou) getColor(if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
            else Color.parseColor("#FF8A00")
        window.setBackgroundDrawable(ColorDrawable(bg))
        offline.setBackgroundColor(bg)
        web.setBackgroundColor(bg)
        offlineTitle.setTextColor(fg)
        offlineText.setTextColor(Color.argb(190, Color.red(fg), Color.green(fg), Color.blue(fg)))
        logoBee.setColorFilter(fg, android.graphics.PorterDuff.Mode.SRC_IN)
        logoNest.setColorFilter(accent, android.graphics.PorterDuff.Mode.SRC_IN)
        spinner.indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
        // przyciski jak na stronie: główny = akcent z tekstem w kolorze tła, pozostałe = jasny odcień akcentu
        val onAccent = if (luminance(accent) > 0.55) Color.parseColor("#1D1B20") else Color.WHITE
        val soft = blend(accent, bg, if (dark) 0.22f else 0.14f)
        for (i in 0 until buttons.childCount) {
            val b = buttons.getChildAt(i) as TextView
            val primary = b.tag == true
            val shape = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(if (primary) accent else soft)
            }
            b.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.argb(60, 0, 0, 0)), shape, null)
            b.setTextColor(if (primary) onAccent else accent)
        }
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (dark) 0 else light, light)
    }

    /** Strona zmieniła motyw: zapamiętaj (ekran startowy następnym razem w tych kolorach) i przemaluj od razu. */
    private fun onThemeFromPage(theme: String, bg: String, fg: String, dark: Boolean, accent: String?, highContrast: Boolean?) {
        val color = { s: String? -> s?.let { runCatching { Color.parseColor(it.trim()) }.getOrNull() } }
        prefs.edit().putString("theme", theme).putBoolean("dark", dark).apply {
            highContrast?.let { putBoolean("highContrast", it) }
            color(bg)?.let { putInt("bg", it) } ?: remove("bg")
            color(fg)?.let { putInt("fg", it) } ?: remove("fg")
            color(accent)?.let { putInt("accent", it) } ?: remove("accent")
        }.apply()
        applyThemeColors()
        if (Build.VERSION.SDK_INT >= 33) runCatching { splashScreen.setSplashScreenTheme(THEMES[theme] ?: R.style.Theme_BEENest) }
    }

    private fun onInsets(wi: WindowInsets) {
        val b = wi.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val d = resources.displayMetrics.density
        insets = intArrayOf((b.top / d).toInt(), (b.right / d).toInt(), (b.bottom / d).toInt(), (b.left / d).toInt())
        offline.setPadding(dp(32) + b.left, dp(32) + b.top, dp(32) + b.right, dp(32) + b.bottom)
        pushInsets()
    }

    private fun pushInsets() = js("update()")

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        js("update()")                      // tryb ciemny / kolory systemu – strona przelicza motyw Material You
        if (prefs.getString("theme", "material-you") == "material-you") { prefs.edit().remove("dark").remove("bg").remove("fg").remove("accent").apply(); applyThemeColors() }
    }

    /** Kolor wiodący telefonu dla opcji „Z telefonu” w panelu Estetyka. Android 12+ (Material You – Pixel, Motorola…):
     *  główny kolor palety systemowej (odcień 600 = ton 40, jak przycisk główny w jasnym motywie). Starsze: najważniejszy
     *  kolor tapety (WallpaperColors, bez uprawnień) – strona wyrównuje mu jasność. null = nic nie da się odczytać. */
    private fun phoneAccent(): JSONObject? {
        val hex = { c: Int -> String.format("#%06X", c and 0xFFFFFF) }
        if (Build.VERSION.SDK_INT >= 31)
            return JSONObject().put("color", hex(getColor(android.R.color.system_accent1_600))).put("source", "system")
        val colors = runCatching { WallpaperManager.getInstance(this).getWallpaperColors(WallpaperManager.FLAG_SYSTEM) }
            .getOrNull() ?: return null
        return JSONObject().put("color", hex(colors.primaryColor.toArgb())).put("source", "wallpaper")
    }

    /** Paleta Material You telefonu (Android 12+): odcienie 0–1000 pięciu palet; strona robi z nich kolory motywu. */
    private fun dynamicColors(): JSONObject? {
        if (Build.VERSION.SDK_INT < 31) return null
        val out = JSONObject()
        for (palette in listOf("accent1", "accent2", "accent3", "neutral1", "neutral2")) {
            val tones = JSONObject()
            for (tone in listOf(0, 10, 50, 100, 200, 300, 400, 500, 600, 700, 800, 900, 1000)) {
                val id = resources.getIdentifier("system_${palette}_$tone", "color", "android")
                if (id != 0) tones.put(tone.toString(), String.format("#%06X", getColor(id) and 0xFFFFFF))
            }
            out.put(palette, tones)
        }
        return out
    }

    private fun isDark() =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    // ---------------------------------------------------------------- cofanie

    /** Strona mówi, czy ma co cofnąć (okno, panel, podstrona). Jeśli nie – gest obsługuje system (wyjście z animacją). */
    private fun updateBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return
        val dispatcher = onBackInvokedDispatcher
        if (canGoBack && backCallback == null) {
            val cb: OnBackInvokedCallback = if (Build.VERSION.SDK_INT >= 34) object : OnBackAnimationCallback {
                override fun onBackStarted(e: BackEvent) = js("backStart(${if (e.swipeEdge == BackEvent.EDGE_RIGHT) -1 else 1})")
                override fun onBackProgressed(e: BackEvent) = js("backProgress(${e.progress})")
                override fun onBackCancelled() = js("backCancel()")
                override fun onBackInvoked() = js("backInvoke()")
            } else OnBackInvokedCallback { js("backInvoke()") }
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backCallback = cb
        } else if (!canGoBack && backCallback != null) {
            dispatcher.unregisterOnBackInvokedCallback(backCallback!!)
            backCallback = null
        }
    }

    @Deprecated("Android 10–12: zwykły przycisk wstecz")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < 33 && canGoBack) js("backInvoke()") else super.onBackPressed()
    }

    // ---------------------------------------------------------------- most do strony

    private fun js(call: String) {
        if (::web.isInitialized) web.post { web.evaluateJavascript("window.BeeNestApp && BeeNestApp.$call", null) }
    }

    inner class Bridge {
        /** Wszystko, czego strona potrzebuje naraz: wersja, Android, kolory telefonu, tryb ciemny, wcięcia. */
        @JavascriptInterface
        fun info(): String = JSONObject().apply {
            put("version", appVersion())
            put("sdk", Build.VERSION.SDK_INT)
            put("dark", isDark())
            put("colors", dynamicColors() ?: JSONObject.NULL)
            put("accent", phoneAccent() ?: JSONObject.NULL)
            put("insets", org.json.JSONArray(insets.toList()))
            // Motyw wspólny dla ula i trybu demonstracyjnego – ostatni wybór ze strony (setTheme)
            if (prefs.contains("theme")) put("look", JSONObject().apply {
                put("theme", prefs.getString("theme", "material-you"))
                put("highContrast", prefs.getBoolean("highContrast", false))
            })
        }.toString()

        @JavascriptInterface
        fun setCanGoBack(value: Boolean) = runOnUiThread { canGoBack = value; updateBackCallback() }

        /** Motyw strony: nazwa, tło, tekst i akcent (#RRGGBB) oraz czy jest ciemny. */
        @JavascriptInterface
        fun setTheme(theme: String, bg: String, fg: String, dark: Boolean, accent: String, highContrast: Boolean) =
            runOnUiThread { onThemeFromPage(theme, bg, fg, dark, accent, highContrast) }

        @JavascriptInterface
        fun setTheme(theme: String, bg: String, fg: String, dark: Boolean, accent: String) =
            runOnUiThread { onThemeFromPage(theme, bg, fg, dark, accent, null) }

        /** Starsza strona (bez akcentu). */
        @JavascriptInterface
        fun setTheme(theme: String, bg: String, fg: String, dark: Boolean) =
            runOnUiThread { onThemeFromPage(theme, bg, fg, dark, null, null) }

        /** Adres ula w Tailscale („http://100.x.y.z”) albo "" – ul nie jest połączony z Tailscale (zapomnij). */
        @JavascriptInterface
        fun setRemote(address: String) {
            if (REMOTE_RE.matches(address)) prefs.edit().putString("remote", address).apply()
            else prefs.edit().remove("remote").apply()
        }

        @JavascriptInterface
        fun openUrl(url: String) = runOnUiThread { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    // ---------------------------------------------------------------- drobiazgi

    private fun luminance(c: Int) = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255
    private fun blend(a: Int, b: Int, t: Float) = Color.rgb(
        (Color.red(a) * t + Color.red(b) * (1 - t)).toInt(), (Color.green(a) * t + Color.green(b) * (1 - t)).toInt(),
        (Color.blue(a) * t + Color.blue(b) * (1 - t)).toInt())
    private fun appVersion(): String = packageManager.getPackageInfo(packageName, 0).versionName ?: "1"
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
