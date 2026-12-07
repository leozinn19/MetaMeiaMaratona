package com.leonardo.meiamaratona

import android.app.Activity
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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
        "Fale como brasileiro fala na rua: palavras simples do dia a dia, frases curtas, gíria do Brasil. Nada de palavra difícil, rebuscada, antiga ou de Portugal. " +
        "Escreva texto corrido, curto, com os números em algarismos, sem emojis, sem listas, sem asteriscos e sem markdown."

    /** Jeito de falar pedido ao modelo de voz. */
    private const val VOICE_STYLE =
        "Leia com sotaque brasileiro de São Paulo, nunca com sotaque de Portugal. Fale como um técnico de futebol brasileiro durão e arrogante " +
        "dando bronca no vestiário, em tom de conversa, firme e debochado, sem soar formal: "
    val VOICES = listOf("Orus", "Algenib", "Fenrir")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun key(ctx: Context) = prefs(ctx).getString("key", "").orEmpty()
    fun hasKey(ctx: Context) = key(ctx).isNotEmpty()
    fun model(ctx: Context) = prefs(ctx).getString("model", "").orEmpty()
    fun daily(ctx: Context) = prefs(ctx).getString("daily", "").orEmpty()
    fun saveDaily(ctx: Context, text: String) = prefs(ctx).edit().putString("daily", text).apply()
    /** Último recado diário que o treinador escreveu, para ler e ouvir dentro do app. */
    fun last(ctx: Context) = prefs(ctx).getString("last", "").orEmpty()
    fun saveLast(ctx: Context, text: String) = prefs(ctx).edit().putString("last", text).apply()
    fun voice(ctx: Context) = prefs(ctx).getString("voice", "").orEmpty().ifEmpty { VOICES[0] }
    fun saveVoice(ctx: Context, v: String) { if (v in VOICES) prefs(ctx).edit().putString("voice", v).apply() }
    fun clear(ctx: Context) = prefs(ctx).edit().remove("key").remove("model").remove("models").remove("tts").remove("think").apply()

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
    private fun modelNames(key: String, timeout: Int): List<String> {
        val list = JSONObject(http("GET", BASE + "models?pageSize=200", key, null, timeout)).optJSONArray("models") ?: JSONArray()
        val names = mutableListOf<String>()
        for (i in 0 until list.length()) {
            val m = list.getJSONObject(i)
            val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
            val name = m.optString("name").removePrefix("models/")
            if (methods.contains("generateContent") && name.startsWith("gemini")) names.add(name)
        }
        if (names.isEmpty()) throw IOException("essa chave não tem nenhum modelo liberado")
        return names
    }

    /** Modelos de voz da chave. Os Lite primeiro, porque respondem mais rápido. */
    private fun ttsModels(ctx: Context, key: String, timeout: Int): List<String> {
        val saved = prefs(ctx).getString("tts", "").orEmpty().split(",").filter { it.isNotEmpty() }
        if (saved.isNotEmpty()) return saved
        val tts = modelNames(key, timeout).filter { it.contains("flash") && it.contains("tts") }
        val out = (tts.filter { it.contains("lite") }.sortedDescending() + tts.filter { !it.contains("lite") }.sortedDescending()).take(5)
        if (out.isEmpty()) throw IOException("essa chave não tem modelo de voz liberado")
        prefs(ctx).edit().putString("tts", out.joinToString(",")).apply()
        return out
    }

    /** Som pronto para tocar: PCM de 16 bits, mono. */
    class Audio(val pcm: ByteArray, val rate: Int)

    /**
     * Transforma o texto em fala com a voz escolhida. Bloqueia a thread.
     * O som fica guardado no cache do app, então ouvir de novo não gasta o limite gratuito.
     */
    fun speak(ctx: Context, text: String, timeout: Int = 60000): Audio {
        val key = key(ctx)
        if (key.isEmpty()) throw IOException("falta a chave do treinador")
        val voice = voice(ctx)
        val dir = File(ctx.cacheDir, "voz").apply { mkdirs() }
        val name = "v" + Integer.toHexString((voice + "|" + text).hashCode()) + "-" + text.length
        dir.listFiles { f -> f.name.startsWith("$name-") }?.firstOrNull()?.let { f ->
            val rate = f.name.substringAfterLast("-").removeSuffix(".pcm").toIntOrNull() ?: 24000
            return Audio(f.readBytes(), rate)
        }
        val deadline = System.currentTimeMillis() + timeout
        var last: IOException? = null
        var gone = false
        for (m in ttsModels(ctx, key, minOf(timeout, 15000))) {
            val left = (deadline - System.currentTimeMillis()).toInt()
            if (left < 3000) break
            try {
                val audio = synth(key, m, voice, text, minOf(left, 25000))
                try {
                    File(dir, "$name-${audio.rate}.pcm").writeBytes(audio.pcm)
                    dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(15)?.forEach { it.delete() }
                } catch (e: Exception) { }
                return audio
            } catch (e: Busy) {
                last = e
            } catch (e: ModelGone) {
                last = e; gone = true
            } catch (e: BadRequest) {
                last = e
            }
        }
        if (gone) prefs(ctx).edit().remove("tts").apply()
        throw last ?: IOException("a voz não respondeu")
    }

    private fun synth(key: String, model: String, voice: String, text: String, timeout: Int): Audio {
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", VOICE_STYLE + text)))))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("languageCode", "pt-BR").put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
        val resp = JSONObject(http("POST", BASE + "models/" + model + ":generateContent", key, body.toString(), timeout))
        val parts = resp.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
        var inl: JSONObject? = null
        if (parts != null) for (i in 0 until parts.length()) {
            inl = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
            break
        }
        val data = inl?.optString("data").orEmpty()
        if (data.isEmpty()) throw Busy("a voz não respondeu")
        val bytes = Base64.decode(data, Base64.DEFAULT)
        // alguns modelos mandam um arquivo WAV, outros só as amostras
        if (bytes.size > 44 && String(bytes, 0, 4, Charsets.ISO_8859_1) == "RIFF") {
            val rate = (bytes[24].toInt() and 0xFF) or ((bytes[25].toInt() and 0xFF) shl 8) or ((bytes[26].toInt() and 0xFF) shl 16) or ((bytes[27].toInt() and 0xFF) shl 24)
            var at = 12
            while (at + 8 <= bytes.size) {
                val id = String(bytes, at, 4, Charsets.ISO_8859_1)
                val len = (bytes[at + 4].toInt() and 0xFF) or ((bytes[at + 5].toInt() and 0xFF) shl 8) or ((bytes[at + 6].toInt() and 0xFF) shl 16) or ((bytes[at + 7].toInt() and 0xFF) shl 24)
                if (id == "data") {
                    val end = if (len <= 0 || at + 8 + len > bytes.size) bytes.size else at + 8 + len
                    return Audio(bytes.copyOfRange(at + 8, end), if (rate in 8000..48000) rate else 24000)
                }
                if (len < 0) break
                at += 8 + len + (len and 1)
            }
            return Audio(bytes.copyOfRange(44, bytes.size), if (rate in 8000..48000) rate else 24000)
        }
        val rate = Regex("rate=(\\d+)").find(inl?.optString("mimeType").orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 24000
        return Audio(bytes, rate)
    }

    private fun listModels(key: String, timeout: Int): List<String> {
        val names = modelNames(key, timeout)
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
     * Começa pelo modelo que respondeu da última vez. Cada modelo tem 25 s. Se não responder, vai para o próximo.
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
                val text = generateFast(ctx, key, m, user, minOf(left, 25000))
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
        .put("voice", Coach.voice(activity)).put("last", Coach.last(activity))

    private var track: AudioTrack? = null
    private var speaking = ""

    private fun stopTrack() {
        val t = track
        track = null
        speaking = ""
        try { t?.pause(); t?.flush() } catch (e: Exception) { }
        try { t?.release() } catch (e: Exception) { }
    }

    @JavascriptInterface
    fun setVoice(v: String) { Coach.saveVoice(activity, v); send(statusJson()) }

    /** Para a fala que estiver tocando. */
    @JavascriptInterface
    fun stopVoice() {
        activity.runOnUiThread {
            val id = speaking
            stopTrack()
            if (id.isNotEmpty()) send(JSONObject().put("kind", "voice").put("id", id).put("state", "done"))
        }
    }

    /** Lê o texto em voz alta. Respostas em coachResult({kind:"voice", id, state}). */
    @JavascriptInterface
    fun speak(id: String, text: String) {
        scope.launch {
            stopTrack()
            speaking = id
            send(JSONObject().put("kind", "voice").put("id", id).put("state", "loading"))
            try {
                val audio = withContext(Dispatchers.IO) { Coach.speak(activity, text) }
                if (speaking != id) return@launch // o usuário parou ou pediu outro enquanto carregava
                val frames = audio.pcm.size / 2
                val t = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(audio.rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(frames * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                t.write(audio.pcm, 0, frames * 2)
                t.setNotificationMarkerPosition(maxOf(1, frames - 240))
                t.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(tr: AudioTrack) {
                        if (track === tr) { stopTrack(); send(JSONObject().put("kind", "voice").put("id", id).put("state", "done")) }
                    }
                    override fun onPeriodicNotification(tr: AudioTrack) { }
                })
                track = t
                t.play()
                send(JSONObject().put("kind", "voice").put("id", id).put("state", "playing"))
            } catch (e: Exception) {
                if (speaking == id) speaking = ""
                send(JSONObject().put("kind", "voice").put("id", id).put("state", "error").put("error", e.message ?: e.javaClass.simpleName))
            }
        }
    }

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
