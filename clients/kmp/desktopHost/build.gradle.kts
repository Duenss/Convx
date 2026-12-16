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
        jvmArgs += listOf("-Xmx768m", "-Dfile.encoding=UTF-8")
        // Spike 02 (vidrio): gradlew.bat -p clients/kmp :desktopHost:run -Pfps  → Skiko imprime FPS cada 2 s.
        if (project.hasProperty("fps")) {
            jvmArgs += listOf("-Dskiko.fps.enabled=true", "-Dskiko.fps.periodSeconds=2.0", "-Dskiko.fps.longFrames.show=true")
        }
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "Convx"
            packageVersion = "1.0.0"
            description = "Convx Desktop (uso personal)"
            appResourcesRootDir.set(layout.projectDirectory.dir("appResources"))
            windows {
                menu = true
                shortcut = true
                dirChooser = false
            }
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
