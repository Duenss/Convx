package spike

import com.convx.music.playback.PlaybackRequestTrack
import com.music.innertube.InnertubeAudioStreamResolver
import com.music.innertube.SearchFilter
import com.music.innertube.YouTube
import com.music.innertube.models.SongItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import kotlin.system.exitProcess

/**
 * Spike 01 (riesgo n.º 1 del plan): ¿suena YouTube Music en Windows con el código de Convx?
 * 1) busca con el InnerTube de Convx, 2) resuelve el stream con InnertubeAudioStreamResolver
 * (NewPipe en desktopMain), 3) lo reproduce con libVLC (vlcj), 4) prueba un seek.
 */
fun main(args: Array<String>) {
    runBlocking { spike01(args) }
}

private suspend fun spike01(args: Array<String>) {
    println("== Spike 01: ¿suena YouTube Music en Windows? ==")
    val vlcFound = NativeDiscovery().discover()
    println("libVLC encontrado: $vlcFound (jna.library.path=${System.getProperty("jna.library.path")})")
    if (!vlcFound) exitProcess(2)

    val query = args.firstOrNull() ?: "Gian Marco Te mueves tu"
    val t0 = System.currentTimeMillis()
    val song = YouTube.search(query, SearchFilter.FILTER_SONG).getOrThrow()
        .items.filterIsInstance<SongItem>().firstOrNull()
        ?: error("La búsqueda '$query' no devolvió canciones")
    println("Encontrado en ${System.currentTimeMillis() - t0} ms: ${song.title} - ${song.artists.joinToString { it.name }} (${song.id})")

    val t1 = System.currentTimeMillis()
    val stream = InnertubeAudioStreamResolver(YouTube).resolve(
        PlaybackRequestTrack(
            providerId = "youtube_music",
            id = song.id,
            title = song.title,
            artists = song.artists.map { it.name },
            durationMs = song.duration?.times(1000L),
        ),
    ).getOrElse {
        println("FALLO al resolver el stream: ${it::class.simpleName}: ${it.message}")
        exitProcess(3)
    }
    println("Stream resuelto en ${System.currentTimeMillis() - t1} ms: ${stream.mimeType}, ${stream.bitrate / 1000} kbps, duración ${stream.durationMs} ms")
    println("Host del stream: ${stream.url.substringAfter("://").substringBefore("/")}")

    val factory = MediaPlayerFactory("--no-video", "--quiet", "--intf=dummy")
    val player = factory.mediaPlayers().newMediaPlayer()
    player.audio().setVolume(55)
    val started = player.media().play(stream.url)
    println("play() aceptado: $started")
    var lastPos = -1L
    var advancing = 0
    repeat(12) {
        delay(1_000)
        val pos = player.status().time()
        if (pos > lastPos && lastPos >= 0) advancing++
        lastPos = pos
        println("posición ${pos} ms | sonando=${player.status().isPlaying} | largo=${player.status().length()} ms")
    }
    player.controls().setTime(60_000)
    delay(4_000)
    val afterSeek = player.status().time()
    println("tras seek a 60000 ms: $afterSeek ms")
    player.controls().stop()
    player.release()
    factory.release()

    val ok = advancing >= 8 && afterSeek in 58_000..70_000
    println(if (ok) "VEREDICTO: VALIDADO (avanzó $advancing/11 segundos, seek ok)" else "VEREDICTO: REVISAR (avanzó $advancing/11, seek=$afterSeek)")
    exitProcess(if (ok) 0 else 1)
}
