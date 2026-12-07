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
        "Escreva texto corrido, curto, com os números em algarismos, sem emojis, sem listas, sem asteriscos e sem markdown."

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun key(ctx: Context) = prefs(ctx).getString("key", "").orEmpty()
    fun hasKey(ctx: Context) = key(ctx).isNotEmpty()
    fun model(ctx: Context) = prefs(ctx).getString("model", "").orEmpty()
    fun daily(ctx: Context) = prefs(ctx).getString("daily", "").orEmpty()
    fun saveDaily(ctx: Context, text: String) = prefs(ctx).edit().putString("daily", text).apply()
    fun clear(ctx: Context) = prefs(ctx).edit().remove("key").remove("model").apply()

    /** Guarda a chave e a lista de modelos que ela pode usar. Lança erro se a chave não servir. */
    fun configure(ctx: Context, key: String) {
        val models = listModels(key, 15000)
        prefs(ctx).edit().putString("key", key).putString("models", models.joinToString(",")).remove("model").remove("think").apply()
    }

    /**
     * Modelos Flash que a chave pode usar, na ordem de preferência.
     * No plano gratuito os mais novos vivem lotados e não respondem, então a lista inteira
     * fica guardada e o app desce para o próximo quando um não responde.
     */
    private fun listModels(key: String, timeout: Int): List<String> {
        val list = JSONObject(http("GET", BASE + "models?pageSize=200", key, null, timeout)).optJSONArray("models") ?: JSONArray()
        val names = mutableListOf<String>()
        for (i in 0 until list.length()) {
            val m = list.getJSONObject(i)
            val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
            val name = m.optString("name").removePrefix("models/")
            if (methods.contains("generateContent") && name.startsWith("gemini")) names.add(name)
        }
        if (names.isEmpty()) throw IOException("essa chave não tem nenhum modelo liberado")
        // só os de texto com versão no nome: gemini-3.6-flash, gemini-3.5-flash-lite
        val ver = Regex("^gemini-(\\d+(?:\\.\\d+)?)-flash(-lite)?$")
        val flash = names.mapNotNull { n -> ver.find(n)?.let { Triple(n, it.groupValues[1].toDouble(), it.groupValues[2].isNotEmpty()) } }
        val out = flash.filter { !it.third }.sortedByDescending { it.second }.map { it.first }.toMutableList()
        // os Lite respondem em 2 s e quase nunca estão lotados: ficam de reserva
        if ("gemini-flash-lite-latest" in names) out.add("gemini-flash-lite-latest")
        out.addAll(flash.filter { it.third }.sortedByDescending { it.second }.map { it.first })
        if (out.isEmpty()) out.addAll(names.filter { it.contains("flash") && !Regex("image|tts|audio|live|omni").containsMatchIn(it) }.ifEmpty { names })
        return out.distinct().take(8)
    }

    /**
     * Pergunta ao treinador. Bloqueia a thread: chame fora da thread principal.
     * Começa pelo modelo que respondeu da última vez. Cada modelo tem 15 s. Se não responder, vai para o próximo.
     */
    fun ask(ctx: Context, user: String, timeout: Int = 90000): String {
        val key = key(ctx)
        if (key.isEmpty()) throw IOException("falta a chave do treinador")
        var models = prefs(ctx).getString("models", "").orEmpty().split(",").filter { it.isNotEmpty() }
        if (models.isEmpty()) {
            models = listModels(key, minOf(timeout, 15000))
            prefs(ctx).edit().putString("models", models.joinToString(",")).apply()
        }
        val good = model(ctx)
        val order = if (good in models) listOf(good) + models.filter { it != good } else models
        val deadline = System.currentTimeMillis() + timeout
        var last: IOException? = null
        var gone = false
        for (m in order) {
            val left = (deadline - System.currentTimeMillis()).toInt()
            if (left < 3000) break
            try {
                val text = generateFast(ctx, key, m, user, minOf(left, 15000))
                if (m != good) prefs(ctx).edit().putString("model", m).apply()
                return text
            } catch (e: Busy) {
                last = e
            } catch (e: ModelGone) {
                last = e; gone = true
            } catch (e: BadRequest) {
                last = e
            }
        }
        // o Google aposentou algum modelo: refaz a lista na próxima vez
        if (gone) prefs(ctx).edit().remove("models").remove("model").apply()
        throw last ?: IOException("o treinador não respondeu")
    }

    /**
     * Os modelos novos "pensam" antes de responder e podem levar mais de 30 s.
     * Pede o mínimo de raciocínio. Cada modelo aceita um jeito diferente de pedir isso,
     * então tenta em ordem e guarda o primeiro que o modelo aceitar.
     */
    private fun generateFast(ctx: Context, key: String, model: String, user: String, timeout: Int): String {
        val modes = listOf("low", "minimal", "budget0", "none")
        val saved = prefs(ctx).getString("think", "").orEmpty()
        val order = if (saved in modes) listOf(saved) + modes.filter { it != saved } else modes
        var last: IOException? = null
        for (mode in order) {
            try {
                val text = generate(key, model, user, timeout, mode)
                if (mode != saved) prefs(ctx).edit().putString("think", mode).apply()
                return text
            } catch (e: BadRequest) {
                last = e // o modelo não aceita esse jeito: tenta o próximo
            }
        }
        throw last ?: IOException("o treinador não respondeu")
    }

    private class ModelGone : IOException("modelo indisponível")
    private class BadRequest(msg: String) : IOException(msg)
    /** Modelo lotado ou lento: vale tentar o próximo. */
    private class Busy(msg: String) : IOException(msg)

    private fun generate(key: String, model: String, user: String, timeout: Int, think: String): String {
        val safety = JSONArray()
        // o treinador xinga o próprio usuário de propósito: libera só a categoria de assédio
        safety.put(JSONObject().put("category", "HARM_CATEGORY_HARASSMENT").put("threshold", "BLOCK_NONE"))
        for (c in listOf("HARM_CATEGORY_HATE_SPEECH", "HARM_CATEGORY_SEXUALLY_EXPLICIT", "HARM_CATEGORY_DANGEROUS_CONTENT"))
            safety.put(JSONObject().put("category", c).put("threshold", "BLOCK_ONLY_HIGH"))
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", PERSONA))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", user)))))
            .put("generationConfig", JSONObject().put("temperature", 1.0).put("maxOutputTokens", 4096).also {
                when (think) {
                    "minimal", "low" -> it.put("thinkingConfig", JSONObject().put("thinkingLevel", think))
                    "budget0" -> it.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                }
            })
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
        val code: Int
        val text: String
        try {
            code = c.responseCode
            text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        } catch (e: java.net.SocketTimeoutException) {
            throw Busy("o Google demorou demais para responder. Tente de novo")
        } catch (e: java.net.UnknownHostException) {
            throw IOException("sem internet")
        }
        if (code in 200..299) return text
        if (code == 404) throw ModelGone()
        if (code == 400 && text.contains("API key not valid")) throw IOException("chave inválida. Confira se copiou a chave inteira")
        if (code == 401 || code == 403) throw IOException("o Google recusou a chave")
        if (code == 429) throw Busy("limite gratuito do Google atingido. Tente mais tarde")
        if (code >= 500) throw Busy("o Google está sobrecarregado agora. Tente mais tarde")
        val msg = try { JSONObject(text).optJSONObject("error")?.optString("message").orEmpty() } catch (e: Exception) { "" }
        if (code == 400) throw BadRequest("o Google recusou o pedido" + if (msg.isNotEmpty()) ": " + msg.take(160) else "")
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
