package com.leonardo.meiamaratona

import android.content.Context
import android.webkit.JavascriptInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Segunda cópia dos dados do app, gravada em arquivo pelo Android.
 * O localStorage do WebView continua sendo o principal (mesma chave e mesmo formato).
 * Esta cópia serve para recuperar os dados se o localStorage for perdido ou ficar mais velho.
 * Guarda também uma foto por dia dos últimos 14 dias.
 */
class Store(private val ctx: Context) {
    private val dir: File get() = File(ctx.filesDir, "dados").apply { mkdirs() }
    private val main: File get() = File(dir, "estado.json")

    @JavascriptInterface
    fun save(json: String) {
        synchronized(LOCK) {
            try {
                val tmp = File(dir, "estado.tmp")
                tmp.writeText(json)
                if (!tmp.renameTo(main)) { main.writeText(json); tmp.delete() }
                val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                File(dir, "estado-$day.json").writeText(json)
                dir.listFiles { f -> f.name.matches(Regex("estado-\\d{8}\\.json")) }
                    ?.sortedByDescending { it.name }?.drop(14)?.forEach { it.delete() }
            } catch (e: Exception) { }
        }
    }

    @JavascriptInterface
    fun load(): String = synchronized(LOCK) {
        try { if (main.exists()) main.readText() else "" } catch (e: Exception) { "" }
    }

    companion object {
        private val LOCK = Any()
    }
}
