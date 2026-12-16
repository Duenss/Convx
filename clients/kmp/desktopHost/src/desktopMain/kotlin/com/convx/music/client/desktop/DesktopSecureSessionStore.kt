package com.convx.music.client.desktop

import com.convx.music.account.SecureSessionStore
import com.sun.jna.platform.win32.Crypt32Util
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Guarda la sesión de YouTube Music cifrada con DPAPI de Windows (atada a tu usuario de Windows):
 * otro usuario u otra PC no pueden descifrarla. Equivale a `AndroidSecureSessionStore` (Keystore)
 * e `IosSecureSessionStore` (Keychain).
 */
internal class DesktopSecureSessionStore(
    private val path: Path = ConvxDirs.data.resolve("session.bin"),
) : SecureSessionStore {
    override suspend fun read(): String? = withContext(Dispatchers.IO) {
        if (!Files.exists(path)) return@withContext null
        Crypt32Util.cryptUnprotectData(Files.readAllBytes(path)).decodeToString()
    }

    override suspend fun write(value: String) = withContext(Dispatchers.IO) {
        Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(path.parent, "session-", ".tmp")
        try {
            Files.write(temporary, Crypt32Util.cryptProtectData(value.encodeToByteArray()))
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
        Unit
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        Files.deleteIfExists(path)
        Unit
    }
}

/** Carpeta de datos de Convx Desktop: %APPDATA%\Convx (la misma que usa `DesktopModuleStore`). */
internal object ConvxDirs {
    val data: Path by lazy {
        val base = System.getenv("APPDATA") ?: System.getProperty("user.home")
        Path.of(base, "Convx").also { Files.createDirectories(it) }
    }
}
