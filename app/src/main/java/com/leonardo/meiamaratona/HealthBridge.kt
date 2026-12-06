package com.leonardo.meiamaratona

import android.app.Activity
import android.content.Intent
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import kotlin.reflect.KClass

/**
 * Ponte entre a página e o Health Connect.
 * A página chama window.Health.* e recebe as respostas em window.hcResult(json).
 * Só lê dados, nunca grava nada no Health Connect.
 */
class HealthBridge(
    private val activity: Activity,
    private val webView: WebView,
    private val scope: CoroutineScope
) {
    private val permissions: Set<String> = setOf(
        HealthPermission.getReadPermission(ExerciseSessionRecord::class),
        HealthPermission.getReadPermission(HeartRateRecord::class),
        HealthPermission.getReadPermission(StepsRecord::class),
        HealthPermission.getReadPermission(DistanceRecord::class),
        HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class),
        HealthPermission.getReadPermission(SpeedRecord::class)
    )
    private val contract = PermissionController.createRequestPermissionResultContract()

    private fun client(): HealthConnectClient? =
        if (HealthConnectClient.getSdkStatus(activity) == HealthConnectClient.SDK_AVAILABLE)
            HealthConnectClient.getOrCreate(activity) else null

    private fun send(obj: JSONObject) {
        val js = "window.hcResult && window.hcResult(" + JSONObject.quote(obj.toString()) + ")"
        activity.runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    /** "ok", "sem_permissao", "atualizar" ou "indisponivel" via hcResult({kind:"status"}) */
    @JavascriptInterface
    fun status() {
        scope.launch {
            var missing = JSONArray()
            val st = when (HealthConnectClient.getSdkStatus(activity)) {
                HealthConnectClient.SDK_AVAILABLE -> {
                    val granted = try {
                        HealthConnectClient.getOrCreate(activity).permissionController.getGrantedPermissions()
                    } catch (e: Exception) { emptySet() }
                    missing = missingNames(granted)
                    if (granted.contains(HealthPermission.getReadPermission(ExerciseSessionRecord::class))) "ok" else "sem_permissao"
                }
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "atualizar"
                else -> "indisponivel"
            }
            send(JSONObject().put("kind", "status").put("status", st).put("missing", missing))
        }
    }

    /** Nomes (como aparecem na tela) das permissões de leitura que ainda não foram liberadas. */
    private fun missingNames(granted: Set<String>): JSONArray {
        val names = listOf(
            ExerciseSessionRecord::class to "Exercício",
            DistanceRecord::class to "Distância",
            HeartRateRecord::class to "Frequência cardíaca",
            StepsRecord::class to "Passos",
            SpeedRecord::class to "Velocidade",
            TotalCaloriesBurnedRecord::class to "Total de calorias queimadas",
            ActiveCaloriesBurnedRecord::class to "Calorias ativas queimadas"
        )
        val arr = JSONArray()
        for ((k, n) in names) if (!granted.contains(HealthPermission.getReadPermission(k))) arr.put(n)
        return arr
    }

    /** Abre a tela do sistema para o usuário liberar a leitura. */
    @JavascriptInterface
    fun connect() {
        activity.runOnUiThread {
            try {
                activity.startActivityForResult(contract.createIntent(activity, permissions), REQ_HEALTH)
            } catch (e: Exception) {
                send(JSONObject().put("kind", "status").put("status", "indisponivel"))
            }
        }
    }

    /** Chamado pela MainActivity quando a tela de permissão fecha. */
    fun onPermissionResult(resultCode: Int, data: Intent?) {
        val granted = contract.parseResult(resultCode, data)
        val ok = granted.contains(HealthPermission.getReadPermission(ExerciseSessionRecord::class))
        send(JSONObject().put("kind", "status").put("status", if (ok) "ok" else "sem_permissao").put("afterRequest", true).put("missing", missingNames(granted)))
    }

    /** Lê as corridas a partir de sinceMs (texto com milissegundos) e devolve hcResult({kind:"sessions"}). */
    @JavascriptInterface
    fun sync(sinceMs: String) {
        scope.launch {
            val out = JSONObject().put("kind", "sessions")
            try {
                val c = client() ?: throw IllegalStateException("Health Connect indisponível")
                val since = Instant.ofEpochMilli(sinceMs.toLongOrNull() ?: 0L)
                val now = Instant.now()
                val all = readAll(c, ExerciseSessionRecord::class, TimeRangeFilter.between(since, now))
                // diagnóstico: tudo o que o Health Connect tem de exercício no período, por tipo
                val types = JSONObject()
                all.groupingBy { it.exerciseType }.eachCount().forEach { (t, n) -> types.put(t.toString(), n) }
                out.put("types", types).put("total", all.size).put("since", since.toEpochMilli())
                try { out.put("missing", missingNames(c.permissionController.getGrantedPermissions())) } catch (e: Exception) { }
                val sessions = all.filter {
                    isStrength(it) ||
                    it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_RUNNING ||
                    it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL ||
                    Regex("corr|run|esteira|treadmill", RegexOption.IGNORE_CASE).containsMatchIn(it.title ?: "")
                }
                val arr = JSONArray()
                for (s in sessions) arr.put(sessionJson(c, s))
                out.put("sessions", arr)
            } catch (e: Exception) {
                out.put("error", e.message ?: e.javaClass.simpleName)
            }
            send(out)
        }
    }

    /** Treino de força: musculação, força, calistenia ou título que diga isso. */
    private fun isStrength(s: ExerciseSessionRecord): Boolean =
        s.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING ||
        s.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING ||
        s.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS ||
        Regex("for[çc]a|fortalec|muscula|strength", RegexOption.IGNORE_CASE).containsMatchIn(s.title ?: "")

    private suspend fun sessionJson(c: HealthConnectClient, s: ExerciseSessionRecord): JSONObject {
        val range = TimeRangeFilter.between(s.startTime, s.endTime)
        val o = JSONObject()
            .put("id", s.metadata.id)
            .put("start", s.startTime.toEpochMilli())
            .put("end", s.endTime.toEpochMilli())
            .put("treadmill", s.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL)
            .put("title", s.title ?: "")
            .put("type", s.exerciseType)
            .put("strength", isStrength(s))
            .put("origin", s.metadata.dataOrigin.packageName)

        // totais da sessão (o Health Connect já remove duplicados entre apps).
        // Um pedido por dado: se faltar a permissão de um, os outros continuam vindo.
        val errs = StringBuilder()
        agg1(c, DistanceRecord.DISTANCE_TOTAL, range, errs)?.let { if (it.inMeters > 0) o.put("distM", it.inMeters) }
        agg1(c, StepsRecord.COUNT_TOTAL, range, errs)?.let { o.put("steps", it) }
        (agg1(c, TotalCaloriesBurnedRecord.ENERGY_TOTAL, range, errs) ?: agg1(c, ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL, range, errs))
            ?.let { o.put("kcal", it.inKilocalories) }
        agg1(c, HeartRateRecord.BPM_AVG, range, errs)?.let { o.put("hrAvg", it) }
        agg1(c, HeartRateRecord.BPM_MAX, range, errs)?.let { o.put("hrMax", it) }
        if (errs.isNotEmpty()) o.put("aggError", errs.toString())

        // frequência e velocidade ao longo da corrida
        try {
            val hr = JSONArray()
            readAll(c, HeartRateRecord::class, range).flatMap { it.samples }
                .filter { !it.time.isBefore(s.startTime) && !it.time.isAfter(s.endTime) }
                .sortedBy { it.time }
                .forEach { hr.put(JSONArray().put(it.time.toEpochMilli()).put(it.beatsPerMinute)) }
            o.put("hr", hr)
        } catch (e: Exception) { o.put("hrError", e.message ?: "") }
        try {
            val sp = JSONArray()
            readAll(c, SpeedRecord::class, range).flatMap { it.samples }
                .filter { !it.time.isBefore(s.startTime) && !it.time.isAfter(s.endTime) }
                .sortedBy { it.time }
                .forEach { sp.put(JSONArray().put(it.time.toEpochMilli()).put(it.speed.inMetersPerSecond)) }
            o.put("speed", sp)
        } catch (e: Exception) { o.put("speedError", e.message ?: "") }

        // trechos e voltas gravados na sessão: mostram quanto tempo foi pausa
        try {
            var pause = 0L
            var active = 0L
            for (g in s.segments) {
                val d = Duration.between(g.startTime, g.endTime).seconds
                if (g.segmentType == ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE || g.segmentType == ExerciseSegment.EXERCISE_SEGMENT_TYPE_REST) pause += d else active += d
            }
            var lapSec = 0L
            for (l in s.laps) lapSec += Duration.between(l.startTime, l.endTime).seconds
            o.put("segN", s.segments.size).put("pauseSec", pause).put("activeSec", active)
            o.put("lapN", s.laps.size).put("lapSec", lapSec)
        } catch (e: Exception) { o.put("segError", e.message ?: "") }

        // registros de distância e de passos com horário: servem para descontar as pausas
        try {
            val d = JSONArray()
            readAll(c, DistanceRecord::class, range).sortedBy { it.startTime }
                .forEach { d.put(JSONArray().put(it.startTime.toEpochMilli()).put(it.endTime.toEpochMilli()).put(it.distance.inMeters)) }
            o.put("distRec", d)
        } catch (e: Exception) { o.put("distError", e.message ?: "") }
        try {
            val st = JSONArray()
            readAll(c, StepsRecord::class, range).sortedBy { it.startTime }
                .forEach { st.put(JSONArray().put(it.startTime.toEpochMilli()).put(it.endTime.toEpochMilli()).put(it.count)) }
            o.put("stepsRec", st)
        } catch (e: Exception) { o.put("stepsError", e.message ?: "") }

        // trajeto, quando o Health Connect já liberou para este app
        val rr = s.exerciseRouteResult
        if (rr is ExerciseRouteResult.Data) {
            val route = JSONArray()
            rr.exerciseRoute.route.forEach {
                route.put(JSONArray().put(it.time.toEpochMilli()).put(it.latitude).put(it.longitude))
            }
            o.put("route", route)
        }
        return o
    }

    private suspend fun <T : Any> agg1(c: HealthConnectClient, metric: AggregateMetric<T>, range: TimeRangeFilter, errs: StringBuilder): T? =
        try {
            c.aggregate(AggregateRequest(setOf(metric), range)).get(metric)
        } catch (e: Exception) {
            if (errs.length < 300) errs.append(e.message ?: e.javaClass.simpleName).append(" | ")
            null
        }

    private suspend fun <T : Record> readAll(c: HealthConnectClient, type: KClass<T>, range: TimeRangeFilter): List<T> {
        val all = mutableListOf<T>()
        var token: String? = null
        do {
            val resp = c.readRecords(ReadRecordsRequest(type, range, emptySet(), true, 1000, token))
            all.addAll(resp.records)
            token = resp.pageToken
        } while (!token.isNullOrEmpty())
        return all
    }

    companion object {
        const val REQ_HEALTH = 1002
    }
}
