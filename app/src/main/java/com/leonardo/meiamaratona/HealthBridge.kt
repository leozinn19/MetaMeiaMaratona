package com.leonardo.meiamaratona

import android.app.Activity
import android.content.Intent
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRouteResult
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
            val st = when (HealthConnectClient.getSdkStatus(activity)) {
                HealthConnectClient.SDK_AVAILABLE -> {
                    val granted = try {
                        HealthConnectClient.getOrCreate(activity).permissionController.getGrantedPermissions()
                    } catch (e: Exception) { emptySet() }
                    if (granted.contains(HealthPermission.getReadPermission(ExerciseSessionRecord::class))) "ok" else "sem_permissao"
                }
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "atualizar"
                else -> "indisponivel"
            }
            send(JSONObject().put("kind", "status").put("status", st))
        }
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
        send(JSONObject().put("kind", "status").put("status", if (ok) "ok" else "sem_permissao").put("afterRequest", true))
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
                val sessions = readAll(c, ExerciseSessionRecord::class, TimeRangeFilter.between(since, now))
                    .filter {
                        it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_RUNNING ||
                        it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL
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

    private suspend fun sessionJson(c: HealthConnectClient, s: ExerciseSessionRecord): JSONObject {
        val range = TimeRangeFilter.between(s.startTime, s.endTime)
        val o = JSONObject()
            .put("id", s.metadata.id)
            .put("start", s.startTime.toEpochMilli())
            .put("end", s.endTime.toEpochMilli())
            .put("treadmill", s.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL)
            .put("title", s.title ?: "")

        // totais da sessão (o Health Connect já remove duplicados entre apps)
        try {
            val agg = c.aggregate(
                AggregateRequest(
                    setOf(
                        DistanceRecord.DISTANCE_TOTAL, StepsRecord.COUNT_TOTAL,
                        TotalCaloriesBurnedRecord.ENERGY_TOTAL, ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL,
                        HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MAX
                    ),
                    range
                )
            )
            agg.get(DistanceRecord.DISTANCE_TOTAL)?.let { o.put("distM", it.inMeters) }
            agg.get(StepsRecord.COUNT_TOTAL)?.let { o.put("steps", it) }
            (agg.get(TotalCaloriesBurnedRecord.ENERGY_TOTAL) ?: agg.get(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL))
                ?.let { o.put("kcal", it.inKilocalories) }
            agg.get(HeartRateRecord.BPM_AVG)?.let { o.put("hrAvg", it) }
            agg.get(HeartRateRecord.BPM_MAX)?.let { o.put("hrMax", it) }
        } catch (e: Exception) { o.put("aggError", e.message ?: "") }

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
