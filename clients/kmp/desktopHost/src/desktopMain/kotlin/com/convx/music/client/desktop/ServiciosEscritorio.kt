package com.convx.music.client.desktop

import com.convx.music.client.desktop.navegador.NavegadorCromium
import com.music.innertube.DesktopPlayerJs
import com.music.innertube.InnertubeWebPoTokenProvider
import com.music.innertube.NoOpInnertubeWebPoTokenProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Lo que en Android da el WebView del sistema: un navegador Chromium invisible (Edge/Chrome/Brave
 * ya instalado) con perfil propio en %APPDATA%\Convx\navegador, usado para BotGuard (PoToken),
 * para descifrar el player de YouTube (ejs) y para la ventana de inicio de sesión con Google.
 * Si no hay navegador, la app sigue funcionando con los clientes que no necesitan nada de eso.
 */
internal class ServiciosEscritorio private constructor(
    val navegador: NavegadorCromium?,
    private val poToken: DesktopWebPoTokenProvider?,
    private val ejs: EjsPlayerJsSolver?,
) : AutoCloseable {
    private val fondo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val inicioSesion: InicioSesionGoogle? = navegador?.let(::InicioSesionGoogle)
    val proveedorPoToken: InnertubeWebPoTokenProvider get() = poToken ?: NoOpInnertubeWebPoTokenProvider

    /** Deja listo ejs y BotGuard en segundo plano para que el primer play sea rápido. */
    fun precalentar(esperaMs: Long = 2_500) {
        fondo.launch {
            delay(esperaMs)
            ejs?.precalentar()
            poToken?.precalentar()
        }
    }

    override fun close() {
        fondo.cancel()
        DesktopPlayerJs.solver = null
        runCatching { poToken?.close() }
        runCatching { navegador?.cerrar() }
    }

    companion object {
        fun crear(): ServiciosEscritorio {
            val ejecutable = NavegadorCromium.buscarEjecutable()
            if (ejecutable == null) {
                System.err.println("[Convx] No encontré Edge, Chrome ni Brave: sin PoToken, sin descifrado ejs y sin login.")
                return ServiciosEscritorio(null, null, null)
            }
            val navegador = NavegadorCromium(ConvxDirs.data.resolve("navegador"), ejecutable = ejecutable)
            val ejs = EjsPlayerJsSolver(navegador)
            DesktopPlayerJs.solver = ejs
            return ServiciosEscritorio(navegador, DesktopWebPoTokenProvider(navegador), ejs)
        }
    }
}
