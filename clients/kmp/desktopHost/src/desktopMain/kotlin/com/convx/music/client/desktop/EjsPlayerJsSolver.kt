package com.convx.music.client.desktop

import com.convx.music.client.desktop.navegador.CdpConexion
import com.convx.music.client.desktop.navegador.NavegadorCromium
import com.music.innertube.DesktopPlayerJsSolution
import com.music.innertube.DesktopPlayerJsSolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * Descifra la firma (`s`) y el parámetro `n` de las URLs de YouTube con yt-dlp/ejs 0.9.0 en el V8 del
 * navegador invisible. NewPipe 0.25-0.27 ya no puede con el player actual ("Could not parse
 * deobfuscation function"); ejs analiza el player con un parser real (meriyah) en vez de regex.
 *
 * Todo corre dentro de un Web Worker: igual que en Deno/QuickJS no hay `document`, así el código del
 * player no toca la página, y los solvers se compilan una sola vez por versión del player.
 * El player preprocesado se guarda en %APPDATA%\Convx\ejs para no repetir el análisis en cada arranque.
 */
internal class EjsPlayerJsSolver(
    private val navegador: NavegadorCromium,
    private val cache: Path = ConvxDirs.data.resolve("ejs"),
    private val variante: String = "tv",
) : DesktopPlayerJsSolver {
    private val mutex = Mutex()
    private var conexion: CdpConexion? = null
    private var sesion: String? = null
    private var objetivo: String? = null
    private var playerId: String? = null
    private var sts: Int? = null
    private var comprobadoEn = 0L
    private val resueltos = LinkedHashMap<String, String>(256, 0.75f, true)

    override suspend fun signatureTimestamp(): Int? = mutex.withLock {
        asegurarPlayer()
        sts
    }

    override suspend fun solve(signatures: List<String>, nParams: List<String>): DesktopPlayerJsSolution = mutex.withLock {
        asegurarPlayer()
        val pendientesSig = signatures.filter { "s:$it" !in resueltos }.distinct()
        val pendientesN = nParams.filter { "n:$it" !in resueltos }.distinct()
        if (pendientesSig.isNotEmpty() || pendientesN.isNotEmpty()) {
            val pedido = buildJsonObject {
                put("sig", JsonArray(pendientesSig.map { JsonPrimitive(it) }))
                put("n", JsonArray(pendientesN.map { JsonPrimitive(it) }))
            }
            val salida = Json.parseToJsonElement(llamarWorker("solve", pedido.toString())).jsonObject
            for ((tipo, clave) in listOf("s" to "sig", "n" to "n")) {
                salida[clave]?.jsonObject?.forEach { (desafio, valor) ->
                    (valor as? JsonPrimitive)?.content?.let { resueltos["$tipo:$desafio"] = it }
                }
            }
            salida["errores"]?.toString()?.takeIf { it != "[]" }?.let { System.err.println("[Convx] ejs: ${it.take(300)}") }
            while (resueltos.size > 400) resueltos.remove(resueltos.keys.first())
        }
        DesktopPlayerJsSolution(
            signatures = signatures.mapNotNull { s -> resueltos["s:$s"]?.let { s to it } }.toMap(),
            nParams = nParams.mapNotNull { n -> resueltos["n:$n"]?.let { n to it } }.toMap(),
        )
    }

    /** Arranca el worker antes del primer play. */
    suspend fun precalentar() {
        runCatching { mutex.withLock { asegurarPlayer() } }
            .onFailure { System.err.println("[Convx] Precalentado de ejs falló: ${it.message}") }
    }

    /** Diagnóstico: ¿el worker sigue vivo y con solvers? */
    suspend fun estado(): String = mutex.withLock {
        runCatching { llamarWorker("estado", "null") }.getOrElse { "error: ${it.message}" }
    }

    /** Carga el player (o lo recarga si cambió de versión; se revisa cada 6 h o si el worker murió). */
    private suspend fun asegurarPlayer() {
        val vivo = conexion?.cerrada == false && sesion != null &&
            runCatching { evaluar("String(typeof window.__convxLlamar === 'function')") == "true" }.getOrDefault(false)
        if (vivo && System.currentTimeMillis() - comprobadoEn < RECHEQUEO_MS) return
        val idActual = withContext(Dispatchers.IO) { idDelPlayer() }
        if (vivo && idActual == playerId) {
            comprobadoEn = System.currentTimeMillis()
            return
        }
        cerrarPestana()
        val cdp = navegador.abrir(visible = false)
        val target = cdp.llamar("Target.createTarget", buildJsonObject { put("url", "about:blank") })["targetId"]!!
            .jsonPrimitive.content
        val nuevaSesion = cdp.llamar(
            "Target.attachToTarget",
            buildJsonObject {
                put("targetId", target)
                put("flatten", true)
            },
        )["sessionId"]!!.jsonPrimitive.content
        conexion = cdp
        objetivo = target
        sesion = nuevaSesion
        crearWorker()

        val archivo = cache.resolve("$idActual-$variante.prep.js")
        val stsArchivo = cache.resolve("$idActual-$variante.sts")
        val previo = withContext(Dispatchers.IO) { if (Files.isRegularFile(archivo)) Files.readString(archivo) else null }
        val stsPrevio = withContext(Dispatchers.IO) {
            stsArchivo.takeIf(Files::isRegularFile)?.let { Files.readString(it).trim().toIntOrNull() }
        }
        if (previo != null && stsPrevio != null) {
            llamarWorker("load", JsonPrimitive(previo).toString())
            sts = stsPrevio
        } else {
            val codigo = withContext(Dispatchers.IO) { descargar(urlDelPlayer(idActual)) }
            sts = STS.find(codigo)?.groupValues?.get(1)?.toInt() ?: error("No encontré signatureTimestamp en el player $idActual")
            val preprocesado = llamarWorker("preprocess", JsonPrimitive(codigo).toString())
            withContext(Dispatchers.IO) {
                Files.createDirectories(cache)
                // Solo se guarda la versión actual: borra players viejos.
                Files.list(cache).use { archivos -> archivos.filter { !it.fileName.toString().startsWith(idActual) }.forEach(Files::deleteIfExists) }
                Files.writeString(archivo, preprocesado)
                Files.writeString(stsArchivo, sts.toString())
            }
        }
        playerId = idActual
        comprobadoEn = System.currentTimeMillis()
        resueltos.clear()
    }

    /** Crea el worker (ejs + shim de require) y un pequeño puente de promesas en la página. */
    private suspend fun crearWorker() {
        val codigoWorker = buildString {
            append(recurso("/ejs/yt.solver.lib.min.js")).append('\n')
            append(
                """
                function require(name) {
                  const result = (lib?.lib ?? lib)[name];
                  if (!result) { throw `Missing library: ${'$'}{name}`; }
                  return result;
                }
                """.trimIndent(),
            ).append('\n')
            append(recurso("/ejs/yt.solver.core.js")).append('\n')
            append(
                """
                let solvers = null;
                function compilar(prep) { const r = {n: null, sig: null}; Function('_result', prep)(r); solvers = r; }
                onmessage = (e) => {
                  const {id, op, data} = e.data;
                  try {
                    let value = null;
                    if (op === 'preprocess') {
                      const out = jsc.default({type: 'player', player: data, output_preprocessed: true, requests: []});
                      if (out.type !== 'result') throw new Error(out.error);
                      compilar(out.preprocessed_player);
                      value = out.preprocessed_player;
                    } else if (op === 'load') {
                      compilar(data);
                      value = 'ok';
                    } else if (op === 'solve') {
                      const res = {sig: {}, n: {}, errores: []};
                      for (const tipo of ['sig', 'n']) {
                        for (const c of data[tipo]) {
                          try {
                            if (!solvers || !solvers[tipo]) throw new Error('sin solver ' + tipo);
                            res[tipo][c] = solvers[tipo](c);
                          } catch (err) { res.errores.push(tipo + ': ' + String(err)); }
                        }
                      }
                      value = JSON.stringify(res);
                    } else if (op === 'estado') {
                      value = 'solvers: sig=' + typeof (solvers && solvers.sig) + ' n=' + typeof (solvers && solvers.n);
                    }
                    postMessage({id, ok: true, value});
                  } catch (err) {
                    postMessage({id, ok: false, error: String(err && err.stack || err)});
                  }
                };
                """.trimIndent(),
            )
        }
        evaluar(
            """(function() {
                const url = URL.createObjectURL(new Blob([${JsonPrimitive(codigoWorker)}], {type: 'text/javascript'}));
                const worker = new Worker(url);
                const pendientes = {};
                let seq = 0;
                worker.onmessage = (e) => {
                  const p = pendientes[e.data.id];
                  delete pendientes[e.data.id];
                  if (p) { e.data.ok ? p.res(e.data.value) : p.rej(new Error(e.data.error)); }
                };
                worker.onerror = (e) => { for (const k in pendientes) { pendientes[k].rej(new Error('worker: ' + e.message)); delete pendientes[k]; } };
                window.__convxLlamar = (op, data) => new Promise((res, rej) => { const id = ++seq; pendientes[id] = {res, rej}; worker.postMessage({id, op, data}); });
                return 'ok';
            })()""",
        )
    }

    private suspend fun llamarWorker(op: String, datosJson: String): String =
        evaluar("window.__convxLlamar('$op', $datosJson)")

    private suspend fun evaluar(expresion: String): String =
        checkNotNull(conexion).evaluar(checkNotNull(sesion), expresion, timeoutMs = 120_000) ?: ""

    private suspend fun cerrarPestana() {
        val cdp = conexion
        val target = objetivo
        if (cdp != null && target != null && !cdp.cerrada) {
            runCatching { cdp.llamar("Target.closeTarget", buildJsonObject { put("targetId", target) }, timeoutMs = 3_000) }
        }
        conexion = null
        sesion = null
        objetivo = null
    }

    private fun idDelPlayer(): String {
        val api = descargar("https://www.youtube.com/iframe_api")
        return PLAYER_ID.find(api)?.groupValues?.get(1) ?: error("No encontré la versión del player en iframe_api")
    }

    private fun urlDelPlayer(id: String) = when (variante) {
        "main" -> "https://www.youtube.com/s/player/$id/player_ias.vflset/en_US/base.js"
        "tce" -> "https://www.youtube.com/s/player/$id/player_ias_tce.vflset/en_US/base.js"
        else -> "https://www.youtube.com/s/player/$id/tv-player-ias.vflset/tv-player-ias.js"
    }

    private fun descargar(url: String): String {
        val respuesta = HTTP.send(
            HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", USER_AGENT)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        check(respuesta.statusCode() == 200) { "HTTP ${respuesta.statusCode()} al bajar $url" }
        return respuesta.body()
    }

    private fun recurso(ruta: String): String =
        checkNotNull(javaClass.getResourceAsStream(ruta)) { "Falta el recurso $ruta" }.use { it.readBytes().decodeToString() }

    private companion object {
        const val RECHEQUEO_MS = 6 * 60 * 60 * 1000L
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val PLAYER_ID = Regex("""player\\?/([0-9a-fA-F]{8})\\?/""")
        val STS = Regex("""(?:signatureTimestamp|sts)\s*:\s*(\d{5})""")
        val HTTP: HttpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build()
    }
}
