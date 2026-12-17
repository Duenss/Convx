package com.convx.music.client.desktop

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import kotlin.concurrent.thread

/**
 * Teclas multimedia del teclado (▶‖, ⏭, ⏮, ⏹) con `RegisterHotKey` de Windows: no es un hook de
 * teclado (no ve otras teclas), solo recibe estas cuatro mientras Convx está abierto.
 */
internal class TeclasMultimedia(private val alPulsar: (Tecla) -> Unit) : AutoCloseable {
    enum class Tecla { PLAY_PAUSA, SIGUIENTE, ANTERIOR, DETENER }

    @Volatile
    private var hiloId = 0
    private var hilo: Thread? = null

    fun iniciar() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        hilo = thread(isDaemon = true, name = "convx-teclas") {
            hiloId = Kernel32.INSTANCE.GetCurrentThreadId()
            val registradas = TECLAS.filter { (id, par) ->
                User32.INSTANCE.RegisterHotKey(null, id, MOD_NOREPEAT, par.first).also { ok ->
                    if (!ok) System.err.println("[Convx] Otra app ya usa la tecla ${par.second}; Convx no la toma.")
                }
            }
            val mensaje = WinUser.MSG()
            while (User32.INSTANCE.GetMessage(mensaje, null, 0, 0) > 0) {
                if (mensaje.message == WinUser.WM_HOTKEY) {
                    TECLAS[mensaje.wParam.toInt()]?.second?.let { tecla -> runCatching { alPulsar(tecla) } }
                }
            }
            registradas.keys.forEach { User32.INSTANCE.UnregisterHotKey(null, it) }
        }
    }

    override fun close() {
        val id = hiloId
        if (id != 0) User32.INSTANCE.PostThreadMessage(id, WinUser.WM_QUIT, WinDef.WPARAM(0), WinDef.LPARAM(0))
    }

    private companion object {
        const val MOD_NOREPEAT = 0x4000
        val TECLAS = mapOf(
            1 to (0xB3 to Tecla.PLAY_PAUSA), // VK_MEDIA_PLAY_PAUSE
            2 to (0xB0 to Tecla.SIGUIENTE), // VK_MEDIA_NEXT_TRACK
            3 to (0xB1 to Tecla.ANTERIOR), // VK_MEDIA_PREV_TRACK
            4 to (0xB2 to Tecla.DETENER), // VK_MEDIA_STOP
        )
    }
}
