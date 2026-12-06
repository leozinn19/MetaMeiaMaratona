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

    /** Lista os treinos atrasados (data entre hoje-3 e ontem) e mostra a notificação. */
    fun check(ctx: Context) {
        if (!isEnabled(ctx) || !canNotify(ctx)) return
        val today = LocalDate.now()
        val fmt = DateTimeFormatter.ofPattern("EEE dd/MM", Locale("pt", "BR"))
        val late = mutableListOf<String>()
        try {
            val arr = JSONArray(prefs(ctx).getString("pending", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val d = LocalDate.parse(o.getString("d"))
                if (d.isBefore(today) && !d.isBefore(today.minusDays(LATE_DAYS))) {
                    late.add(o.getString("t") + ", " + d.format(fmt).replace(".", ""))
                }
            }
        } catch (e: Exception) {
            return
        }
        if (late.isEmpty()) return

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
        val title = if (late.size == 1) "Treino atrasado" else "${late.size} treinos atrasados"
        val style = Notification.InboxStyle()
        late.forEach { style.addLine(it) }
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(if (late.size == 1) late[0] else late.joinToString(" e "))
            .setStyle(style)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(1, n)
    }
}

/** Recebe o alarme diário e o aviso de celular ligado (para reagendar). */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                if (Reminders.isEnabled(ctx)) Reminders.schedule(ctx)
            Reminders.ACTION_CHECK -> Reminders.check(ctx)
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
