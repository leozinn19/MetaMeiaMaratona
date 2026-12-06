package com.leonardo.meiamaratona

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant

/**
 * Integração com a API do Strava (só leitura).
 * O Client ID e o Client Secret são do app que o usuário cria em strava.com/settings/api
 * e ficam só neste celular (SharedPreferences), nunca no repositório.
 * A página chama window.Strava.* e recebe as respostas em window.stravaResult(json).
 */
class StravaBridge(
    private val activity: Activity,
    private val webView: WebView,
    private val scope: CoroutineScope
) {
    private val prefs = activity.getSharedPreferences("strava", Context.MODE_PRIVATE)

    private fun send(obj: JSONObject) {
        val js = "window.stravaResult && window.stravaResult(" + JSONObject.quote(obj.toString()) + ")"
        activity.runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun statusJson(extra: (JSONObject) -> Unit = {}): JSONObject {
        val o = JSONObject()
            .put("kind", "status")
            .put("configured", prefs.getString("clientId", "").orEmpty().isNotEmpty() && prefs.getString("clientSecret", "").orEmpty().isNotEmpty())
            .put("connected", prefs.getString("refresh", "").orEmpty().isNotEmpty())
            .put("athlete", prefs.getString("athlete", ""))
            .put("clientId", prefs.getString("clientId", ""))
        extra(o)
        return o
    }

    @JavascriptInterface
    fun status() = send(statusJson())

    /** Guarda o Client ID e o Client Secret e abre a autorização do Strava. */
    @JavascriptInterface
    fun configure(clientId: String, clientSecret: String) {
        val id = clientId.trim()
        val secret = clientSecret.trim()
        val changed = id != prefs.getString("clientId", "") || secret != prefs.getString("clientSecret", "")
        val ed = prefs.edit().putString("clientId", id).putString("clientSecret", secret)
        if (changed) ed.remove("access").remove("refresh").remove("expires").remove("athlete")
        ed.apply()
        connect()
    }

    /** Abre a tela do Strava (app ou navegador). A resposta volta por meiamaratona://localhost/strava */
    @JavascriptInterface
    fun connect() {
        val id = prefs.getString("clientId", "").orEmpty()
        if (id.isEmpty()) { send(statusJson { it.put("error", "Falta o Client ID do Strava") }); return }
        val uri = Uri.parse("https://www.strava.com/oauth/mobile/authorize").buildUpon()
            .appendQueryParameter("client_id", id)
            .appendQueryParameter("redirect_uri", REDIRECT)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("approval_prompt", "auto")
            .appendQueryParameter("scope", "read,activity:read_all")
            .build()
        activity.runOnUiThread {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (e: Exception) {
                send(statusJson { it.put("error", "Não consegui abrir o Strava") })
            }
        }
    }

    @JavascriptInterface
    fun disconnect() {
        prefs.edit().remove("access").remove("refresh").remove("expires").remove("athlete").apply()
        send(statusJson())
    }

    /** Recebe meiamaratona://localhost/strava?code=... depois que o usuário autoriza. */
    fun handleRedirect(uri: Uri?): Boolean {
        if (uri == null || uri.scheme != "meiamaratona" || uri.host != "localhost") return false
        val code = uri.getQueryParameter("code")
        val err = uri.getQueryParameter("error")
        scope.launch {
            if (code.isNullOrEmpty()) {
                send(statusJson { it.put("error", if (err == "access_denied") "Autorização negada no Strava" else "O Strava não devolveu a autorização") })
                return@launch
            }
            try {
                val tok = withContext(Dispatchers.IO) {
                    post("https://www.strava.com/oauth/token", mapOf(
                        "client_id" to prefs.getString("clientId", "").orEmpty(),
                        "client_secret" to prefs.getString("clientSecret", "").orEmpty(),
                        "code" to code,
                        "grant_type" to "authorization_code"
                    ))
                }
                saveToken(tok)
                val ath = tok.optJSONObject("athlete")
                if (ath != null) prefs.edit().putString("athlete", (ath.optString("firstname") + " " + ath.optString("lastname")).trim()).apply()
                send(statusJson { it.put("justConnected", true) })
            } catch (e: Exception) {
                send(statusJson { it.put("error", "Falha ao conectar: " + (e.message ?: "erro")) })
            }
        }
        return true
    }

    /** Busca as corridas que começaram depois de afterSec (segundos) e devolve stravaResult({kind:"runs"}). */
    @JavascriptInterface
    fun sync(afterSec: String) {
        scope.launch {
            val out = JSONObject().put("kind", "runs")
            try {
                val runs = withContext(Dispatchers.IO) { fetchRuns(afterSec.toLongOrNull() ?: 0L) }
                out.put("runs", runs)
            } catch (e: Exception) {
                out.put("error", e.message ?: e.javaClass.simpleName)
            }
            send(out)
        }
    }

    private fun fetchRuns(after: Long): JSONArray {
        val token = accessToken()
        val result = JSONArray()
        var page = 1
        while (page <= 10) {
            val list = getArray("https://www.strava.com/api/v3/athlete/activities?after=$after&per_page=100&page=$page", token)
            if (list.length() == 0) break
            for (i in 0 until list.length()) {
                val a = list.getJSONObject(i)
                val sport = a.optString("sport_type", a.optString("type"))
                if (sport != "Run" && sport != "TrailRun" && sport != "VirtualRun") continue
                result.put(runJson(a, token))
            }
            if (list.length() < 100) break
            page++
        }
        return result
    }

    private fun runJson(a: JSONObject, token: String): JSONObject {
        val id = a.getLong("id")
        val o = JSONObject()
            .put("id", id)
            .put("name", a.optString("name"))
            .put("start", Instant.parse(a.getString("start_date")).toEpochMilli())
            .put("distM", a.optDouble("distance", 0.0))
            .put("moving", a.optInt("moving_time"))
            .put("elapsed", a.optInt("elapsed_time"))
            .put("trainer", a.optBoolean("trainer") || a.optString("sport_type") == "VirtualRun")
            .put("elev", a.optDouble("total_elevation_gain", 0.0))
        if (a.has("average_heartrate")) o.put("hrAvg", a.optDouble("average_heartrate"))
        if (a.has("max_heartrate")) o.put("hrMax", a.optDouble("max_heartrate"))
        if (a.has("average_cadence")) o.put("cadAvg", a.optDouble("average_cadence"))
        // detalhe: calorias e parciais por km
        try {
            val d = getObject("https://www.strava.com/api/v3/activities/$id", token)
            if (d.has("calories")) o.put("kcal", d.optDouble("calories"))
            d.optJSONArray("splits_metric")?.let { o.put("splits", it) }
        } catch (e: Exception) { o.put("detailError", e.message ?: "") }
        // séries: tempo, distância, frequência e cadência ao longo da corrida
        try {
            val s = getObject("https://www.strava.com/api/v3/activities/$id/streams?keys=time,distance,heartrate,cadence&key_by_type=true", token)
            val st = JSONObject()
            for (k in listOf("time", "distance", "heartrate", "cadence")) s.optJSONObject(k)?.optJSONArray("data")?.let { st.put(k, it) }
            o.put("streams", st)
        } catch (e: Exception) { o.put("streamError", e.message ?: "") }
        return o
    }

    /** Token válido, renovando com o refresh token quando faltar menos de 1 minuto. */
    private fun accessToken(): String {
        val refresh = prefs.getString("refresh", "").orEmpty()
        if (refresh.isEmpty()) throw IOException("Strava não conectado")
        val exp = prefs.getLong("expires", 0L)
        val now = System.currentTimeMillis()/1000
        if (exp - 60 > now) return prefs.getString("access", "").orEmpty()
        val tok = post("https://www.strava.com/oauth/token", mapOf(
            "client_id" to prefs.getString("clientId", "").orEmpty(),
            "client_secret" to prefs.getString("clientSecret", "").orEmpty(),
            "grant_type" to "refresh_token",
            "refresh_token" to refresh
        ))
        saveToken(tok)
        return tok.getString("access_token")
    }

    private fun saveToken(t: JSONObject) {
        prefs.edit()
            .putString("access", t.getString("access_token"))
            .putString("refresh", t.optString("refresh_token", prefs.getString("refresh", "").orEmpty()))
            .putLong("expires", t.optLong("expires_at", 0L))
            .apply()
    }

    private fun post(url: String, form: Map<String, String>): JSONObject {
        val body = form.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(body.toByteArray()) }
        return JSONObject(readBody(c))
    }

    private fun get(url: String, token: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("Authorization", "Bearer $token")
        return readBody(c)
    }

    private fun getArray(url: String, token: String) = JSONArray(get(url, token))
    private fun getObject(url: String, token: String) = JSONObject(get(url, token))

    private fun readBody(c: HttpURLConnection): String {
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code == 401) throw IOException("o Strava recusou o acesso. Toque em Conectar de novo")
        if (code == 429) throw IOException("limite de consultas do Strava atingido. Tente em 15 minutos")
        if (code !in 200..299) throw IOException("Strava respondeu $code")
        return text
    }

    companion object {
        const val REDIRECT = "meiamaratona://localhost/strava"
    }
}
