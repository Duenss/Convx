package com.convx.music.client.desktop.herramientas

import com.convx.music.client.desktop.DesktopWebPoTokenProvider
import com.convx.music.client.desktop.EjsPlayerJsSolver
import com.convx.music.client.desktop.navegador.NavegadorCromium
import com.convx.music.playback.PlaybackRequestTrack
import com.music.innertube.DesktopPlayerJs
import com.music.innertube.InnertubeAudioStreamResolver
import com.music.innertube.InnertubeWebPoTokens
import com.music.innertube.YouTubeRepository
import com.music.innertube.models.YouTubeClient
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.parseQueryString
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess

/**
 * Diagnóstico de streams: para cada video y cada cliente, pide el player, descifra firma y `n` con
 * ejs, agrega el PoToken de streaming si el cliente es web, y prueba la URL con el probe de Convx
 * (que lee más allá de la ventana inicial de 1 MB, donde YouTube corta las URLs sin autorización).
 *
 * Uso: gradlew.bat -p clients/kmp :desktopHost:diagStream -Pids=4LQxNPHnqRY,A2aYszrp5ug [-Pvisible]
 */
fun main(args: Array<String>) {
    val visible = args.contains("--visible")
    val ids = args.filterNot { it.startsWith("--") }.flatMap { it.split(',') }.map(String::trim).filter(String::isNotEmpty)
        .ifEmpty { listOf("4LQxNPHnqRY", "A2aYszrp5ug") }
    runBlocking {
        val navegador = NavegadorCromium(
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "convx-diag-navegador"),
            forzarVisible = visible,
        )
        val poToken = DesktopWebPoTokenProvider(navegador)
        val solver = EjsPlayerJsSolver(navegador)
        DesktopPlayerJs.solver = solver

        var t = System.currentTimeMillis()
        poToken.precalentar()
        println("BotGuard listo en ${System.currentTimeMillis() - t} ms (navegador ${if (visible) "VISIBLE" else "invisible"})")
        t = System.currentTimeMillis()
        val sts = solver.signatureTimestamp()
        println("ejs listo: signatureTimestamp=$sts (${System.currentTimeMillis() - t} ms)")

        val repo = YouTubeRepository()
        val visitorData = repo.refreshVisitorData().getOrNull()

        for (id in ids) {
            println("\n=== $id ===")
            val tokens = visitorData?.let { poToken.generate(id, it) }
            for ((nombre, cliente) in listOf(
                "WEB_REMIX+pot" to YouTubeClient.WEB_REMIX,
                "TVHTML5_SIMPLY_EMBEDDED" to YouTubeClient.TVHTML5_SIMPLY_EMBEDDED_PLAYER,
                "TVHTML5" to YouTubeClient.TVHTML5,
                "WEB_CREATOR" to YouTubeClient.WEB_CREATOR,
                "VISIONOS" to YouTubeClient.VISIONOS,
                "IOS" to YouTubeClient.IOS,
            )) {
                println("  ${nombre.padEnd(24)} ${probarCliente(repo, id, cliente, sts, tokens.takeIf { cliente.useWebPoTokens })}")
            }
            t = System.currentTimeMillis()
            val track = PlaybackRequestTrack(providerId = "youtube_music", id = id, title = "", artists = emptyList())
            val resuelto = InnertubeAudioStreamResolver(repo, poToken).resolve(track)
            println(
                "  RESOLVER DE CONVX: " + resuelto.fold(
                    onSuccess = {
                        val c = Regex("[?&]c=([A-Z_0-9]+)").find(it.url)?.groupValues?.get(1)
                        "OK cliente=$c ${it.mimeType} ${it.bitrate / 1000} kbps (${System.currentTimeMillis() - t} ms)"
                    },
                    onFailure = { "FALLA: ${it.message} (${System.currentTimeMillis() - t} ms)" },
                ),
            )
        }
        poToken.close()
    }
    exitProcess(0)
}

private suspend fun probarCliente(
    repo: YouTubeRepository,
    id: String,
    cliente: YouTubeClient,
    sts: Int?,
    tokens: InnertubeWebPoTokens?,
): String {
    val player = repo.player(
        videoId = id,
        client = cliente,
        signatureTimestamp = sts.takeIf { cliente.useSignatureTimestamp },
        poToken = tokens?.playerRequest,
    ).getOrElse { return "ERROR ${it.message?.take(80)}" }
    val estado = player.playabilityStatus.status
    if (estado != "OK") return "$estado ${player.playabilityStatus.reason.orEmpty().take(50)}"
    val audio = player.streamingData?.let { (it.adaptiveFormats + it.formats.orEmpty()).filter { f -> f.isAudio } }.orEmpty()
    val formato = audio.filter { it.mimeType.startsWith("audio/mp4") }.maxByOrNull { it.bitrate } ?: audio.firstOrNull()
        ?: return "OK pero sin formatos de audio"
    val cifra = formato.signatureCipher?.let(::parseQueryString)
    val base = cifra?.get("url") ?: formato.url ?: return "OK sin URL"
    val s = cifra?.get("s")
    val n = Url(base).parameters["n"]
    val solucion = DesktopPlayerJs.solver!!.solve(listOfNotNull(s), listOfNotNull(n))
    val url = URLBuilder(base).apply {
        if (s != null) parameters[cifra["sp"] ?: "signature"] = solucion.signatures[s] ?: return "firma sin resolver"
        if (n != null) parameters["n"] = solucion.nParams[n] ?: return "n sin resolver"
        tokens?.streamingData?.let { parameters["pot"] = it }
    }.buildString()
    val extra = if (tokens != null) {
        val conVideo = URLBuilder(url).apply { parameters["pot"] = tokens.playerRequest }.buildString()
        " | pot ligado al videoId → ${repo.probeAudioStream(conVideo, formato.contentLength)}"
    } else ""
    return "OK itag=${formato.itag} cifrada=${s != null} n=${n != null} → probe ${repo.probeAudioStream(url, formato.contentLength)}$extra"
}
