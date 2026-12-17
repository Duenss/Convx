package com.convx.music.client.desktop

import com.convx.music.client.desktop.navegador.NavegadorCromium
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Inicio de sesión con Google para escritorio: equivalente de `AndroidSignInDialog` (Convx).
 * Abre una ventana pequeña de Edge/Chrome con el perfil propio de Convx en la página de login de
 * Google → YouTube Music. Mientras el usuario escribe, solo se consultan cookies a nivel navegador
 * (la página no ve nada distinto a un navegador normal). Al llegar a music.youtube.com con sesión,
 * se leen cookie + VISITOR_DATA + DATASYNC_ID, se borran las cookies del perfil (igual que Android)
 * y se cierra la ventana. La sesión queda solo en Convx, cifrada con DPAPI.
 */
internal class InicioSesionGoogle(private val navegador: NavegadorCromium) {

    data class Sesion(val cookie: String, val visitorData: String, val dataSyncId: String?)

    /** Devuelve la sesión, o null si el usuario cerró la ventana o pasaron 10 minutos. */
    suspend fun iniciar(): Sesion? = try {
        val cdp = navegador.abrir(visible = true, urlInicial = LOGIN_URL)
        withTimeoutOrNull(TIEMPO_MAXIMO_MS) {
            while (true) {
                delay(1_000)
                if (cdp.cerrada) return@withTimeoutOrNull null
                val paginas = runCatching {
                    cdp.llamar("Target.getTargets")["targetInfos"]!!.jsonArray.map { it.jsonObject }
                        .filter { it["type"]?.jsonPrimitive?.content == "page" }
                }.getOrNull() ?: return@withTimeoutOrNull null
                if (paginas.isEmpty()) return@withTimeoutOrNull null // el usuario cerró la ventana
                val musica = paginas.firstOrNull {
                    it["url"]?.jsonPrimitive?.content.orEmpty().startsWith("https://music.youtube.com")
                } ?: continue
                val cookies = cdp.llamar("Storage.getCookies")["cookies"]!!.jsonArray.map { it.jsonObject }
                    .filter { cookie ->
                        val dominio = cookie["domain"]?.jsonPrimitive?.content.orEmpty().trimStart('.')
                        dominio == "youtube.com" || dominio == "music.youtube.com"
                    }
                val cabecera = cookies.joinToString("; ") {
                    "${it["name"]!!.jsonPrimitive.content}=${it["value"]!!.jsonPrimitive.content}"
                }
                if (cookies.none { it["name"]?.jsonPrimitive?.content in COOKIES_DE_SESION }) continue

                // Ya hay sesión: recién ahora se conecta a la página para leer ytcfg (como Android).
                val targetId = musica["targetId"]!!.jsonPrimitive.content
                val sesion = cdp.llamar(
                    "Target.attachToTarget",
                    buildJsonObject {
                        put("targetId", targetId)
                        put("flatten", true)
                    },
                )["sessionId"]!!.jsonPrimitive.content
                var visitor = ""
                var dataSyncId = ""
                repeat(50) {
                    if (visitor.isNotBlank()) return@repeat
                    val datos = runCatching {
                        cdp.evaluar(
                            sesion,
                            "(function(){const c=(window.yt&&window.yt.config_)||{};return (c.VISITOR_DATA||'')+'\\n'+(c.DATASYNC_ID||'');})()",
                        )
                    }.getOrNull().orEmpty().split('\n')
                    visitor = datos.getOrNull(0).orEmpty()
                    dataSyncId = datos.getOrNull(1).orEmpty()
                    if (visitor.isBlank()) delay(200)
                }
                if (visitor.isBlank()) continue
                runCatching { cdp.llamar("Storage.clearCookies") }
                return@withTimeoutOrNull Sesion(cabecera, visitor, dataSyncId.takeIf(String::isNotBlank))
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
    } finally {
        navegador.cerrar()
    }

    private companion object {
        const val LOGIN_URL = "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com"
        const val TIEMPO_MAXIMO_MS = 10 * 60 * 1000L
        val COOKIES_DE_SESION = setOf(
            "SID", "HSID", "SSID", "APISID", "SAPISID", "__Secure-1PSID", "__Secure-3PSID",
            "__Secure-1PAPISID", "__Secure-3PAPISID",
        )
    }
}
