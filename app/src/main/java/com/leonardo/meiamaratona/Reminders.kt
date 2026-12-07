package com.leonardo.meiamaratona

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Lembretes de treino atrasado.
 * A página manda a lista de treinos do plano ainda não feitos (setPending).
 * Um alarme diário às 8h confere a lista, mesmo com o app fechado, e avisa
 * os treinos de 1 a 3 dias atrás que continuam pendentes.
 */
object Reminders {
    private const val PREFS = "lembretes"
    private const val CHANNEL = "atrasados"
    private const val HOUR = 8
    private const val LATE_DAYS = 3L
    const val ACTION_CHECK = "com.leonardo.meiamaratona.CHECK_LATE"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context) = prefs(ctx).getBoolean("enabled", false)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("enabled", on).apply()
        if (on) schedule(ctx) else cancel(ctx)
    }

    fun savePending(ctx: Context, json: String) {
        prefs(ctx).edit().putString("pending", json).apply()
    }

    private fun alarmIntent(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, 0,
            Intent(ctx, ReminderReceiver::class.java).setAction(ACTION_CHECK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    fun schedule(ctx: Context) {
        val now = LocalDateTime.now()
        var next = LocalDateTime.of(LocalDate.now(), LocalTime.of(HOUR, 0))
        if (!next.isAfter(now)) next = next.plusDays(1)
        val at = next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.setInexactRepeating(AlarmManager.RTC_WAKEUP, at, AlarmManager.INTERVAL_DAY, alarmIntent(ctx))
    }

    private fun cancel(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(alarmIntent(ctx))
    }

    fun canNotify(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /**
     * Aviso diário. Com a chave do treinador, ele escreve o recado (atrasado ou em dia).
     * Sem a chave, ou se a internet falhar, vale o aviso simples de treino atrasado.
     * Faz chamada de rede: rode fora da thread principal. Devolve um texto para o teste manual.
     */
    fun check(ctx: Context, force: Boolean = false): String {
        if (!force && !isEnabled(ctx)) return ""
        if (!canNotify(ctx)) return "Sem permissão para notificações. Ative os lembretes primeiro"
        val today = LocalDate.now()
        val fmt = DateTimeFormatter.ofPattern("EEE dd/MM", Locale("pt", "BR"))
        val late = mutableListOf<String>()
        val todo = mutableListOf<String>()
        try {
            val arr = JSONArray(prefs(ctx).getString("pending", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val d = LocalDate.parse(o.getString("d"))
                if (d.isBefore(today) && !d.isBefore(today.minusDays(LATE_DAYS))) {
                    late.add(o.getString("t") + ", " + d.format(fmt).replace(".", ""))
                } else if (d == today) todo.add(o.getString("t"))
            }
        } catch (e: Exception) {
            return "Não consegui ler os treinos"
        }

        var coachText: String? = null
        var coachError = ""
        if (Coach.hasKey(ctx)) {
            val prompt = "Hoje é " + today.format(DateTimeFormatter.ofPattern("EEEE, dd/MM/yyyy", Locale("pt", "BR"))) + ".\n" +
                "Treinos do plano atrasados, sem marcar nos últimos 3 dias: " + (if (late.isEmpty()) "nenhum" else late.joinToString("; ")) + ".\n" +
                "Treino do plano para hoje ainda não feito: " + (if (todo.isEmpty()) "nenhum" else todo.joinToString("; ")) + ".\n" +
                Coach.daily(ctx) + "\n\n" +
                "Escreva o recado de hoje para o atleta em no máximo 45 palavras. Se tem treino atrasado, dê a bronca. " +
                "Se está em dia, reconheça. Diga o que ele tem que fazer hoje."
            try {
                // com o app fechado o Android dá menos tempo para o alarme terminar
                coachText = Coach.ask(ctx, prompt, if (force) 90000 else 25000)
                Coach.saveLast(ctx, coachText)
            } catch (e: Exception) { coachError = e.message ?: "erro" }
        }
        if (coachText == null && late.isEmpty()) {
            return if (coachError.isNotEmpty()) "O treinador falhou: $coachError" else if (Coach.hasKey(ctx)) "" else "Nenhum treino atrasado. Sem a chave do treinador não há recado diário"
        }

        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Treinos atrasados", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            ctx, 0,
            // reabre o app que já está aberto em vez de criar uma segunda cópia
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentIntent(open)
            .setAutoCancel(true)
        if (coachText != null) {
            b.setContentTitle(if (late.isEmpty()) "Recado do treinador" else if (late.size == 1) "Treino atrasado" else "${late.size} treinos atrasados")
                .setContentText(coachText)
                .setStyle(Notification.BigTextStyle().bigText(coachText))
        } else {
            val style = Notification.InboxStyle()
            late.forEach { style.addLine(it) }
            b.setContentTitle(if (late.size == 1) "Treino atrasado" else "${late.size} treinos atrasados")
                .setContentText(if (late.size == 1) late[0] else late.joinToString(" e "))
                .setStyle(style)
        }
        nm.notify(1, b.build())
        return if (coachText != null) "ok" else if (coachError.isNotEmpty()) "O treinador falhou: $coachError. Mostrei o aviso simples" else "ok"
    }
}

/** Recebe o alarme diário e o aviso de celular ligado (para reagendar). */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                if (Reminders.isEnabled(ctx)) Reminders.schedule(ctx)
            Reminders.ACTION_CHECK -> {
                // o recado do treinador vem pela internet: roda fora da thread principal
                val pending = goAsync()
                val app = ctx.applicationContext
                Thread {
                    try { Reminders.check(app) } catch (e: Exception) { } finally { pending.finish() }
                }.start()
            }
        }
    }
}

/** Ponte com a página: window.Notify.* e respostas em window.notifyResult(json). */
class NotifyBridge(private val activity: Activity, private val webView: WebView) {

    private fun send(enabled: Boolean, denied: Boolean = false) {
        val json = JSONObject().put("enabled", enabled).put("denied", denied).toString()
        activity.runOnUiThread {
            webView.evaluateJavascript("window.notifyResult && window.notifyResult(" + JSONObject.quote(json) + ")", null)
        }
    }

    @JavascriptInterface
    fun setPending(json: String) = Reminders.savePending(activity, json)

    @JavascriptInterface
    fun isEnabled(): Boolean = Reminders.isEnabled(activity) && Reminders.canNotify(activity)

    @JavascriptInterface
    fun enable() {
        activity.runOnUiThread {
            if (Reminders.canNotify(activity)) {
                Reminders.setEnabled(activity, true); send(true)
            } else if (Build.VERSION.SDK_INT >= 33) {
                activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
            }
        }
    }

    @JavascriptInterface
    fun disable() {
        Reminders.setEnabled(activity, false); send(false)
    }

    fun onPermissionResult(granted: Boolean) {
        Reminders.setEnabled(activity, granted)
        send(granted, denied = !granted)
    }

    companion object {
        const val REQ_NOTIFY = 1003
    }
}
