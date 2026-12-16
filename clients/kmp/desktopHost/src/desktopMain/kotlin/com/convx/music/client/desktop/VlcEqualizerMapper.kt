package com.convx.music.client.desktop

import com.convx.music.playback.EqualizerBand
import com.convx.music.playback.EqualizerFilterType
import com.convx.music.playback.EqualizerProfile
import uk.co.caprica.vlcj.player.base.Equalizer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * El ecualizador de Convx es paramétrico (hasta 20 biquads RBJ: PK/LSC/HSC/LPQ/HPQ).
 * libVLC solo tiene 10 bandas fijas, así que se evalúa la respuesta en frecuencia del perfil
 * completo en el centro de cada banda de VLC y se usa ese valor en dB (VLC acepta ±20 dB).
 */
internal object VlcEqualizerMapper {
    private const val SAMPLE_RATE = 48_000.0
    private const val VLC_LIMIT_DB = 20f

    fun apply(equalizer: Equalizer, bandFrequencies: List<Float>, profile: EqualizerProfile) {
        equalizer.setPreamp(profile.preamp.toFloat().coerceIn(-VLC_LIMIT_DB, VLC_LIMIT_DB))
        bandFrequencies.forEachIndexed { index, frequency ->
            equalizer.setAmp(index, responseDb(profile, frequency.toDouble()).toFloat().coerceIn(-VLC_LIMIT_DB, VLC_LIMIT_DB))
        }
    }

    /** Respuesta total (dB) del perfil en [atHz]: la cascada de biquads suma sus dB. */
    fun responseDb(profile: EqualizerProfile, atHz: Double): Double =
        profile.bands
            .filter { it.enabled && it.frequency > 0.0 && it.frequency < SAMPLE_RATE / 2.0 }
            .sumOf { bandResponseDb(it, atHz) }

    fun bandResponseDb(band: EqualizerBand, atHz: Double): Double {
        val c = coefficients(band)
        val w = 2.0 * PI * atHz / SAMPLE_RATE
        val numRe = c.b0 + c.b1 * cos(w) + c.b2 * cos(2.0 * w)
        val numIm = -(c.b1 * sin(w) + c.b2 * sin(2.0 * w))
        val denRe = c.a0 + c.a1 * cos(w) + c.a2 * cos(2.0 * w)
        val denIm = -(c.a1 * sin(w) + c.a2 * sin(2.0 * w))
        val magnitude = sqrt((numRe * numRe + numIm * numIm) / (denRe * denRe + denIm * denIm))
        return 20.0 * log10(magnitude.coerceAtLeast(1e-6))
    }

    private data class Coefficients(
        val b0: Double, val b1: Double, val b2: Double,
        val a0: Double, val a1: Double, val a2: Double,
    )

    private fun coefficients(band: EqualizerBand): Coefficients {
        val w0 = 2.0 * PI * band.frequency / SAMPLE_RATE
        val cosW = cos(w0)
        val alpha = sin(w0) / (2.0 * (band.q.takeIf { it > 0.0 } ?: 1.41))
        val a = 10.0.pow(band.gain / 40.0)
        val shelf = 2.0 * sqrt(a) * alpha
        return when (band.filterType) {
            EqualizerFilterType.PK -> Coefficients(
                1.0 + alpha * a, -2.0 * cosW, 1.0 - alpha * a,
                1.0 + alpha / a, -2.0 * cosW, 1.0 - alpha / a,
            )
            EqualizerFilterType.LSC -> Coefficients(
                a * ((a + 1) - (a - 1) * cosW + shelf), 2.0 * a * ((a - 1) - (a + 1) * cosW), a * ((a + 1) - (a - 1) * cosW - shelf),
                (a + 1) + (a - 1) * cosW + shelf, -2.0 * ((a - 1) + (a + 1) * cosW), (a + 1) + (a - 1) * cosW - shelf,
            )
            EqualizerFilterType.HSC -> Coefficients(
                a * ((a + 1) + (a - 1) * cosW + shelf), -2.0 * a * ((a - 1) + (a + 1) * cosW), a * ((a + 1) + (a - 1) * cosW - shelf),
                (a + 1) - (a - 1) * cosW + shelf, 2.0 * ((a - 1) - (a + 1) * cosW), (a + 1) - (a - 1) * cosW - shelf,
            )
            EqualizerFilterType.LPQ -> Coefficients(
                (1.0 - cosW) / 2.0, 1.0 - cosW, (1.0 - cosW) / 2.0,
                1.0 + alpha, -2.0 * cosW, 1.0 - alpha,
            )
            EqualizerFilterType.HPQ -> Coefficients(
                (1.0 + cosW) / 2.0, -(1.0 + cosW), (1.0 + cosW) / 2.0,
                1.0 + alpha, -2.0 * cosW, 1.0 - alpha,
            )
        }
    }
}
