package com.convx.music.client.desktop

import com.convx.music.client.desktop.navegador.CdpConexion
import com.convx.music.client.desktop.navegador.NavegadorCromium
import com.music.innertube.InnertubeWebPoTokenProvider
import com.music.innertube.InnertubeWebPoTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

/**
 * PoToken de BotGuard para escritorio: port de `AndroidWebPoTokenProvider` (Convx) que usa un
 * Chromium invisible por DevTools en vez del WebView de Android. Mismo `po_token.html` de Convx,
 * mismas llamadas Create/GenerateIT, mismo minter. Sin esto YouTube responde "confirma que no eres
 * un bot" a casi todos los clientes y las URLs de iOS dan 403.
 */
internal class DesktopWebPoTokenProvider(
    private val navegador: NavegadorCromium,
) : InnertubeWebPoTokenProvider, AutoCloseable {
    private val mutex = Mutex()
    private var sesion: SesionBotGuard? = null

    override suspend fun generate(videoId: String, visitorData: String): InnertubeWebPoTokens? {
        if (videoId.isBlank() || visitorData.isBlank()) return null
        return mutex.withLock {
            try {
                val activa = sesionActiva()
                // YouTube (dic. 2026) liga también el pot de streaming (GVS) al videoId: el ligado al
                // visitorData (lo que hace Android) da 403 pasado el primer MB. Verificado con diagStream.
                val tokenVideo = activa.generarToken(videoId)
                InnertubeWebPoTokens(playerRequest = tokenVideo, streamingData = tokenVideo)
            } catch (cancelacion: CancellationException) {
                throw cancelacion
            } catch (error: Exception) {
                System.err.println("[Convx] BotGuard falló: ${error.message}")
                sesion?.cerrar()
                sesion = null
                null
            }
        }
    }

    /** Arranca el navegador invisible y el minter antes del primer play (ahorra 3-6 s). */
    suspend fun precalentar() {
        runCatching { mutex.withLock { sesionActiva() } }
            .onFailure { if (it is CancellationException) throw it else System.err.println("[Convx] Precalentado de BotGuard falló: ${it.message}") }
    }

    private suspend fun sesionActiva(): SesionBotGuard {
        sesion?.takeIf { it.viva && !it.vencida }?.let { return it }
        sesion?.cerrar()
        return SesionBotGuard(navegador).also {
            sesion = it
            it.inicializar()
        }
    }

    override fun close() {
        sesion?.cerrar()
        sesion = null
        navegador.cerrar()
    }
}

private class SesionBotGuard(private val navegador: NavegadorCromium) {
    private var conexion: CdpConexion? = null
    private var sesionCdp: String? = null
    private var objetivo: String? = null
    private var quitarOyente: (() -> Unit)? = null
    private var userAgent: String = USER_AGENT_RESPALDO
    private var expiraEn = Long.MAX_VALUE

    val vencida: Boolean get() = System.currentTimeMillis() >= expiraEn
    val viva: Boolean get() = conexion?.cerrada == false

    suspend fun inicializar() {
        val html = checkNotNull(javaClass.getResourceAsStream("/po_token.html")) { "Falta po_token.html" }
            .use { it.readBytes() }
        val cdp = navegador.abrir(visible = false)
        conexion = cdp
        // El modo headless se delata en el user-agent ("HeadlessChrome"): se usa el de un Chrome normal.
        userAgent = cdp.llamar("Browser.getVersion")["userAgent"]?.jsonPrimitive?.content
            ?.replace("HeadlessChrome", "Chrome") ?: USER_AGENT_RESPALDO
        val target = cdp.llamar("Target.createTarget", buildJsonObject { put("url", "about:blank") })["targetId"]!!
            .jsonPrimitive.content
        objetivo = target
        val sesion = cdp.llamar(
            "Target.attachToTarget",
            buildJsonObject {
                put("targetId", target)
                put("flatten", true)
            },
        )["sessionId"]!!.jsonPrimitive.content
        sesionCdp = sesion

        val cargada = CompletableDeferred<Unit>()
        quitarOyente = cdp.escuchar { metodo, params, origen ->
            if (origen != sesion) return@escuchar
            when (metodo) {
                // Igual que el WebView de Android (blockNetworkLoads): solo existe nuestra página.
                "Fetch.requestPaused" -> {
                    val requestId = params["requestId"]!!.jsonPrimitive.content
                    val url = params["request"]!!.jsonObject["url"]!!.jsonPrimitive.content
                    if (url.startsWith(PAGINA)) {
                        cdp.llamar(
                            "Fetch.fulfillRequest",
                            buildJsonObject {
                                put("requestId", requestId)
                                put("responseCode", 200)
                                putJsonArray("responseHeaders") {
                                    addJsonObject {
                                        put("name", "Content-Type")
                                        put("value", "text/html; charset=utf-8")
                                    }
                                }
                                put("body", Base64.getEncoder().encodeToString(html))
                            },
                            sesion,
                        )
                    } else {
                        cdp.llamar(
                            "Fetch.failRequest",
                            buildJsonObject {
                                put("requestId", requestId)
                                put("errorReason", "BlockedByClient")
                            },
                            sesion,
                        )
                    }
                }
                "Page.loadEventFired" -> cargada.complete(Unit)
            }
        }
        cdp.llamar(
            "Fetch.enable",
            buildJsonObject { putJsonArray("patterns") { addJsonObject { put("urlPattern", "*") } } },
            sesion,
        )
        cdp.llamar("Page.enable", sesion = sesion)
        cdp.llamar("Emulation.setUserAgentOverride", buildJsonObject { put("userAgent", userAgent) }, sesion)
        cdp.llamar("Page.navigate", buildJsonObject { put("url", PAGINA) }, sesion)
        withTimeout(20_000) { cargada.await() }

        val reto = pedirBotGuard(CREATE_URL, "[ \"$REQUEST_KEY\" ]")
        val datos = datosDelReto(reto)
        val respuesta = cdp.evaluar(
            sesion,
            """(function() {
                window.data = $datos;
                return runBotGuard(window.data).then(function(r) {
                    window.webPoSignalOutput = r.webPoSignalOutput;
                    return r.botguardResponse;
                });
            })()""",
        ) ?: error("BotGuard no devolvió respuesta")
        val integridad = pedirBotGuard(GENERATE_IT_URL, "[ \"$REQUEST_KEY\", ${JsonPrimitive(respuesta)} ]")
        val (token, vidaSegundos) = tokenDeIntegridad(integridad)
        expiraEn = System.currentTimeMillis() +
            (vidaSegundos - MARGEN_VENCIMIENTO_S).coerceAtLeast(VIDA_MINIMA_S) * 1_000L
        cdp.evaluar(
            sesion,
            """(function() {
                window.integrityToken = $token;
                return createPoTokenMinter(window.webPoSignalOutput, window.integrityToken).then(function() { return 'ok'; });
            })()""",
        )
    }

    suspend fun generarToken(identificador: String): String {
        val cdp = checkNotNull(conexion) { "Sesión de BotGuard cerrada" }
        val bytes = identificador.encodeToByteArray().joinToString(",") { (it.toInt() and 0xff).toString() }
        val texto = cdp.evaluar(
            checkNotNull(sesionCdp),
            "obtainPoToken(new Uint8Array([$bytes])).then(function(t) { return Array.from(t).join(','); })",
            timeoutMs = 30_000,
        ) ?: error("obtainPoToken no devolvió nada")
        val crudo = texto.split(',').map { valor ->
            valor.trim().toInt().also { require(it in 0..255) }.toByte()
        }.toByteArray()
        return Base64.getUrlEncoder().encodeToString(crudo)
    }

    fun cerrar() {
        quitarOyente?.invoke()
        quitarOyente = null
        val cdp = conexion
        val target = objetivo
        if (cdp != null && target != null && !cdp.cerrada) {
            kotlinx.coroutines.runBlocking {
                runCatching { cdp.llamar("Target.closeTarget", buildJsonObject { put("targetId", target) }, timeoutMs = 3_000) }
            }
        }
        conexion = null
        sesionCdp = null
        objetivo = null
    }

    private suspend fun pedirBotGuard(url: String, cuerpo: String): String = withContext(Dispatchers.IO) {
        val solicitud = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("User-Agent", userAgent)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json+protobuf")
            .header("x-goog-api-key", GOOGLE_API_KEY)
            .header("x-user-agent", "grpc-web-javascript/0.1")
            .POST(HttpRequest.BodyPublishers.ofString(cuerpo))
            .build()
        val respuesta = HTTP.send(solicitud, HttpResponse.BodyHandlers.ofString())
        check(respuesta.statusCode() == 200) { "BotGuard respondió HTTP ${respuesta.statusCode()}" }
        respuesta.body()
    }

    private fun datosDelReto(crudo: String): String {
        val mezclado = Json.parseToJsonElement(crudo).jsonArray
        val reto = if (mezclado.size > 1 && (mezclado[1] as? JsonPrimitive)?.isString == true) {
            Json.parseToJsonElement(desmezclar(mezclado[1].jsonPrimitive.content)).jsonArray
        } else {
            mezclado[0].jsonArray
        }
        val scriptSeguro = (reto[1] as? JsonArray)?.firstOrNull { (it as? JsonPrimitive)?.isString == true } ?: JsonNull
        val urlConfiable = (reto[2] as? JsonArray)?.firstOrNull { (it as? JsonPrimitive)?.isString == true } ?: JsonNull
        return JsonObject(
            mapOf(
                "messageId" to reto[0],
                "interpreterJavascript" to JsonObject(
                    mapOf(
                        "privateDoNotAccessOrElseSafeScriptWrappedValue" to scriptSeguro,
                        "privateDoNotAccessOrElseTrustedResourceUrlWrappedValue" to urlConfiable,
                    ),
                ),
                "interpreterHash" to reto[3],
                "program" to reto[4],
                "globalName" to reto[5],
                "clientExperimentsStateBlob" to reto[7],
            ),
        ).toString()
    }

    private fun tokenDeIntegridad(crudo: String): Pair<String, Long> {
        val campos = Json.parseToJsonElement(crudo).jsonArray
        val bytes = base64Flexible(campos[0].jsonPrimitive.content)
        val js = "new Uint8Array([" + bytes.joinToString(",") { (it.toInt() and 0xff).toString() } + "])"
        return js to campos[1].jsonPrimitive.long
    }

    private fun desmezclar(valor: String): String =
        base64Flexible(valor).map { (it + 97).toByte() }.toByteArray().decodeToString()

    private fun base64Flexible(valor: String): ByteArray =
        Base64.getMimeDecoder().decode(valor.replace('-', '+').replace('_', '/').replace('.', '='))

    private companion object {
        const val PAGINA = "https://www.youtube.com/convx-potoken"
        const val MARGEN_VENCIMIENTO_S = 10 * 60L
        const val VIDA_MINIMA_S = 60L
        const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
        const val USER_AGENT_RESPALDO =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3"
        const val CREATE_URL = "https://www.youtube.com/api/jnn/v1/Create"
        const val GENERATE_IT_URL = "https://www.youtube.com/api/jnn/v1/GenerateIT"
        val HTTP: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    }
}
