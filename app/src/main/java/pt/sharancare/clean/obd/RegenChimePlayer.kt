package pt.sharancare.clean.obd

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import pt.sharancare.clean.domain.RegenChime
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Chime sintetizado estilo aviso VW (sem ficheiros, sem sons proprietários):
 * início = dois tons ascendentes suaves; fim = dois tons descendentes.
 * Sine com harmónico leve e envelope exponencial, como os avisos do tablier.
 * Toca em segundo plano (foreground service mantém o processo; stream de
 * notificação/sonificação audível com Waze/Maps). Respeita modo silencioso.
 */
object RegenChimePlayer {
    private const val SAMPLE_RATE = 44_100

    /** Devolve false se suprimido por modo silencioso/vibração. */
    fun play(context: Context, chime: RegenChime, ignoreSilent: Boolean = false, volume: Float = 0.8f): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (!ignoreSilent && am != null &&
            am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return false
        // Dois sons claramente diferentes: início = 3 tons ascendentes
        // curtos; fim = 2 tons descendentes longos de resolução.
        val notes = when (chime) {
            RegenChime.INICIO -> listOf(880.0, 1108.73, 1318.51)
            RegenChime.FIM -> listOf(1174.66, 783.99)
        }
        val noteMs = if (chime == RegenChime.INICIO) 190 else 380
        thread(name = "regen-chime") { playNotes(notes, noteMs, volume.coerceIn(0f, 1f)) }
        return true
    }

    private fun playNotes(notes: List<Double>, noteMs: Int, volume: Float) {
        try {
            val gapMs = 90
            val totalSamples = SAMPLE_RATE * (notes.size * noteMs + (notes.size - 1) * gapMs) / 1000
            val buffer = ShortArray(totalSamples)
            var offset = 0
            for ((index, freq) in notes.withIndex()) {
                val n = SAMPLE_RATE * noteMs / 1000
                for (i in 0 until n) {
                    val t = i.toDouble() / SAMPLE_RATE
                    val attack = (i.toDouble() / (SAMPLE_RATE * 0.012)).coerceAtMost(1.0)
                    val decay = exp(-3.2 * i.toDouble() / n)
                    val env = attack * decay * 0.9 * volume
                    val sample = sin(2 * PI * freq * t) + 0.28 * sin(2 * PI * freq * 2 * t)
                    buffer[offset + i] = (sample / 1.28 * env * Short.MAX_VALUE).toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                offset += n
                if (index < notes.lastIndex) offset += SAMPLE_RATE * gapMs / 1000
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setBufferSizeInBytes(buffer.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            try { track.setVolume(volume) } catch (_: Exception) {}
            track.write(buffer, 0, buffer.size)
            track.play()
            Thread.sleep((buffer.size * 1000L / SAMPLE_RATE) + 120)
            track.release()
        } catch (_: Exception) {
            // Sem áudio disponível: alerta visual mantém-se; nunca rebentar polling.
        }
    }
}
