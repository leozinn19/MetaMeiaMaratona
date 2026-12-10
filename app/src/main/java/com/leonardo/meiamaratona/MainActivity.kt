package com.leonardo.meiamaratona

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var health: HealthBridge
    private lateinit var notify: NotifyBridge
    private lateinit var strava: StravaBridge
    private lateinit var coach: CoachBridge
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    /** Arquivos de treino recebidos de outro app, esperando a página buscar. */
    private val shared = JSONArray()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        // a voz do treinador começa a tocar quando o som chega, sem precisar de outro toque
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.webViewClient = WebViewClient()
        // A página só carrega o index.html local, então a ponte não fica exposta a sites externos.
        health = HealthBridge(this, webView, scope)
        webView.addJavascriptInterface(Store(this), "Store")
        webView.addJavascriptInterface(health, "Health")
        notify = NotifyBridge(this, webView)
        webView.addJavascriptInterface(notify, "Notify")
        strava = StravaBridge(this, webView, scope)
        webView.addJavascriptInterface(strava, "Strava")
        coach = CoachBridge(this, webView, scope)
        webView.addJavascriptInterface(coach, "Coach")
        webView.addJavascriptInterface(ShareBridge(), "Share")
        // app aberto por Compartilhar ou Abrir com, em outro app. Só na primeira vez, não ao recriar a tela
        if (savedInstanceState == null) handleShared(intent)
        // app aberto pelo retorno da autorização do Strava
        strava.handleRedirect(intent?.data)
        // garante o alarme diário depois de atualizar o app
        if (Reminders.isEnabled(this)) Reminders.schedule(this)
        webView.webChromeClient = object : WebChromeClient() {
            // Abre o seletor de arquivos do Android para <input type="file">.
            // GPX e TCX não têm tipo MIME padronizado, então aceita qualquer arquivo
            // e a página confere o conteúdo.
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                }
                return try {
                    startActivityForResult(Intent.createChooser(intent, "Escolher arquivo"), REQ_FILE)
                    true
                } catch (e: ActivityNotFoundException) {
                    fileCallback = null
                    false
                }
            }
        }
        setContentView(webView)

        // se não der para restaurar a página anterior, carrega de novo (os dados ficam no armazenamento)
        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl("file:///android_asset/index.html")
        }
    }

    /** O app já aberto recebe o retorno da autorização do Strava (launchMode singleTask). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        strava.handleRedirect(intent.data)
        handleShared(intent)
    }

    /** A página chama window.Share.take() e recebe os arquivos que chegaram: [{name, text}] ou [{name, error}]. */
    inner class ShareBridge {
        @JavascriptInterface
        fun take(): String = synchronized(shared) {
            val out = shared.toString()
            while (shared.length() > 0) shared.remove(0)
            out
        }
    }

    /** Lê os arquivos mandados por outro app e avisa a página. */
    @Suppress("DEPRECATION")
    private fun handleShared(intent: Intent?) {
        if (intent == null) return
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            Intent.ACTION_VIEW -> intent.data?.let { if (it.scheme == "content" || it.scheme == "file") uris.add(it) }
        }
        if (uris.isEmpty()) return
        scope.launch {
            val read = withContext(Dispatchers.IO) { uris.take(30).map { readShared(it) } }
            synchronized(shared) { read.forEach { shared.put(it) } }
            webView.evaluateJavascript("window.sharedFiles && window.sharedFiles()", null)
        }
    }

    private fun readShared(uri: Uri): JSONObject {
        var name = uri.lastPathSegment ?: "arquivo"
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) name = c.getString(0)
            }
        } catch (e: Exception) { }
        val o = JSONObject().put("name", name)
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException("não abriu")
            if (bytes.size > 20 * 1024 * 1024) throw IllegalStateException("arquivo grande demais")
            o.put("text", String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            o.put("error", e.message ?: e.javaClass.simpleName)
        }
        return o
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == HealthBridge.REQ_HEALTH) {
            health.onPermissionResult(resultCode, data)
            return
        }
        if (requestCode != REQ_FILE) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        val cb = fileCallback ?: return
        fileCallback = null
        if (resultCode != RESULT_OK || data == null) {
            cb.onReceiveValue(null)
            return
        }
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } else {
            data.data?.let { uris.add(it) }
        }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NotifyBridge.REQ_NOTIFY) {
            notify.onPermissionResult(grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)
        }
    }

    override fun onResume() {
        super.onResume()
        // avisa a página para buscar corridas novas sempre que o app volta para a frente
        if (::webView.isInitialized) webView.evaluateJavascript("window.hcAuto && window.hcAuto()", null)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    companion object {
        private const val REQ_FILE = 1001
    }
}
