import org.jetbrains.compose.desktop.application.dsl.TargetFormat

// Convx Desktop: host de Windows. Reusa los módulos KMP de Convx (jvm("desktop"))
// y solo aporta la capa de plataforma: reproductor libVLC, sesión, login y ventana.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val vlcjVersion = "4.12.1"
val jnaVersion = "5.16.0"
val vlcDir = layout.projectDirectory.dir("appResources/windows/vlc").asFile

kotlin {
    jvm("desktop")

    sourceSets {
        val desktopMain by getting {
            // po_token.html de Convx (el mismo que usan Android e iOS) para BotGuard.
            resources.srcDir("../shared/src/commonMain/composeResources/files")
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(compose.components.resources)
                implementation(project(":catalog-presentation"))
                implementation(project(":account-presentation"))
                implementation(project(":network-storage-core"))
                implementation(project(":network-storage-transports"))
                implementation(project(":network-storage-presentation"))
                implementation(project(":modules-core"))
                implementation(project(":modules-runtime"))
                implementation(project(":modules-presentation"))
                implementation(project(":account-core"))
                implementation(project(":innertube"))
                implementation(project(":playback-core"))
                implementation(project(":playback-data"))
                implementation(project(":playback-presentation"))
                implementation(project(":library-core"))
                implementation(project(":library-data"))
                implementation(project(":hig"))
                implementation(project(":design-system"))
                implementation(libs.koin.core)
                implementation(libs.koin.compose)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.room.runtime)
                implementation(libs.sqlite.bundled)
                // Solo para el diagnóstico de streams (mismo NewPipe que usa :innertube).
                implementation(libs.newpipeextractor)
                implementation(libs.ktor.client.core)
                // vlcj trae jna-jpms/jna-platform-jpms 5.16; el catálogo de Convx usa jna 5.13.
                // Se dejan solo los artefactos clásicos en 5.16 para no tener dos JNA en el classpath.
                implementation("uk.co.caprica:vlcj:$vlcjVersion") {
                    exclude(group = "net.java.dev.jna", module = "jna-jpms")
                    exclude(group = "net.java.dev.jna", module = "jna-platform-jpms")
                }
                implementation("net.java.dev.jna:jna:$jnaVersion")
                implementation("net.java.dev.jna:jna-platform:$jnaVersion")
            }
        }
    }
}

compose.desktop {
    application {
        mainClass = "com.convx.music.client.desktop.MainKt"
        jvmArgs += listOf("-Xmx768m", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
        // Spike 02 (vidrio): gradlew.bat -p clients/kmp :desktopHost:run -Pfps  → Skiko imprime FPS cada 2 s.
        if (project.hasProperty("fps")) {
            jvmArgs += listOf(
                "-Dskiko.fps.enabled=true", "-Dskiko.fps.periodSeconds=2.0", "-Dskiko.fps.longFrames.show=true",
                "-Dskiko.hardwareInfo.enabled=true",
            )
        }
        // Prueba de renderer: -PrenderApi=OPENGL | DIRECT3D | SOFTWARE_FAST
        (project.findProperty("renderApi") as String?)?.let { jvmArgs += "-Dskiko.renderApi=$it" }
        nativeDistributions {
            // La entrega es la carpeta de createDistributable (Convx.exe + JRE + VLC), sin instalador.
            targetFormats(TargetFormat.Msi)
            packageName = "Convx"
            packageVersion = "1.0.0"
            description = "Convx Desktop (uso personal)"
            vendor = "Convx Desktop"
            copyright = "GPL-3.0 - fork personal de Convx"
            // Room/SQLite, java.net.http (DevTools/BotGuard), JNA, Skiko: más simple incluir todo el JRE.
            includeAllModules = true
            appResourcesRootDir.set(layout.projectDirectory.dir("appResources"))
            windows {
                iconFile.set(layout.projectDirectory.file("icons/convx.ico"))
                menu = true
                shortcut = true
                dirChooser = false
                upgradeUuid = "7b0d4a6e-3c1f-4f7a-9a4e-c0de2026c0de"
            }
        }
    }
}

// gradle run: log a la consola (la app empaquetada escribe en %APPDATA%\Convx\convx.log).
// Con -PappdataPrueba usa datos aislados de prueba (build/appdata-captura).
tasks.matching { it.name == "run" }.configureEach {
    if (this is JavaExec) {
        systemProperty("convx.consola", "true")
        (project.findProperty("autoplay") as String?)?.let { systemProperty("convx.autoplay", it) }
        if (project.hasProperty("silencio")) systemProperty("convx.silencio", "true")
        if (project.hasProperty("appdataPrueba")) {
            environment("APPDATA", layout.buildDirectory.dir("appdata-captura").get().asFile.absolutePath)
        }
    }
}

// Spike 01: busca en YouTube Music, resuelve el stream con el código de Convx y lo toca con libVLC.
// Uso: gradlew.bat -p clients/kmp :desktopHost:runSpike01 [-Pq="artista cancion"]
tasks.register<JavaExec>("runSpike01") {
    group = "spikes"
    description = "¿Suena YouTube Music en Windows?"
    val main = kotlin.jvm("desktop").compilations.getByName("main")
    classpath = files(main.output.allOutputs, main.runtimeDependencyFiles)
    mainClass.set("spike.Spike01SonidoKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    systemProperty("jna.library.path", vlcDir.absolutePath)
    systemProperty("file.encoding", "UTF-8")
    systemProperty("stdout.encoding", "UTF-8")
    (project.findProperty("q") as String?)?.let { args(it) }
}

// Capturador de UI sin ventana (ver CapturaUi.kt). Fotos en desktopHost/build/capturas/.
// Uso: gradlew.bat -p clients/kmp :desktopHost:capturaUi -Pguion="esperar 12; foto inicio"
tasks.register<JavaExec>("capturaUi") {
    group = "verificacion"
    description = "Dibuja la app fuera de pantalla, ejecuta un guion de clics y guarda PNGs"
    val main = kotlin.jvm("desktop").compilations.getByName("main")
    classpath = files(main.output.allOutputs, main.runtimeDependencyFiles)
    mainClass.set("com.convx.music.client.desktop.herramientas.CapturaUiKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    systemProperty("jna.library.path", vlcDir.absolutePath)
    systemProperty("file.encoding", "UTF-8")
    systemProperty("stdout.encoding", "UTF-8")
    systemProperty("convx.capturas", layout.buildDirectory.dir("capturas").get().asFile.absolutePath)
    systemProperty("convx.silencio", "true")
    systemProperty("convx.consola", "true")
    // Datos aislados: el capturador nunca toca %APPDATA%\Convx real. -PdatosLimpios borra los de pruebas antes.
    val appData = layout.buildDirectory.dir("appdata-captura").get().asFile
    environment("APPDATA", appData.absolutePath)
    doFirst { if (project.hasProperty("datosLimpios")) appData.deleteRecursively(); appData.mkdirs() }
    (project.findProperty("xss") as String?)?.let { jvmArgs("-Xss$it") }
    (project.findProperty("guion") as String?)?.let { args(it) }
}

// Diagnóstico de streams por cliente de YouTube (ver DiagStream.kt).
// Uso: gradlew.bat -p clients/kmp :desktopHost:diagStream -Pids=4LQxNPHnqRY,A2aYszrp5ug
tasks.register<JavaExec>("diagStream") {
    group = "verificacion"
    description = "Qué responde cada cliente de YouTube para uno o más videos"
    val main = kotlin.jvm("desktop").compilations.getByName("main")
    classpath = files(main.output.allOutputs, main.runtimeDependencyFiles)
    mainClass.set("com.convx.music.client.desktop.herramientas.DiagStreamKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    systemProperty("file.encoding", "UTF-8")
    systemProperty("stdout.encoding", "UTF-8")
    (project.findProperty("ids") as String?)?.let { args(it) }
    if (project.hasProperty("clientes")) args("--clientes")
    if (project.hasProperty("sinEjs")) args("--sin-ejs")
    if (project.hasProperty("visible")) args("--visible")
}
