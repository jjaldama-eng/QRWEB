package com.escaner.qr

import android.Manifest
import android.app.AlertDialog
import android.content.*
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.net.wifi.WifiNetworkSuggestion
import android.os.*
import android.provider.Settings
import android.view.*
import android.webkit.MimeTypeMap
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("p", MODE_PRIVATE) }
    private val scanner by lazy { BarcodeScanning.getClient() }
    private lateinit var preview: PreviewView
    private var camera: Camera? = null
    private var front = true
    private var torch = false
    private var busy = false
    private var lastRaw = ""
    private var lastTime = 0L

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startCamera() else toast("Sin permiso de cámara no se puede escanear")
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        front = prefs.getBoolean("front", false)
        preview = PreviewView(this)
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(preview)
        val frame = View(this)
        frame.background = GradientDrawable().apply { setStroke(8, Color.CYAN); cornerRadius = 40f }
        val side = (resources.displayMetrics.widthPixels * 0.7).toInt()
        root.addView(frame, FrameLayout.LayoutParams(side, side, Gravity.CENTER))
        val hint = TextView(this).apply {
            text = "Coloca el código dentro del marco"
            setTextColor(Color.WHITE); textSize = 18f; setPadding(0, 120, 0, 0); gravity = Gravity.CENTER
        }
        root.addView(hint, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        val bar = LinearLayout(this)
        fun button(label: String, action: () -> Unit) = bar.addView(Button(this).apply {
            text = label; textSize = 12f; setOnClickListener { action() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        button("Linterna") {
            if (camera?.cameraInfo?.hasFlashUnit() == true) {
                torch = !torch; camera?.cameraControl?.enableTorch(torch)
            } else toast("Esta cámara no tiene linterna")
        }
        button("Girar") { front = !front; startCamera() }
        button("Historial") { history() }
        button("Ajustes") { settings() }
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        root.fitsSystemWindows = true
        setContentView(root)
        permission.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val use = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val analysis = ImageAnalysis.Builder().build()
            analysis.setAnalyzer(ContextCompat.getMainExecutor(this)) { analyze(it) }
            val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            provider.unbindAll()
            torch = false
            runCatching { camera = provider.bindToLifecycle(this, selector, use, analysis) }
                .onFailure { toast("No se pudo abrir la cámara") }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val image = proxy.image
        if (image == null || busy) { proxy.close(); return }
        scanner.process(InputImage.fromMediaImage(image, proxy.imageInfo.rotationDegrees))
            .addOnSuccessListener { codes ->
                val code = codes.firstOrNull { it.rawValue != null }
                if (code != null && !busy) found(code)
            }
            .addOnCompleteListener { proxy.close() }
    }

    private fun found(code: Barcode) {
        val raw = code.rawValue ?: return
        val now = System.currentTimeMillis()
        if (raw == lastRaw && now - lastTime < 6000) return
        lastRaw = raw; lastTime = now
        busy = true
        if (prefs.getBoolean("vibrate", true)) preview.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (prefs.getBoolean("sound", true)) ToneGenerator(AudioManager.STREAM_MUSIC, 80).apply {
            startTone(ToneGenerator.TONE_PROP_BEEP, 150)
            preview.postDelayed({ release() }, 300)
        }
        val date = DateFormat.getDateTimeInstance().format(Date())
        val old = prefs.getString("history", "")!!.split('\u0001').filter { it.isNotEmpty() }
        val entry = "$date\u0002$raw"
        prefs.edit().putString("history", (listOf(entry) + old).take(50).joinToString("\u0001")).apply()
        val wifi = code.wifi
        if (code.valueType == Barcode.TYPE_WIFI && wifi != null) addWifi(wifi) else open(raw)
    }

    private fun open(raw: String) {
        busy = true
        var uri = Uri.parse(raw.trim())
        uri = uri.normalizeScheme()
        val web = uri.scheme == "http" || uri.scheme == "https"
        val ext = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase() ?: ""
        val mime = if (web) MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) else null
        val isFile = mime != null && mime != "text/html"
        if (uri.scheme !in listOf("http", "https", "mailto", "tel", "geo", "market")) {
            dialog().setTitle("Contenido leído").setMessage(raw)
                .setPositiveButton("Copiar") { _, _ ->
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("código", raw))
                }.setNegativeButton("Cerrar", null).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, uri)
        if (isFile) intent.setDataAndType(uri, mime)
        val go = {
            if (web && !isFile) {
                val brave = listOf("com.brave.browser", "com.brave.browser_beta", "com.brave.browser_nightly")
                    .firstOrNull { pkg -> runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess }
                if (brave != null) {
                    runCatching { startActivity(Intent(intent).setPackage(brave)) }.onFailure { launch(intent) }
                } else launch(intent)
                busy = false
            } else {
                launch(Intent.createChooser(intent, if (isFile) "Abrir ${ext.uppercase()} con" else "Abrir con"))
                busy = false
            }
        }
        val ask = isFile && prefs.getBoolean("ask", true)
        if (ask) dialog().setTitle("Archivo ${ext.uppercase()}")
            .setMessage("${uri.lastPathSegment}\n\n$raw")
            .setPositiveButton("Abrir") { _, _ -> go() }
            .setNegativeButton("Cancelar", null).show()
        else preview.postDelayed({ go() }, 200)
    }

    private fun addWifi(wifi: Barcode.WiFi) {
        val ssid = wifi.ssid ?: ""
        dialog().setTitle("Red WiFi: $ssid").setMessage("¿Guardar o conectar a esta red?")
            .setPositiveButton("Continuar") { _, _ ->
                if (Build.VERSION.SDK_INT >= 30 && ssid.isNotEmpty()) {
                    val net = WifiNetworkSuggestion.Builder().setSsid(ssid)
                    val pass = wifi.password ?: ""
                    if (wifi.encryptionType == Barcode.WiFi.TYPE_WPA && pass.length >= 8) net.setWpa2Passphrase(pass)
                    launch(Intent(Settings.ACTION_WIFI_ADD_NETWORKS)
                        .putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(net.build())))
                } else launch(Intent(Settings.ACTION_WIFI_SETTINGS))
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun history() {
        busy = true
        val items = prefs.getString("history", "")!!.split('\u0001').filter { it.isNotEmpty() }
        val b = dialog().setTitle("Historial").setNegativeButton("Cerrar", null)
        if (items.isEmpty()) b.setMessage("Todavía no hay lecturas")
        else b.setItems(items.map { it.replace("\u0002", "\n") }.toTypedArray()) { _, i ->
            preview.post { open(items[i].substringAfter('\u0002')) }
        }.setNeutralButton("Borrar todo") { _, _ -> prefs.edit().remove("history").apply() }
        b.show()
    }

    private fun settings() {
        busy = true
        val keys = arrayOf("front", "vibrate", "sound", "ask")
        val names = arrayOf("Iniciar con cámara frontal (si no, trasera)", "Vibrar al leer", "Sonido al leer", "Preguntar antes de abrir archivos")
        dialog().setTitle("Ajustes")
            .setMultiChoiceItems(names, keys.map { prefs.getBoolean(it, it != "front") }.toBooleanArray()) { _, i, on ->
                prefs.edit().putBoolean(keys[i], on).apply()
            }.setPositiveButton("Listo", null).show()
    }

    // Al cerrar un diálogo se reanuda la lectura tras una pausa
    private fun dialog() = object : AlertDialog.Builder(this) {
        override fun create(): AlertDialog = super.create().apply {
            setOnDismissListener { preview.postDelayed({ busy = false }, 1500) }
        }
    }

    // No releer mientras otra app está delante ni justo al volver
    override fun onResume() {
        super.onResume()
        if (::preview.isInitialized) { busy = true; preview.postDelayed({ busy = false }, 2000) }
    }

    private fun launch(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { toast("No hay ninguna app compatible") }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
