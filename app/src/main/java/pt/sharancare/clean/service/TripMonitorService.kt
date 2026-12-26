package pt.sharancare.clean.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import pt.sharancare.clean.MainActivity
import pt.sharancare.clean.R
import pt.sharancare.clean.domain.RegenPhase
import pt.sharancare.clean.obd.ConnState
import pt.sharancare.clean.obd.ObdManager
import pt.sharancare.clean.obd.ObdState

/**
 * Política do serviço de monitorização (0.8.1, council P1), pura/testável:
 * arranca só com sessão ECU realmente ativa (1.ª resposta Mode 01 não
 * vazia — quem chama é ObdManager.applySample, não o socket/init);
 * degrada/para após 120 s SEM_RESPOSTA, salvo regeneração confirmada
 * ou viagem ativa. Notificação só com valores frescos: fuligem <60 s,
 * distância só com viagem ativa; senão só estado/mensagem.
 */
object MonitorPolicy {
    const val SEM_RESPOSTA_TIMEOUT_MS = 120_000L
    const val SOOT_FRESH_MS = 60_000L

    fun shouldStop(s: ObdState, nowMs: Long): Boolean = when (s.conn) {
        ConnState.DESLIGADO, ConnState.OCUPADO_OU_INACESSIVEL -> true
        ConnState.A_LIGAR -> s.lastLiveAtMs == 0L // sem sessão real, sem serviço
        ConnState.LIGADO -> false
        ConnState.SEM_RESPOSTA -> {
            val regen = s.phase == RegenPhase.ATIVA || s.dpf.regenActiveConfirmed
            !regen && !s.tripActive &&
                (s.lastLiveAtMs == 0L || nowMs - s.lastLiveAtMs > SEM_RESPOSTA_TIMEOUT_MS)
        }
    }

    fun notificationText(s: ObdState, nowMs: Long): String = buildString {
        append(s.message)
        if (s.tripActive && s.tripDistanceKm > 0.1)
            append(" · ${"%.1f".format(s.tripDistanceKm)} km")
        val soot = s.dpf.sootGrams
        if (soot.fresh(nowMs, SOOT_FRESH_MS))
            soot.value?.let { append(" · DPF ${"%.1f".format(it)} g") }
    }
}

/**
 * Serviço leve durante a viagem: notificação com estado real, atualizada a
 * cada 10 s; o tick verifica o timeout SEM_RESPOSTA e faz stopSelf.
 * Sem trabalho próprio de OBD — quem lê é o processo da app; o serviço
 * só o mantém vivo em segundo plano.
 */
class TripMonitorService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var lastText = ""
    private val tick = object : Runnable {
        override fun run() {
            val s = ObdManager.state
            val now = System.currentTimeMillis()
            if (MonitorPolicy.shouldStop(s, now)) {
                stopSelf(); return
            }
            val text = MonitorPolicy.notificationText(s, now)
            if (lastText != text) {
                lastText = text
                getSystemService(NotificationManager::class.java)
                    .notify(1, buildNotification(text))
            }
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Monitorização Sharan Care", NotificationManager.IMPORTANCE_LOW)
        )
        val text = MonitorPolicy.notificationText(
            ObdManager.state, System.currentTimeMillis())
        lastText = text
        val type = if (Build.VERSION.SDK_INT >= 34)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        else 0
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(1, buildNotification(text), type)
            else startForeground(1, buildNotification(text))
        } catch (_: Exception) {
            // Sem permissão de localização, tenta só connectedDevice.
            try {
                if (Build.VERSION.SDK_INT >= 34)
                    startForeground(1, buildNotification(text),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                else startForeground(1, buildNotification(text))
            } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        }
        // Arrancado sem sessão real (corrida com desligar): degradar já.
        if (MonitorPolicy.shouldStop(ObdManager.state, System.currentTimeMillis())) {
            stopSelf(); return START_NOT_STICKY
        }
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 10_000)
        return START_NOT_STICKY
    }

    private fun buildNotification(text: String): Notification {
        // CLEAR_TOP|SINGLE_TOP + launchMode singleTop no Manifest:
        // reutiliza a MainActivity existente, sem duplicar ecrã/estado.
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val open = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Sharan Care a monitorizar")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "trip_monitor"
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, TripMonitorService::class.java))
            } catch (_: Exception) { /* app continua em primeiro plano */ }
        }
        fun stop(context: Context) {
            try { context.stopService(Intent(context, TripMonitorService::class.java)) } catch (_: Exception) {}
        }
    }
}
