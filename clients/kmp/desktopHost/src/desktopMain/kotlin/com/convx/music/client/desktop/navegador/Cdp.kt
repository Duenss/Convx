package com.convx.music.client.desktop.navegador

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cliente mínimo del Chrome DevTools Protocol sobre el WebSocket del JDK (sin dependencias extra).
 * Las respuestas se enrutan por `id`; los eventos van, en orden, a los oyentes de [escuchar].
 */
internal class CdpConexion private constructor() : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val siguienteId = AtomicInteger(0)
    private val pendientes = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    private val eventos = Channel<JsonObject>(Channel.UNLIMITED)
    private val oyentes = CopyOnWriteArrayList<suspend (String, JsonObject, String?) -> Unit>()
    private lateinit var socket: WebSocket

    @Volatile
    var cerrada = false
        private set

    init {
        scope.launch {
            for (evento in eventos) {
                val metodo = evento["method"]?.jsonPrimitive?.content ?: continue
                val params = evento["params"]?.jsonObject ?: JsonObject(emptyMap())
                val sesion = evento["sessionId"]?.jsonPrimitive?.content
                for (oyente in oyentes) runCatching { oyente(metodo, params, sesion) }
            }
        }
    }

    /** Registra un oyente de eventos (método, params, sessionId); devuelve la función para quitarlo. */
    fun escuchar(oyente: suspend (String, JsonObject, String?) -> Unit): () -> Unit {
        oyentes += oyente
        return { oyentes -= oyente }
    }

    /** Llama un método CDP y devuelve su `result` (lanza si CDP responde con `error`). */
    suspend fun llamar(
        metodo: String,
        params: JsonObject = JsonObject(emptyMap()),
        sesion: String? = null,
        timeoutMs: Long = 30_000,
    ): JsonObject {
        check(!cerrada) { "La conexión con el navegador está cerrada." }
        val id = siguienteId.incrementAndGet()
        val respuesta = CompletableDeferred<JsonObject>()
        pendientes[id] = respuesta
        val mensaje = buildJsonObject {
            put("id", id)
            put("method", metodo)
            put("params", params)
            if (sesion != null) put("sessionId", sesion)
        }
        try {
            socket.sendText(mensaje.toString(), true).await()
            val json = withTimeout(timeoutMs) { respuesta.await() }
            json["error"]?.let { error("CDP $metodo: ${it.jsonObject["message"]?.jsonPrimitive?.content ?: it}") }
            return json["result"]?.jsonObject ?: JsonObject(emptyMap())
        } finally {
            pendientes.remove(id)
        }
    }

    /** Evalúa JavaScript en la página de [sesion], esperando promesas; devuelve el valor como texto. */
    suspend fun evaluar(sesion: String, expresion: String, timeoutMs: Long = 60_000): String? {
        val resultado = llamar(
            "Runtime.evaluate",
            buildJsonObject {
                put("expression", expresion)
                put("awaitPromise", true)
                put("returnByValue", true)
            },
            sesion,
            timeoutMs,
        )
        resultado["exceptionDetails"]?.jsonObject?.let { detalles ->
            val texto = detalles["exception"]?.jsonObject?.get("description")?.jsonPrimitive?.content
                ?: detalles["text"]?.jsonPrimitive?.content
            error("JavaScript: ${texto?.take(400)}")
        }
        val valor: JsonElement? = resultado["result"]?.jsonObject?.get("value")
        return (valor as? JsonPrimitive)?.content ?: valor?.toString()
    }

    override fun close() {
        if (cerrada) return
        cerrada = true
        runCatching { socket.sendClose(WebSocket.NORMAL_CLOSURE, "adios") }
        val motivo = IllegalStateException("Conexión con el navegador cerrada.")
        pendientes.values.forEach { it.completeExceptionally(motivo) }
        eventos.close()
        scope.cancel()
    }

    private inner class Oyente : WebSocket.Listener {
        private val buffer = StringBuilder()

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            buffer.append(data)
            if (last) {
                val texto = buffer.toString()
                buffer.setLength(0)
                runCatching { Json.parseToJsonElement(texto).jsonObject }.getOrNull()?.let { json ->
                    val id = json["id"]?.jsonPrimitive?.int
                    if (id != null) pendientes[id]?.complete(json) else eventos.trySend(json)
                }
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            close()
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            close()
        }
    }

    companion object {
        private val http: HttpClient = HttpClient.newHttpClient()

        suspend fun conectar(urlWebSocket: String): CdpConexion {
            val conexion = CdpConexion()
            conexion.socket = http.newWebSocketBuilder()
                .buildAsync(URI.create(urlWebSocket), conexion.Oyente())
                .await()
            return conexion
        }
    }
}
