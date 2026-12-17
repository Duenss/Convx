package com.convx.music.client.desktop.herramientas

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import com.convx.music.client.desktop.ConvxDesktopApp
import com.convx.music.client.desktop.ServiciosEscritorio
import com.convx.music.client.desktop.createVlcFactory
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.system.exitProcess

/**
 * Capturador de UI sin ventana: dibuja la app real (misma `ConvxDesktopApp`, mismo Koin/Room/VLC)
 * en una escena fuera de pantalla y guarda PNGs. Sirve para verificar pantallas sin abrir ni
 * minimizar ventanas en el escritorio de Juan Pablo.
 *
 * Uso: gradlew.bat -p clients/kmp :desktopHost:capturaUi -Pguion="esperar 12; foto inicio; clic 640 60; escribir hola; foto busqueda"
 * Pasos del guion (separados por ';'):
 *   esperar N          → avanza N segundos (renderizando a 10 fps para que corran efectos y cargas)
 *   foto NOMBRE        → guarda build/capturas/NOMBRE.png
 *   clic X Y           → clic izquierdo en (X, Y) de una ventana de 1280×820
 *   rueda X Y DY       → scroll en (X, Y)
 *   arrastrar X1 Y1 X2 Y2 [FOTO] → arrastra (y fotografía antes de soltar si se da FOTO)
 *   escribir TEXTO     → escribe texto (teclas como eventos de texto)
 *   tecla NOMBRE       → enter | escape | tab
 */
fun main(args: Array<String>) {
    val outDir = File(System.getProperty("convx.capturas", "build/capturas")).apply { mkdirs() }
    val scriptFile = File(outDir, "guion.txt")
    val script = args.joinToString(" ").ifBlank {
        if (scriptFile.isFile) scriptFile.readText() else "esperar 12; foto inicio"
    }.replace('\n', ';')
    val factory = createVlcFactory()
    val servicios = ServiciosEscritorio.crear().also { it.precalentar(esperaMs = 0) }
    val scene = ImageComposeScene(width = WIDTH, height = HEIGHT, density = Density(1f)) {
        ConvxDesktopApp(factory, servicios)
    }
    val startNs = System.nanoTime()
    fun frame() = scene.render(System.nanoTime() - startNs)

    fun advance(seconds: Double) {
        val until = System.nanoTime() + (seconds * 1e9).toLong()
        while (System.nanoTime() < until) {
            frame()
            Thread.sleep(100)
        }
    }

    try {
        frame()
        for (raw in script.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
            val parts = raw.split(Regex("\\s+"), limit = 2)
            val arg = parts.getOrElse(1) { "" }
            println("▶ $raw")
            when (parts[0].lowercase()) {
                "esperar" -> advance(arg.toDouble())
                "foto" -> {
                    val image = frame()
                    val png = image.encodeToData(EncodedImageFormat.PNG)?.bytes ?: error("No se pudo codificar PNG")
                    val file = File(outDir, "$arg.png")
                    file.writeBytes(png)
                    println("  foto: ${file.absolutePath}")
                }
                "clic" -> {
                    val (x, y) = arg.split(' ').map { it.toFloat() }
                    val position = Offset(x, y)
                    scene.sendPointerEvent(PointerEventType.Move, position)
                    scene.sendPointerEvent(PointerEventType.Press, position)
                    frame()
                    scene.sendPointerEvent(PointerEventType.Release, position)
                    advance(0.4)
                }
                "rueda" -> {
                    val (x, y, dy) = arg.split(' ').map { it.toFloat() }
                    scene.sendPointerEvent(PointerEventType.Scroll, Offset(x, y), scrollDelta = Offset(0f, dy))
                    advance(0.4)
                }
                "arrastrar" -> {
                    // arrastrar X1 Y1 X2 Y2 [FOTO]: presiona, mueve en 15 pasos y (opcional) fotografía
                    // antes de soltar, para ver estados de "presionado" como la lupa de vidrio del slider.
                    val tokens = arg.split(' ')
                    val (x1, y1, x2, y2) = tokens.take(4).map { it.toFloat() }
                    scene.sendPointerEvent(PointerEventType.Move, Offset(x1, y1))
                    scene.sendPointerEvent(PointerEventType.Press, Offset(x1, y1))
                    advance(0.2)
                    for (i in 1..15) {
                        val t = i / 15f
                        scene.sendPointerEvent(PointerEventType.Move, Offset(x1 + (x2 - x1) * t, y1 + (y2 - y1) * t))
                        frame()
                        Thread.sleep(30)
                    }
                    advance(0.3)
                    tokens.getOrNull(4)?.let { nombre ->
                        val png = frame().encodeToData(EncodedImageFormat.PNG)?.bytes ?: error("No se pudo codificar PNG")
                        File(outDir, "$nombre.png").writeBytes(png)
                        println("  foto: ${File(outDir, "$nombre.png").absolutePath}")
                    }
                    scene.sendPointerEvent(PointerEventType.Release, Offset(x2, y2))
                    advance(0.4)
                }
                "escribir" -> {
                    arg.forEach { ch ->
                        scene.sendKeyEvent(textKeyEvent(ch))
                        frame()
                    }
                    advance(0.3)
                }
                "tecla" -> {
                    val key = when (arg.lowercase()) {
                        "enter" -> Key.Enter
                        "escape" -> Key.Escape
                        "tab" -> Key.Tab
                        else -> error("Tecla no soportada: $arg")
                    }
                    scene.sendKeyEvent(keyEvent(key, pressed = true))
                    scene.sendKeyEvent(keyEvent(key, pressed = false))
                    advance(0.3)
                }
                else -> error("Paso desconocido: $raw")
            }
        }
    } finally {
        scene.close()
        servicios.close()
        factory.release()
    }
    exitProcess(0)
}

private const val WIDTH = 1280
private const val HEIGHT = 820

private fun textKeyEvent(ch: Char): KeyEvent = KeyEvent(
    java.awt.event.KeyEvent(
        java.awt.Canvas(), java.awt.event.KeyEvent.KEY_TYPED, System.currentTimeMillis(), 0,
        java.awt.event.KeyEvent.VK_UNDEFINED, ch,
    ),
)

private fun keyEvent(key: Key, pressed: Boolean): KeyEvent {
    val code = when (key) {
        Key.Enter -> java.awt.event.KeyEvent.VK_ENTER
        Key.Escape -> java.awt.event.KeyEvent.VK_ESCAPE
        else -> java.awt.event.KeyEvent.VK_TAB
    }
    val id = if (pressed) java.awt.event.KeyEvent.KEY_PRESSED else java.awt.event.KeyEvent.KEY_RELEASED
    return KeyEvent(
        java.awt.event.KeyEvent(java.awt.Canvas(), id, System.currentTimeMillis(), 0, code, java.awt.event.KeyEvent.CHAR_UNDEFINED),
    )
}
