package com.convx.music.client.desktop

import java.io.File
import java.io.FileOutputStream
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Arranque de la app empaquetada: una sola instancia y un log en %APPDATA%\Convx\convx.log. */
internal object Arranque {
    private var candado: FileLock? = null

    /** false si ya hay otro Convx abierto (comparten base de datos y perfil del navegador). */
    fun tomarInstanciaUnica(): Boolean {
        val archivo = ConvxDirs.data.resolve("convx.lock").toFile()
        val canal = RandomAccessFile(archivo, "rw").channel
        candado = runCatching { canal.tryLock() }.getOrNull()
        return candado != null
    }

    /**
     * En la app empaquetada no hay consola: stdout/stderr van a convx.log (se rota a los 2 MB).
     * Con -Dconvx.consola=true (gradle run) se deja la consola como está.
     */
    fun redirigirLog() {
        if (System.getProperty("convx.consola") == "true") return
        val log = ConvxDirs.data.resolve("convx.log").toFile()
        if (log.length() > 2_000_000) log.renameTo(File(log.parentFile, "convx.log.1"))
        val salida = PrintStream(FileOutputStream(log, true), true, Charsets.UTF_8)
        salida.println("\n=== Convx ${LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)} ===")
        System.setOut(salida)
        System.setErr(salida)
    }
}
