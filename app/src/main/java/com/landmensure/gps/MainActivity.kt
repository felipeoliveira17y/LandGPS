package com.landmensure.gps

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.GnssStatus
import android.location.OnNmeaMessageListener
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Handler
import android.os.SystemClock
import android.view.View
import android.view.WindowInsets
import android.graphics.Color
import android.widget.LinearLayout
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.ValueCallback
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.WebViewAssetLoader
import com.landmensure.gps.service.AuthResult
import com.landmensure.gps.service.CheckoutResult
import com.landmensure.gps.service.StripePaymentService
import com.landmensure.gps.service.SubscriptionPlan
import com.landmensure.gps.service.SupabaseAuthService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private lateinit var appRoot: LinearLayout
    private lateinit var statusBarSpace: View
    private lateinit var navigationBarSpace: View
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserRequestCode = 4102
    private lateinit var locationManager: LocationManager
    private val locationRequestCode = 1001
    private var pendingPointCapture = false
    private var pendingOccupationSeconds: Int? = null
    private var pendingOccupationAdjusted = false
    private var latestFix: Location? = null
    private var tracking = false
    private val handler = Handler(Looper.getMainLooper())
    private var occupationActive = false
    private var occupationChecking = false
    private var occupationGeneration = 0L
    private var occupationRequestedAt = 0L
    private var occupationStart: Long? = null
    private var occupationSeconds = 0
    private var occupationAdjusted = false
    private val occupationSamples = mutableListOf<Location>()
    private var satellitesVisible = 0
    private var satellitesUsed = 0
    private var satelliteJson = "[]"
    private var lastHdop = -1.0
    private var lastPdop = -1.0
    private var lastVdop = -1.0
    private var lastNmeaSatUsed = -1
    private lateinit var authService: SupabaseAuthService
    private val accountScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val nmeaListener = OnNmeaMessageListener { message, _ ->
        parseNmea(message)
    }

    private fun parseNmea(message: String) {
        val f = message.trim().split(",")
        if (f.isEmpty()) return
        try {
            when {
                f[0].endsWith("GGA") && f.size > 8 -> {
                    lastNmeaSatUsed = f[7].toIntOrNull() ?: lastNmeaSatUsed
                    lastHdop = f[8].toDoubleOrNull() ?: lastHdop
                }
                f[0].endsWith("GSA") && f.size >= 18 -> {
                    lastPdop = f.getOrNull(f.size-3)?.substringBefore('*')?.toDoubleOrNull() ?: lastPdop
                    lastHdop = f.getOrNull(f.size-2)?.substringBefore('*')?.toDoubleOrNull() ?: lastHdop
                    lastVdop = f.getOrNull(f.size-1)?.substringBefore('*')?.toDoubleOrNull() ?: lastVdop
                }
            }
            sendDopStatus()
        } catch (_: Exception) {}
    }

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            satellitesVisible = status.satelliteCount
            var used = 0
            for (i in 0 until status.satelliteCount) if (status.usedInFix(i)) used++
            satellitesUsed = used
            val sats = mutableListOf<String>()
            for (i in 0 until status.satelliteCount) {
                val constellation = when (status.getConstellationType(i)) {
                    GnssStatus.CONSTELLATION_GPS -> "GPS"
                    GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
                    GnssStatus.CONSTELLATION_BEIDOU -> "BEIDOU"
                    GnssStatus.CONSTELLATION_GALILEO -> "GALILEO"
                    GnssStatus.CONSTELLATION_QZSS -> "QZSS"
                    GnssStatus.CONSTELLATION_SBAS -> "SBAS"
                    GnssStatus.CONSTELLATION_IRNSS -> "NAVIC"
                    else -> "OUTRO"
                }
                val usedFix = status.usedInFix(i)
                val cn0 = status.getCn0DbHz(i)
                val elev = status.getElevationDegrees(i)
                val az = status.getAzimuthDegrees(i)
                val freqHz = if (status.hasCarrierFrequencyHz(i)) status.getCarrierFrequencyHz(i).toDouble() else 0.0
                val freqMHz = if (freqHz > 0.0) freqHz / 1_000_000.0 else 0.0
                val band = classifyBand(constellation, freqMHz)
                sats.add("{\"system\":\"$constellation\",\"svid\":${status.getSvid(i)},\"used\":$usedFix,\"cn0\":${String.format(java.util.Locale.US, "%.1f", cn0)},\"elev\":${String.format(java.util.Locale.US, "%.1f", elev)},\"az\":${String.format(java.util.Locale.US, "%.1f", az)},\"freqMHz\":${String.format(java.util.Locale.US, "%.3f", freqMHz)},\"band\":\"$band\"}")
            }
            satelliteJson = "[" + sats.joinToString(",") + "]"
            sendGnssStatus()
        }
    }

    private fun classifyBand(system: String, mhz: Double): String {
        if (mhz <= 0.0) return "N/D"
        fun near(target: Double, tol: Double = 12.0) = kotlin.math.abs(mhz - target) <= tol
        return when (system) {
            "GPS" -> when { near(1575.42) -> "L1"; near(1227.60) -> "L2"; near(1176.45) -> "L5"; else -> "Outra" }
            "GALILEO" -> when { near(1575.42) -> "E1"; near(1176.45) -> "E5a"; near(1207.14) -> "E5b"; near(1278.75) -> "E6"; else -> "Outra" }
            "BEIDOU" -> when { near(1561.098) || near(1575.42) -> "B1"; near(1207.14) -> "B2"; near(1176.45) -> "B2a"; near(1268.52) -> "B3"; else -> "Outra" }
            "GLONASS" -> when { mhz in 1590.0..1610.0 -> "G1"; mhz in 1235.0..1255.0 -> "G2"; near(1202.025) -> "G3"; else -> "Outra" }
            else -> "Outra"
        }
    }

    private val liveListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (location.provider != LocationManager.GPS_PROVIDER) return
            if (location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
            if (location.isMock) {
                sendLiveStatus("Localização simulada foi ignorada. Desative o app de localização falsa para coletar.")
                return
            }
            if (!location.hasAccuracy()) return
            latestFix = Location(location)
            deliverLiveLocation(location)
            if (occupationActive) {
                val now = SystemClock.elapsedRealtime()
                val fixTime = location.elapsedRealtimeNanos / 1_000_000L
                if (fixTime >= occupationRequestedAt && now - fixTime in 0..2500 &&
                    location.accuracy in 0f..50f
                ) {
                    if (occupationStart == null) occupationStart = now
                    occupationSamples.add(Location(location))
                }
            }
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {
            if (provider == LocationManager.GPS_PROVIDER) sendLiveStatus("GPS desativado")
        }
        @Deprecated("Deprecated") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        authService = SupabaseAuthService(applicationContext)
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        webView = WebView(this)
        val fieldBackground = getColor(R.color.field_background_light)
        webView.setBackgroundColor(fieldBackground)
        statusBarSpace = View(this)
        navigationBarSpace = View(this)
        statusBarSpace.setBackgroundColor(fieldBackground)
        navigationBarSpace.setBackgroundColor(fieldBackground)
        appRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(fieldBackground)
        }
        appRoot.addView(statusBarSpace, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0
        ))
        appRoot.addView(webView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        appRoot.addView(navigationBarSpace, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0
        ))
        setContentView(appRoot)
        appRoot.setOnApplyWindowInsetsListener { _, insets ->
            val safe = insets.getInsets(
                WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout()
            )
            statusBarSpace.layoutParams = statusBarSpace.layoutParams.apply { height = safe.top }
            navigationBarSpace.layoutParams = navigationBarSpace.layoutParams.apply { height = safe.bottom }
            WindowInsets.CONSUMED
        }
        appRoot.requestApplyInsets()
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        // O conteúdo principal é empacotado no APK. Não permita que scripts locais
        // atravessem para ContentProviders ou outros arquivos do aparelho.
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = false
        webView.settings.allowFileAccessFromFileURLs = false
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
            ) = request?.url?.let(assetLoader::shouldInterceptRequest)
                ?: super.shouldInterceptRequest(view, request)

            override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                if (uri.scheme == "https" && uri.host == "appassets.androidplatform.net") return false
                if (uri.scheme == "https") runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                return true
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                refreshAccountState()
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                        "application/vnd.google-earth.kml+xml",
                        "application/vnd.google-earth.kmz",
                        "application/xml",
                        "text/xml",
                        "application/octet-stream"
                    ))
                }
                return try {
                    startActivityForResult(intent, fileChooserRequestCode)
                    true
                } catch (_: Exception) {
                    fileChooserCallback = null
                    filePathCallback?.onReceiveValue(null)
                    false
                }
            }
        }
        webView.addJavascriptInterface(AndroidBridge(), "Android")
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun syncSurvey(owner: String, survey: String, revision: String, snapshot: String) {
            accountScope.launch {
                val status = try {
                    if (snapshot.toByteArray(Charsets.UTF_8).size > 1_048_576) "invalid"
                    else withTimeoutOrNull(20_000L) {
                        withContext(Dispatchers.IO) {
                            authService.submitSurveyRevision(owner, survey, revision, snapshot)
                        }
                    } ?: "retry"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    "retry"
                }
                val args = listOf(owner, revision, status).joinToString(",") { JSONObject.quote(it) }
                webView.evaluateJavascript("window.receiveSurveySync?.($args)", null)
            }
        }
        @JavascriptInterface fun getAccountState() { refreshAccountState() }
        @JavascriptInterface fun getDistributionChannel() = BuildConfig.DISTRIBUTION_CHANNEL
        @JavascriptInterface fun getPrivacyPolicyUrl() = BuildConfig.PUBLIC_WEB_URL
            .takeIf { it.isNotEmpty() }?.let { "$it/privacy.html" }.orEmpty()

        @JavascriptInterface fun deleteAccount(confirmation: String) {
            accountScope.launch {
                val result = withContext(Dispatchers.IO) { authService.deleteAccount(confirmation) }
                if (result is AuthResult.Deleted && authService.currentSession() == null) {
                    cancelOccupation("Coleta encerrada após a exclusão da conta.")
                    stopLiveTracking()
                }
                publishAuthResult(result)
            }
        }
        @JavascriptInterface fun signUp(email: String, password: String) {
            accountScope.launch {
                publishAuthResult(withContext(Dispatchers.IO) { authService.signUp(email, password) })
            }
        }
        @JavascriptInterface fun signIn(email: String, password: String) {
            accountScope.launch {
                publishAuthResult(withContext(Dispatchers.IO) { authService.signIn(email, password) })
            }
        }
        @JavascriptInterface fun requestPasswordRecovery(email: String) {
            accountScope.launch {
                publishAuthResult(withContext(Dispatchers.IO) { authService.sendPasswordRecovery(email) })
            }
        }
        @JavascriptInterface fun updatePassword(password: String) {
            accountScope.launch {
                publishAuthResult(withContext(Dispatchers.IO) { authService.updatePassword(password) })
            }
        }
        @JavascriptInterface fun signOut() {
            accountScope.launch {
                cancelOccupation("Coleta cancelada ao sair da conta.")
                stopLiveTracking()
                val result = withContext(Dispatchers.IO) { authService.signOut() }
                publishAuthResult(result)
            }
        }
        @JavascriptInterface fun getPlanPrices() {
            if (!BuildConfig.EXTERNAL_CHECKOUT_ENABLED) return
            accountScope.launch {
                val token = authService.currentSession()?.accessToken
                val prices = token?.let {
                    runCatching { StripePaymentService().getPlanPrices(it) }.getOrNull()
                }
                val payload = prices?.toString() ?: "{}"
                webView.evaluateJavascript("window.receivePlanPrices?.($payload)", null)
            }
        }
        @JavascriptInterface fun subscribe(plan: String) {
            if (!BuildConfig.EXTERNAL_CHECKOUT_ENABLED) return
            val selectedPlan = when (plan) {
                "weekly" -> SubscriptionPlan.WEEKLY
                "monthly" -> SubscriptionPlan.MONTHLY
                "yearly" -> SubscriptionPlan.YEARLY
                else -> {
                    runOnUiThread { publishCheckoutResult(CheckoutResult.Failed("Plano inválido.")) }
                    return
                }
            }
            accountScope.launch {
                // O Ktor suspende sem bloquear a UI, e o Intent do Stripe precisa
                // ser aberto na thread principal do Android.
                val result = StripePaymentService().startCheckout(
                    this@MainActivity,
                    authService.currentSession()?.accessToken,
                    selectedPlan,
                )
                publishCheckoutResult(result)
            }
        }
        @JavascriptInterface fun openExternal(url: String) { runOnUiThread {
            try {
                val cleanUrl = url.trim()
                val parsed = Uri.parse(
                    if (cleanUrl.startsWith("wa.me/", ignoreCase = true)) "https://$cleanUrl" else cleanUrl
                )
                if (parsed.scheme !in setOf("https", "http")) return@runOnUiThread

                // wa.me expects the international number as digits only. Normalize a leading +
                // so links copied as wa.me/+55... still open the intended WhatsApp conversation.
                val target = if (parsed.host.equals("wa.me", ignoreCase = true)) {
                    val phone = parsed.pathSegments.firstOrNull().orEmpty().filter(Char::isDigit)
                    if (phone.isBlank()) return@runOnUiThread
                    parsed.buildUpon()
                        .scheme("https")
                        .encodedAuthority("wa.me")
                        .path("/$phone")
                        .build()
                } else parsed

                startActivity(Intent(Intent.ACTION_VIEW, target))
            } catch (_: Exception) {
                Toast.makeText(this@MainActivity, "Não foi possível abrir este link.", Toast.LENGTH_SHORT).show()
            }
        }}

        @JavascriptInterface fun setDarkBars(dark: Boolean) { runOnUiThread {
            val color = getColor(if (dark) R.color.field_background_dark else R.color.field_background_light)
            webView.setBackgroundColor(color)
            appRoot.setBackgroundColor(color)
            statusBarSpace.setBackgroundColor(color)
            navigationBarSpace.setBackgroundColor(color)
            window.statusBarColor = color
            window.navigationBarColor = color
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = if (dark) 0 else
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }}

        @JavascriptInterface fun startLiveLocation() { runOnUiThread { ensurePermissionAndStart() } }

        @JavascriptInterface fun startOccupation(seconds: Int, adjusted: Boolean = false) { runOnUiThread {
            if (seconds !in listOf(15, 30, 60, 120) || (adjusted && seconds != 120)) {
                sendLocationError("Tempo de ocupação inválido.")
                return@runOnUiThread
            }
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                pendingOccupationSeconds = seconds
                pendingOccupationAdjusted = adjusted
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), locationRequestCode)
                return@runOnUiThread
            }
            startRequestedOccupation(seconds, adjusted)
        }}

        @JavascriptInterface fun requestLocation() { // botão Coletar ponto = fotografia da posição AO VIVO atual
            runOnUiThread {
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    pendingPointCapture = true
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), locationRequestCode)
                    return@runOnUiThread
                }
                if (!startLiveTracking()) {
                    sendLocationError("Ative o GPS e permita a localização precisa para coletar pontos.")
                    return@runOnUiThread
                }
                val loc = latestFix
                if (loc == null) {
                    sendLocationError("Aguardando a primeira posição GPS/GNSS. Espere as coordenadas aparecerem em tempo real e toque novamente em Coletar ponto.")
                    return@runOnUiThread
                }
                val ageMs = System.currentTimeMillis() - loc.time
                if (ageMs > 3000L) {
                    sendLocationError("A posição GPS ainda não está atualizada. Aguarde a leitura em tempo real estabilizar.")
                    return@runOnUiThread
                }
                // Não escolhe 'melhor leitura' de segundos anteriores. Salva exatamente a leitura atual mostrada.
                deliverCapturedLocation(loc)
            }
        }

        @JavascriptInterface fun saveFile(name: String, content: String, mime: String) {
            accountScope.launch {
                // Backup JSON é parte do plano Free; exportações profissionais exigem
                // confirmação de direito no Supabase, fora da interface JavaScript.
                if (mime != "application/json" && !withContext(Dispatchers.IO) { authService.ensureActiveSession() && authService.hasActivePro() }) {
                    Toast.makeText(this@MainActivity, "Exportação profissional disponível no Landmensure Pro.", Toast.LENGTH_LONG).show()
                    return@launch
                }
                saveFileToDownloads(name, content, mime)
            }
        }

        @JavascriptInterface fun printHtml(jobName: String, html: String) {
            accountScope.launch {
                if (html.toByteArray(Charsets.UTF_8).size > 5 * 1024 * 1024) {
                    Toast.makeText(this@MainActivity, "Memorial maior que 5 MB não pode ser impresso.", Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (!withContext(Dispatchers.IO) { authService.ensureActiveSession() && authService.hasActivePro() }) {
                    Toast.makeText(this@MainActivity, "Memorial em PDF disponível no Landmensure Pro.", Toast.LENGTH_LONG).show()
                    return@launch
                }
                printMemorial(jobName, html)
            }
        }
    }

    private fun saveFileToDownloads(name: String, content: String, mime: String) {
        try {
            val allowedMimes = setOf("text/csv", "application/json", "application/geo+json", "application/vnd.google-earth.kml+xml", "text/plain")
            require(mime in allowedMimes) { "Tipo de arquivo não permitido" }
            require(content.toByteArray(Charsets.UTF_8).size <= 5 * 1024 * 1024) { "Arquivo maior que 5 MB" }
            val safeName = name.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[^A-Za-z0-9._ -]"), "_")
                .take(120)
            require(safeName.isNotBlank()) { "Nome de arquivo inválido" }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/GPS Landmensure")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Não foi possível criar o arquivo em Downloads")
            try {
                resolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                    ?: throw IllegalStateException("Não foi possível gravar o arquivo")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(uri, ready, null, null)
                }
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            Toast.makeText(this, "Arquivo salvo em Downloads/GPS Landmensure: $safeName", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Erro ao salvar: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun printMemorial(jobName: String, html: String) {
        val printView = WebView(this)
        printView.settings.javaScriptEnabled = false
        printView.settings.allowFileAccess = false
        printView.settings.allowContentAccess = false
        printView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
            ) = request?.url?.let(assetLoader::shouldInterceptRequest)
                ?: super.shouldInterceptRequest(view, request)

            override fun onPageFinished(view: WebView?, url: String?) {
                val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                pm.print(jobName, printView.createPrintDocumentAdapter(jobName), PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build())
            }
        }
        printView.loadDataWithBaseURL("https://appassets.androidplatform.net/assets/", html, "text/html", "UTF-8", null)
    }

    private fun ensurePermissionAndStart() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), locationRequestCode)
        } else startLiveTracking()
    }

    private fun startRequestedOccupation(seconds: Int, adjusted: Boolean) {
        if (occupationActive || occupationChecking) return
        if (seconds > 15 || adjusted) {
            val generation = occupationGeneration
            occupationChecking = true
            accountScope.launch {
                val pro = withContext(Dispatchers.IO) {
                    authService.ensureActiveSession() && authService.hasActivePro()
                }
                if (generation != occupationGeneration) return@launch
                occupationChecking = false
                if (!pro) {
                    sendLocationError("Coletas de 30, 60 ou 120 segundos e ponto ajustado exigem Landmensure Pro.")
                    return@launch
                }
                beginOccupation(seconds, adjusted)
            }
        } else beginOccupation(seconds, adjusted = false)
    }

    private fun beginOccupation(seconds: Int, adjusted: Boolean) {
        if (!startLiveTracking()) {
            sendLocationError("Ative o GPS e permita a localização precisa para coletar pontos.")
            return
        }
        occupationActive = true
        occupationSamples.clear()
        occupationSeconds = seconds
        occupationAdjusted = adjusted
        occupationRequestedAt = SystemClock.elapsedRealtime()
        occupationStart = null
        sendOccupationProgress(-1, seconds, 0, latestFix?.accuracy?.toDouble() ?: -1.0)
        scheduleOccupationTick(++occupationGeneration)
    }

    @SuppressLint("MissingPermission")
    private fun startLiveTracking(): Boolean {
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            stopLiveTracking()
            sendLiveStatus("Ative o GPS do aparelho")
            return false
        }
        if (tracking) return true
        // Fluxo contínuo: cada nova solução GNSS substitui a anterior. Não há média/buffer que cause atraso ao caminhar.
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, liveListener, Looper.getMainLooper())
        } catch (_: SecurityException) {
            return false
        }
        tracking = true
        runCatching { locationManager.registerGnssStatusCallback(gnssCallback, handler) }
        runCatching { locationManager.addNmeaListener(nmeaListener, handler) }
        sendLiveStatus("Aguardando fixação GPS/GNSS…")
        return true
    }

    private fun stopLiveTracking() {
        if (!::locationManager.isInitialized || !tracking) return
        runCatching { locationManager.removeUpdates(liveListener) }
        runCatching { locationManager.unregisterGnssStatusCallback(gnssCallback) }
        runCatching { locationManager.removeNmeaListener(nmeaListener) }
        tracking = false
        latestFix = null
        sendLiveStatus("Rastreamento GPS encerrado.")
    }

    private fun scheduleOccupationTick(generation: Long) {
        handler.postDelayed({
            if (!occupationActive || generation != occupationGeneration) return@postDelayed
            if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                cancelOccupation("O GPS foi desativado. Ative-o para iniciar outra coleta.")
                stopLiveTracking()
                return@postDelayed
            }
            val now = SystemClock.elapsedRealtime()
            val startedAt = occupationStart
            if (startedAt == null) {
                if (now - occupationRequestedAt >= 30_000L) {
                    cancelOccupation("Sem leitura GNSS com precisão de até 50 m em 30 s. Vá para um local aberto e tente novamente.")
                } else scheduleOccupationTick(generation)
                return@postDelayed
            }
            val elapsed = ((now - startedAt) / 1000L).toInt()
            sendOccupationProgress(elapsed.coerceAtMost(occupationSeconds), occupationSeconds, occupationSamples.size, latestFix?.accuracy?.toDouble() ?: -1.0)
            if (elapsed >= occupationSeconds) finishOccupation() else scheduleOccupationTick(generation)
        }, 500L)
    }

    private fun cancelOccupation(message: String) {
        occupationGeneration++
        if (!occupationActive && !occupationChecking) return
        occupationActive = false
        occupationChecking = false
        occupationSamples.clear()
        sendLocationError(message)
    }

    private fun finishOccupation() {
        occupationActive = false
        if (occupationSamples.size < 3) {
            sendLocationError("A coleta teve ${occupationSamples.size} de 3 leituras GNSS válidas necessárias. Tente novamente em área aberta.")
            return
        }
        val samples = occupationSamples.toList()
        val medLat = samples.map { it.latitude }.sorted()[samples.size/2]
        val medLon = samples.map { it.longitude }.sorted()[samples.size/2]
        fun meters(lat:Double, lon:Double):Double {
            val dy=(lat-medLat)*111320.0; val dx=(lon-medLon)*111320.0*kotlin.math.cos(Math.toRadians(medLat)); return kotlin.math.sqrt(dx*dx+dy*dy)
        }
        val valid = if (occupationAdjusted) {
            val ds=samples.map{meters(it.latitude,it.longitude)}.sorted(); val medD=ds[ds.size/2]
            val absDev=ds.map{kotlin.math.abs(it-medD)}.sorted(); val mad=absDev[absDev.size/2]
            val limit=kotlin.math.max(3.0, medD + 3.0*kotlin.math.max(mad,0.5))
            samples.filter{meters(it.latitude,it.longitude)<=limit}
        } else samples
        if (valid.size < 3) { sendLocationError("As leituras ficaram muito dispersas. Repita a ocupação."); return }
        val (lat, lon) = if (occupationAdjusted) {
            var sw=0.0; var slat=0.0; var slon=0.0
            valid.forEach { val a=kotlin.math.max(it.accuracy.toDouble(),1.0); val w=1.0/(a*a); sw+=w; slat+=it.latitude*w; slon+=it.longitude*w }
            slat/sw to slon/sw
        } else valid.map { it.latitude }.average() to valid.map { it.longitude }.average()
        val radial2=valid.map{ val dy=(it.latitude-lat)*111320.0; val dx=(it.longitude-lon)*111320.0*kotlin.math.cos(Math.toRadians(lat)); dx*dx+dy*dy }
        val spread=kotlin.math.sqrt(radial2.average())
        val std = if (valid.size > 1) kotlin.math.sqrt(radial2.sum()/(valid.size-1)) else spread
        val sem = std / kotlin.math.sqrt(valid.size.toDouble())
        val r95 = 2.4477 * sem
        val reported=valid.map{it.accuracy.toDouble()}.sorted()[valid.size/2]
        webView.evaluateJavascript("receiveOccupationResult($lat,$lon,$reported,${valid.size},$spread,$std,$sem,$r95,$lastHdop,$lastPdop,${altitudeArguments(valid)})", null)
    }

    private fun sendDopStatus() {
        webView.evaluateJavascript("receiveDopStatus($lastHdop,$lastPdop,$lastVdop,$lastNmeaSatUsed)", null)
    }

    private fun sendGnssStatus() {
        webView.evaluateJavascript("receiveGnssStatus($satellitesVisible,$satellitesUsed)", null)
        webView.evaluateJavascript("receiveSatelliteDetails($satelliteJson)", null)
    }

    private fun sendOccupationProgress(elapsed:Int,total:Int,samples:Int,acc:Double) {
        webView.evaluateJavascript("receiveOccupationProgress($elapsed,$total,$samples,$acc)", null)
    }

    private fun altitudeArguments(samples: List<Location>): String {
        val withAltitude = samples.filter { it.hasAltitude() && it.altitude.isFinite() }
        if (withAltitude.isEmpty()) return "null,null"
        val altitude = withAltitude.map { it.altitude }.average().takeIf { it.isFinite() }
        // Use the worst accuracy reported for the readings used in the altitude average.
        val verticalAccuracy = withAltitude.map {
            it.verticalAccuracyMeters.takeIf { accuracy ->
                it.hasVerticalAccuracy() && accuracy.isFinite() && accuracy >= 0f
            }
        }.let { if (it.all { accuracy -> accuracy != null }) it.filterNotNull().maxOrNull() else null }
        return "$altitude,$verticalAccuracy"
    }

    private fun deliverLiveLocation(location: Location) {
        val lat=location.latitude; val lng=location.longitude; val acc=location.accuracy.toDouble(); val t=location.time
        webView.evaluateJavascript("receiveLiveLocation($lat,$lng,$acc,$t,${altitudeArguments(listOf(location))})", null)
    }
    private fun deliverCapturedLocation(location: Location) {
        val lat=location.latitude; val lng=location.longitude; val acc=location.accuracy.toDouble(); val t=location.time
        webView.evaluateJavascript("receiveCapturedLocation($lat,$lng,$acc,$t,${altitudeArguments(listOf(location))})", null)
    }
    private fun sendLiveStatus(message: String) { val s=js(message); webView.evaluateJavascript("receiveLiveStatus('$s')", null) }
    private fun sendLocationError(message: String) { val s=js(message); webView.evaluateJavascript("receiveNativeLocationError('$s')", null) }
    private fun js(s:String)=s.replace("\\","\\\\").replace("'","\\'").replace("\n"," ")

    private fun refreshAccountState() {
        accountScope.launch {
            val active = withContext(Dispatchers.IO) { authService.ensureActiveSession() }
            val userId = authService.currentSession()?.userId
            val pro = if (active) withContext(Dispatchers.IO) { authService.hasActivePro() } else false
            publishAccountState(pro && authService.currentSession()?.userId == userId)
        }
    }

    private fun publishAccountState(pro: Boolean = false) {
        val session = authService.currentSession()
        sendAccountEvent(
            "state", if (session == null) "Você ainda não entrou em uma conta." else "Sessão ativa.",
            session?.email, session != null, pro, userId = session?.userId,
        )
    }

    private fun publishAuthResult(result: AuthResult) {
        when (result) {
            is AuthResult.Deleted -> sendAccountEvent("account_deleted", "Conta excluída.", null, false, userId = result.userId)
            is AuthResult.SignedIn -> {
                sendAccountEvent("signed_in", "Conta conectada.", result.email, true, userId = result.userId)
                refreshAccountState()
            }
            AuthResult.ConfirmationSent -> sendAccountEvent("confirmation_sent", "Abra a mensagem de confirmação no seu e-mail e volte aqui para entrar.", null, false)
            AuthResult.SignedOut -> sendAccountEvent("signed_out", "Você saiu da conta.", null, false)
            is AuthResult.RecoverySent -> sendAccountEvent("recovery_sent", "Enviamos as instruções para ${result.email}.", result.email, false)
            AuthResult.RecoveryReady -> sendAccountEvent("recovery_ready", "Defina a sua nova senha.", authService.currentSession()?.email, true)
            AuthResult.PasswordUpdated -> sendAccountEvent("password_updated", "Senha atualizada.", authService.currentSession()?.email, true)
            is AuthResult.PaymentReturned -> {
                val message = if (result.status == "success") "Pagamento concluído. Atualize sua conta em instantes." else "Pagamento cancelado."
                sendAccountEvent("payment_returned", message, authService.currentSession()?.email, authService.currentSession() != null)
                if (result.status == "success") handler.postDelayed({ refreshAccountState() }, 3_000L)
            }
            is AuthResult.Failed -> sendAccountEvent(
                "error", result.message, authService.currentSession()?.email,
                authService.currentSession() != null, field = result.field,
            )
        }
    }

    private fun publishCheckoutResult(result: CheckoutResult) {
        when (result) {
            CheckoutResult.Opened -> sendAccountEvent("checkout_opened", "O pagamento foi aberto no navegador. Ao terminar, volte ao Landmensure para atualizar seu plano.", authService.currentSession()?.email, true)
            CheckoutResult.NotAuthenticated -> sendAccountEvent("checkout_error", "Entre na sua conta para assinar.", null, false)
            is CheckoutResult.Failed -> sendAccountEvent("checkout_error", result.message, authService.currentSession()?.email, authService.currentSession() != null)
        }
    }

    private fun sendAccountEvent(
        type: String, message: String, email: String?, signedIn: Boolean, pro: Boolean = false,
        field: String? = null, userId: String? = null,
    ) {
        if (!::webView.isInitialized) return
        val payload = JSONObject().apply {
            put("type", type)
            put("message", message)
            put("email", email ?: JSONObject.NULL)
            put("signedIn", signedIn)
            put("pro", pro)
            put("field", field ?: JSONObject.NULL)
            put("userId", userId ?: JSONObject.NULL)
        }
        webView.evaluateJavascript("window.receiveAccountEvent&&window.receiveAccountEvent($payload)", null)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == locationRequestCode) {
            val captureRequested = pendingPointCapture
            pendingPointCapture = false
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                val seconds = pendingOccupationSeconds
                val adjusted = pendingOccupationAdjusted
                pendingOccupationSeconds = null
                pendingOccupationAdjusted = false
                if (seconds != null) startRequestedOccupation(seconds, adjusted)
                else {
                    if (!startLiveTracking()) {
                        sendLocationError("Ative o GPS e permita a localização precisa para coletar pontos.")
                    } else if (captureRequested) {
                        sendLocationError("Quando as coordenadas aparecerem, toque novamente em Coletar ponto.")
                    } else {
                        sendLiveStatus("Localização autorizada. Buscando sua posição…")
                    }
                }
            }
            else {
                pendingOccupationSeconds = null
                pendingOccupationAdjusted = false
                sendLocationError("Ative 'Usar localização precisa' nas permissões do GPS Landmensure.")
            }
        }
    }
    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) refreshAccountState()
    }
    override fun onPause() {
        super.onPause()
        cancelOccupation("A coleta foi interrompida porque o aplicativo saiu de primeiro plano.")
        stopLiveTracking()
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent) }
    override fun onDestroy() { accountScope.cancel(); super.onDestroy() }
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        webView.evaluateJavascript("window.landmensureCloseTopOverlay?.() === true") { closedOverlay ->
            if (closedOverlay != "true") {
                if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == fileChooserRequestCode) {
            val result = if (resultCode == RESULT_OK) WebChromeClient.FileChooserParams.parseResult(resultCode, data) else null
            fileChooserCallback?.onReceiveValue(result)
            fileChooserCallback = null
        }
    }
}
