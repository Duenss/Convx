package com.music.innertube

import com.music.innertube.models.response.PlayerResponse
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.parseQueryString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal actual fun createInnertubeHttpClientEngine(settings: InnertubeNetworkSettings): HttpClientEngine = CIO.create()

/**
 * Convx Desktop: motor JS externo para el player de YouTube (firma `s` y parámetro `n`).
 * El host de escritorio registra uno (yt-dlp/ejs corriendo en el V8 de Edge/Chrome); si no hay
 * o falla, se usa NewPipe como en Android.
 */
interface DesktopPlayerJsSolver {
    /** signatureTimestamp del mismo player que usa [solve]; deben coincidir. */
    suspend fun signatureTimestamp(): Int?

    /** Resuelve desafíos; devuelve desafío→respuesta solo para los que salieron bien. */
    suspend fun solve(signatures: List<String>, nParams: List<String>): DesktopPlayerJsSolution
}

data class DesktopPlayerJsSolution(
    val signatures: Map<String, String>,
    val nParams: Map<String, String>,
)

object DesktopPlayerJs {
    @Volatile
    var solver: DesktopPlayerJsSolver? = null
}

internal actual object PlatformStreamResolver {
    actual suspend fun signatureTimestamp(videoId: String): Result<Int> = withContext(Dispatchers.IO) {
        DesktopPlayerJs.solver?.let { solver ->
            solverCall { solver.signatureTimestamp() }?.let { return@withContext Result.success(it) }
        }
        NewPipeExtractor.getSignatureTimestamp(videoId)
    }

    actual suspend fun streamUrl(format: PlayerResponse.StreamingData.Format, videoId: String): String? =
        withContext(Dispatchers.IO) {
            DesktopPlayerJs.solver?.let { solver -> solverCall { solveFormat(solver, format) } }
                ?: NewPipeExtractor.getStreamUrl(format, videoId)
        }

    actual suspend fun newPipePlayer(videoId: String): List<Pair<Int, String>> = withContext(Dispatchers.IO) {
        NewPipeExtractor.newPipePlayer(videoId)
    }

    private suspend fun solveFormat(solver: DesktopPlayerJsSolver, format: PlayerResponse.StreamingData.Format): String? {
        val cipher = format.signatureCipher?.takeIf(String::isNotBlank) ?: format.cipher?.takeIf(String::isNotBlank)
        val cipherParams = cipher?.let(::parseQueryString)
        val baseUrl = cipherParams?.get("url") ?: format.url ?: return null
        val signature = cipherParams?.get("s")
        val nParam = Url(baseUrl).parameters["n"]
        if (cipher != null && signature == null) return null
        val solution = solver.solve(listOfNotNull(signature), listOfNotNull(nParam))
        val builder = URLBuilder(baseUrl)
        if (signature != null) {
            builder.parameters[cipherParams["sp"] ?: "signature"] = solution.signatures[signature] ?: return null
        }
        if (nParam != null) {
            builder.parameters["n"] = solution.nParams[nParam] ?: return null
        }
        return builder.buildString()
    }

    private inline fun <T> solverCall(block: () -> T?): T? = try {
        block()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }
}
