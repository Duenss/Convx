package com.convx.music.client.desktop.navegador

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Lanza un navegador Chromium ya instalado (Edge, Chrome o Brave) con un perfil propio de Convx
 * (%APPDATA%\Convx\navegador) y lo controla por DevTools. Es el equivalente de escritorio del
 * WebView de Android: sirve para BotGuard (PoToken) en modo invisible y para iniciar sesión con
 * Google en una ventana visible. Nunca toca el perfil normal del navegador del usuario.
 */
internal class NavegadorCromium(
    private val perfil: Path,
    /** Si es true, el modo "invisible" usa una ventana normal fuera de la pantalla en vez de headless. */
    private val forzarVisible: Boolean = false,
    private val ejecutable: Path = requireNotNull(buscarEjecutable()) {
        "No encontré Edge, Chrome ni Brave instalados."
    },
) : AutoCloseable {
    private val mutex = Mutex()
    private var proceso: Process? = null
    var conexion: CdpConexion? = null
        private set
    var visible: Boolean = false
        private set

    val nombre: String get() = ejecutable.fileName.toString()

    /** Abre (o reutiliza) el navegador. Si ya corre en el otro modo, lo reinicia en el pedido. */
    suspend fun abrir(visible: Boolean, urlInicial: String = "about:blank"): CdpConexion = mutex.withLock {
        withContext(Dispatchers.IO) { abrirSinCandado(visible, urlInicial) }
    }

    private suspend fun abrirSinCandado(visible: Boolean, urlInicial: String): CdpConexion {
        conexion?.takeIf { !it.cerrada && this@NavegadorCromium.visible == visible && proceso?.isAlive == true }
            ?.let { return it }
        cerrar()
        Files.createDirectories(perfil)
        val puertoArchivo = perfil.resolve("DevToolsActivePort")
        Files.deleteIfExists(puertoArchivo)

        val argumentos = buildList {
            add(ejecutable.toString())
            add("--remote-debugging-port=0")
            add("--remote-allow-origins=*")
            add("--user-data-dir=$perfil")
            add("--no-first-run")
            add("--no-default-browser-check")
            add("--disable-default-apps")
            add("--disable-features=msEdgeSidebarV2,EdgeCollections,msImplicitSignin,Translate")
            add("--disable-background-networking")
            add("--mute-audio")
            if (visible) {
                add("--window-size=520,760")
                add("--app=$urlInicial")
            } else if (forzarVisible) {
                add("--window-position=-32000,-32000")
                add("--window-size=800,600")
                add("--disable-extensions")
                add(urlInicial)
            } else {
                add("--headless=new")
                add("--disable-gpu")
                add("--disable-extensions")
                add(urlInicial)
            }
        }
        proceso = ProcessBuilder(argumentos)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
        this@NavegadorCromium.visible = visible

        var intentos = 0
        while (!Files.isRegularFile(puertoArchivo) || Files.readAllLines(puertoArchivo).size < 2) {
            check(proceso?.isAlive == true || Files.isRegularFile(puertoArchivo)) {
                "$nombre se cerró al arrancar (¿el perfil de Convx está abierto en otra ventana?)."
            }
            check(++intentos < 150) { "$nombre no abrió DevTools en 15 s." }
            delay(100)
        }
        val (puerto, ruta) = Files.readAllLines(puertoArchivo).let { it[0].trim() to it[1].trim() }
        return CdpConexion.conectar("ws://127.0.0.1:$puerto$ruta").also { conexion = it }
    }

    override fun close() = cerrar()

    fun cerrar() {
        conexion?.close()
        conexion = null
        proceso?.let { p ->
            // Cierra el árbol completo (Chromium abre procesos hijos para GPU, red y renderizado).
            p.descendants().forEach { it.destroy() }
            p.destroy()
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.descendants().forEach { it.destroyForcibly() }
                p.destroyForcibly()
            }
        }
        proceso = null
    }

    companion object {
        /** Edge viene con Windows; si no, Chrome o Brave. `CONVX_NAVEGADOR` fuerza uno. */
        fun buscarEjecutable(): Path? {
            System.getenv("CONVX_NAVEGADOR")?.let { Path.of(it) }?.takeIf { Files.isRegularFile(it) }?.let { return it }
            val x86 = System.getenv("ProgramFiles(x86)") ?: "C:\\Program Files (x86)"
            val pf = System.getenv("ProgramFiles") ?: "C:\\Program Files"
            val local = System.getenv("LOCALAPPDATA").orEmpty()
            return listOf(
                Path.of(x86, "Microsoft", "Edge", "Application", "msedge.exe"),
                Path.of(pf, "Microsoft", "Edge", "Application", "msedge.exe"),
                Path.of(pf, "Google", "Chrome", "Application", "chrome.exe"),
                Path.of(local, "Google", "Chrome", "Application", "chrome.exe"),
                Path.of(local, "BraveSoftware", "Brave-Browser", "Application", "brave.exe"),
                Path.of(pf, "BraveSoftware", "Brave-Browser", "Application", "brave.exe"),
            ).firstOrNull { Files.isRegularFile(it) }
        }
    }
}
