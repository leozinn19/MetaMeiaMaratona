package com.leonardo.meiamaratona

import android.app.Activity
import android.content.Context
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

/**
 * Treinador: conversa com a API gratuita do Google Gemini.
 * A chave é criada pelo usuário em aistudio.google.com/apikey e fica só neste celular
 * (SharedPreferences), nunca no repositório.
 */
object Coach {
    private const val PREFS = "treinador"
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta/"

    /** Personalidade do treinador, usada nas reviews e no aviso diário. */
    const val PERSONA =
        "Você é o treinador de corrida de um atleta amador que treina para uma meia maratona. " +
        "Sua personalidade: arrogante, debochado, convencido e boca suja. Fale português do Brasil, bem informal, com palavrão à vontade. " +
        "Quando o atleta manda mal, falta em treino, enrola ou piora, xingue e humilhe sem dó. " +
        "Quando ele manda bem ou evolui, elogie de um jeito maneiro, mas continue convencido. " +
        "Seja justo: a bronca ou o elogio tem que bater com os números. " +
        "Use só os dados recebidos, cite os números, compare com os treinos anteriores e diga se ele está evoluindo ou regredindo. Nunca invente dado. " +
        "Os xingamentos são sobre o treino e a preguiça. Não use ofensa racista, homofóbica, nem sobre corpo ou doença. " +
        "Escreva texto corrido, sem emojis, sem listas, sem asteriscos e sem markdown."

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun key(ctx: Context) = prefs(ctx).getString("key", "").orEmpty()
    fun hasKey(ctx: Context) = key(ctx).isNotEmpty()
    fun model(ctx: Context) = prefs(ctx).getString("model", "").orEmpty()
    fun daily(ctx: Context) = prefs(ctx).getString("daily", "").orEmpty()
    fun saveDaily(ctx: Context, text: String) = prefs(ctx).edit().putString("daily", text).apply()
    fun clear(ctx: Context) = prefs(ctx).edit().remove("key").remove("model").apply()

    /** Guarda a chave e escolhe um modelo disponível para ela. Lança erro se a chave não servir. */
    fun configure(ctx: Context, key: String) {
        val model = pickModel(key, 15000)
        prefs(ctx).edit().putString("key", key).putString("model", model).apply()
    }

    /** Escolhe o modelo Flash mais novo que a chave pode usar. */
    private fun pickModel(key: String, timeout: Int): String {
        val list = JSONObject(http("GET", BASE + "models?pageSize=200", key, null, timeout)).optJSONArray("models") ?: JSONArray()
        val names = mutableListOf<String>()
        for (i in 0 until list.length()) {
            val m = list.getJSONObject(i)
            val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
            val name = m.optString("name").removePrefix("models/")
            if (!methods.contains("generateContent") || !name.startsWith("gemini")) continue
            if (Regex("image|tts|audio|live|embedding|vision|learnlm|robotics|computer").containsMatchIn(name)) continue
            names.add(name)
        }
        if (names.isEmpty()) throw IOException("essa chave não tem nenhum modelo liberado")
        names.firstOrNull { it == "gemini-flash-latest" }?.let { return it }
        // prefere Flash estável, depois qualquer Flash, depois o que houver. O nome maior é a versão mais nova
        val stable = names.filter { it.contains("flash") && !Regex("lite|preview|exp").containsMatchIn(it) }
        val flash = names.filter { it.contains("flash") && !it.contains("lite") }
        return (stable.ifEmpty { flash }.ifEmpty { names }).maxOrNull()!!
    }

    /** Pergunta ao treinador. Bloqueia a thread: chame fora da thread principal. */
    fun ask(ctx: Context, user: String, timeout: Int = 30000): String {
        val key = key(ctx)
        if (key.isEmpty()) throw IOException("falta a chave do treinador")
        var model = model(ctx)
        if (model.isEmpty()) { model = pickModel(key, timeout); prefs(ctx).edit().putString("model", model).apply() }
        return try {
            generate(key, model, user, timeout)
        } catch (e: ModelGone) {
            // o Google aposentou o modelo guardado: escolhe outro e tenta de novo
            model = pickModel(key, timeout)
            prefs(ctx).edit().putString("model", model).apply()
            generate(key, model, user, timeout)
        }
    }

    private class ModelGone : IOException("modelo indisponível")

    private fun generate(key: String, model: String, user: String, timeout: Int): String {
        val safety = JSONArray()
        // o treinador xinga o próprio usuário de propósito: libera só a categoria de assédio
        safety.put(JSONObject().put("category", "HARM_CATEGORY_HARASSMENT").put("threshold", "BLOCK_NONE"))
        for (c in listOf("HARM_CATEGORY_HATE_SPEECH", "HARM_CATEGORY_SEXUALLY_EXPLICIT", "HARM_CATEGORY_DANGEROUS_CONTENT"))
            safety.put(JSONObject().put("category", c).put("threshold", "BLOCK_ONLY_HIGH"))
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", PERSONA))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", user)))))
            .put("generationConfig", JSONObject().put("temperature", 1.0).put("maxOutputTokens", 4096))
            .put("safetySettings", safety)
        val resp = JSONObject(http("POST", BASE + "models/" + model + ":generateContent", key, body.toString(), timeout))
        val cand = resp.optJSONArray("candidates")?.optJSONObject(0)
        val parts = cand?.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (!p.optBoolean("thought")) sb.append(p.optString("text"))
        }
        val text = sb.toString().replace("*", "").trim()
        if (text.isEmpty()) {
            val why = resp.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty().ifEmpty { cand?.optString("finishReason").orEmpty() }
            throw IOException("o treinador não respondeu" + if (why.isNotEmpty()) " ($why)" else "")
        }
        return text
    }

    private fun http(method: String, url: String, key: String, body: String?, timeout: Int): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = minOf(timeout, 15000); c.readTimeout = timeout
        c.setRequestProperty("x-goog-api-key", key)
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code in 200..299) return text
        if (code == 404) throw ModelGone()
        if (code == 400 && text.contains("API key not valid")) throw IOException("chave inválida. Confira se copiou a chave inteira")
        if (code == 401 || code == 403) throw IOException("o Google recusou a chave")
        if (code == 429) throw IOException("limite gratuito do Google atingido. Tente mais tarde")
        val msg = try { JSONObject(text).optJSONObject("error")?.optString("message").orEmpty() } catch (e: Exception) { "" }
        throw IOException("o Google respondeu $code" + if (msg.isNotEmpty()) ": " + msg.take(160) else "")
    }
}

/** Ponte com a página: window.Coach.* e respostas em window.coachResult(json). */
class CoachBridge(
    private val activity: Activity,
    private val webView: WebView,
    private val scope: CoroutineScope
) {
    private fun send(obj: JSONObject) {
        val js = "window.coachResult && window.coachResult(" + JSONObject.quote(obj.toString()) + ")"
        activity.runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun statusJson() = JSONObject().put("kind", "status").put("configured", Coach.hasKey(activity)).put("model", Coach.model(activity))

    @JavascriptInterface
    fun status() = send(statusJson())

    /** Confere a chave no Google e guarda. */
    @JavascriptInterface
    fun setKey(key: String) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { Coach.configure(activity, key.trim()) }
                send(statusJson().put("justSet", true))
            } catch (e: Exception) {
                send(statusJson().put("error", e.message ?: "erro"))
            }
        }
    }

    @JavascriptInterface
    fun clear() { Coach.clear(activity); send(statusJson()) }

    /** Resumo dos treinos recentes, usado no aviso diário com o app fechado. */
    @JavascriptInterface
    fun setDaily(text: String) = Coach.saveDaily(activity, text)

    /** Pede a review de um treino. id volta igual na resposta. */
    @JavascriptInterface
    fun review(id: String, prompt: String) {
        scope.launch {
            val out = JSONObject().put("kind", "review").put("id", id)
            try {
                out.put("text", withContext(Dispatchers.IO) { Coach.ask(activity, prompt) })
            } catch (e: Exception) {
                out.put("error", e.message ?: e.javaClass.simpleName)
            }
            send(out)
        }
    }

    /** Mostra agora o aviso diário, para testar. */
    @JavascriptInterface
    fun testDaily() {
        scope.launch {
            val msg = withContext(Dispatchers.IO) { Reminders.check(activity, force = true) }
            send(JSONObject().put("kind", "daily").put("msg", msg))
        }
    }
}
