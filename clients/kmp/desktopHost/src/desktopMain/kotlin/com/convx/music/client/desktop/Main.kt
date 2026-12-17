package com.convx.music.client.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.room.Room
import com.convx.music.account.MusicAccountState
import com.convx.music.account.SecureSessionStore
import com.convx.music.account.presentation.MusicAccountStateHolder
import com.convx.music.account.presentation.musicAccountPresentationModule
import com.convx.music.catalog.presentation.ConvxMusicClientShell
import com.convx.music.catalog.presentation.MusicBrowserScreen
import com.convx.music.catalog.presentation.catalogPresentationModule
import com.convx.music.library.data.MusicLibraryDatabase
import com.convx.music.library.data.buildMusicLibraryDatabase
import com.convx.music.library.data.libraryDataModule
import com.convx.music.library.libraryCoreModule
import com.convx.music.modules.DesktopModuleStore
import com.convx.music.modules.ModuleAudioStreamResolver
import com.convx.music.modules.ModuleEnvironment
import com.convx.music.modules.ModulesScreen
import com.convx.music.playback.AudioStreamResolver
import com.convx.music.playback.PlaybackCheckpointRepository
import com.convx.music.playback.PlaybackSettingsRepository
import com.convx.music.playback.PlaybackTrackAnalysisRepository
import com.convx.music.playback.data.PlaybackSettingsDatabase
import com.convx.music.playback.data.buildPlaybackSettingsDatabase
import com.convx.music.playback.data.playbackDataModule
import com.convx.music.playback.presentation.PlaybackSleepTimerSheet
import com.convx.music.playback.presentation.playbackPresentationModule
import com.music.innertube.innertubeDataModule
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.compose.KoinApplication
import org.koin.compose.koinInject
import org.koin.dsl.module
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import java.io.File
import kotlin.system.exitProcess

fun main() {
    Arranque.redirigirLog()
    if (!Arranque.tomarInstanciaUnica()) {
        javax.swing.JOptionPane.showMessageDialog(
            null,
            "Convx ya está abierto. Búscalo en la barra de tareas o junto al reloj.",
            "Convx",
            javax.swing.JOptionPane.INFORMATION_MESSAGE,
        )
        exitProcess(0)
    }
    val vlcFactory = createVlcFactory()
    val servicios = ServiciosEscritorio.crear()
    val controlador = mutableStateOf<DesktopPlaybackController?>(null)
    val teclas = TeclasMultimedia { tecla ->
        val c = controlador.value ?: return@TeclasMultimedia
        when (tecla) {
            TeclasMultimedia.Tecla.PLAY_PAUSA -> c.togglePlayPause()
            TeclasMultimedia.Tecla.SIGUIENTE -> c.requestSkip(forward = true)
            TeclasMultimedia.Tecla.ANTERIOR -> c.requestSkip(forward = false)
            TeclasMultimedia.Tecla.DETENER -> c.pause()
        }
    }.also { it.iniciar() }
    servicios.precalentar()

    application(exitProcessOnExit = false) {
        var visible by remember { mutableStateOf(true) }
        // En una laptop de 1366×768 una ventana de 820 de alto se sale de la pantalla: se ajusta al área útil.
        val windowState = rememberWindowState(size = tamanoInicial(), position = WindowPosition(Alignment.Center))
        val icono = painterResource("convx-icono.png")
        Tray(
            icon = icono,
            tooltip = "Convx",
            onAction = { visible = true },
            menu = {
                Item("Reproducir / Pausar", onClick = { controlador.value?.togglePlayPause() })
                Item("Siguiente", onClick = { controlador.value?.requestSkip(forward = true) })
                Item("Anterior", onClick = { controlador.value?.requestSkip(forward = false) })
                Separator()
                Item("Mostrar Convx", onClick = { visible = true })
                Item("Salir", onClick = ::exitApplication)
            },
        )
        Window(
            onCloseRequest = ::exitApplication,
            visible = visible,
            title = "Convx",
            icon = icono,
            state = windowState,
        ) {
            ConvxDesktopApp(vlcFactory, servicios, controlador)
        }
    }
    teclas.close()
    servicios.close()
    vlcFactory.release()
    exitProcess(0)
}

private fun tamanoInicial(): DpSize {
    val area = runCatching { java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }.getOrNull()
    val ancho = area?.width?.let { minOf(1280, (it * 0.92).toInt()) } ?: 1280
    val alto = area?.height?.let { minOf(820, (it * 0.92).toInt()) } ?: 820
    return DpSize(ancho.dp, alto.dp)
}

/** Equivalente de escritorio de `MainActivity` (androidHost): mismas bases, mismos módulos Koin y misma UI compartida. */
@Composable
internal fun ConvxDesktopApp(
    vlcFactory: MediaPlayerFactory,
    servicios: ServiciosEscritorio,
    controlador: MutableState<DesktopPlaybackController?> = remember { mutableStateOf(null) },
) {
    val moduleEnvironment = remember { ModuleEnvironment(DesktopModuleStore()) }
    val libraryDatabase = remember {
        buildMusicLibraryDatabase(
            Room.databaseBuilder<MusicLibraryDatabase>(ConvxDirs.data.resolve("convx-client-library.db").toString()),
        )
    }
    val playbackSettingsDatabase = remember {
        buildPlaybackSettingsDatabase(
            Room.databaseBuilder<PlaybackSettingsDatabase>(ConvxDirs.data.resolve("convx-client-playback-settings.db").toString()),
        )
    }
    val libraryStorageModule = remember(libraryDatabase) { libraryDataModule(libraryDatabase) }
    val playbackStorageModule = remember(playbackSettingsDatabase) { playbackDataModule(playbackSettingsDatabase) }
    val playbackPresentation = remember { playbackPresentationModule() }
    val sessionStorageModule = remember { module { single<SecureSessionStore> { DesktopSecureSessionStore() } } }

    KoinApplication(application = {
        modules(
            libraryStorageModule,
            playbackStorageModule,
            playbackPresentation,
            sessionStorageModule,
            innertubeDataModule(servicios.proveedorPoToken) { ModuleAudioStreamResolver(moduleEnvironment.repository, it) },
            libraryCoreModule,
            musicAccountPresentationModule,
            catalogPresentationModule,
        )
    }) {
        val streamResolver: AudioStreamResolver = koinInject()
        val playbackSettingsRepository: PlaybackSettingsRepository = koinInject()
        val playbackCheckpointRepository: PlaybackCheckpointRepository = koinInject()
        val trackAnalysisRepository: PlaybackTrackAnalysisRepository = koinInject()
        val playbackController = remember(streamResolver, playbackSettingsRepository, playbackCheckpointRepository) {
            DesktopPlaybackController(
                factory = vlcFactory,
                streamResolver = streamResolver,
                playbackSettingsRepository = playbackSettingsRepository,
                playbackCheckpointRepository = playbackCheckpointRepository,
                trackAnalysisRepository = trackAnalysisRepository,
            )
        }
        val accountHolder: MusicAccountStateHolder = koinInject()
        val account by accountHolder.state.collectAsState()
        val playback by playbackController.playbackSnapshot.collectAsState()
        val sleepTimerState by playbackController.sleepTimer.state.collectAsState()
        var showSleepTimer by remember { mutableStateOf(false) }
        var showModules by remember { mutableStateOf(false) }
        var signInNotice by remember { mutableStateOf<String?>(null) }
        var signingIn by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

        LaunchedEffect(account.account) {
            if (account.account !is MusicAccountState.SignedOut) signInNotice = null
        }

        // Solo para pruebas (gradle run -Pautoplay=ID): reproduce un video al arrancar, sin clics.
        LaunchedEffect(playbackController) {
            val id = System.getProperty("convx.autoplay")?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
            kotlinx.coroutines.delay(6_000)
            playbackController.playTrack(
                com.convx.music.playback.PlaybackRequestTrack(
                    providerId = "youtube_music",
                    id = id,
                    title = "Prueba ($id)",
                    artists = listOf("Convx Desktop"),
                    artworkUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg",
                ),
            )
        }

        DisposableEffect(playbackController, accountHolder) {
            controlador.value = playbackController
            onDispose {
                controlador.value = null
                // Cierre ordenado: guarda la cola y la posición antes de salir (máx. 3 s).
                runBlocking { withTimeoutOrNull(3_000) { playbackController.shutdown() } }
                moduleEnvironment.close()
                accountHolder.close()
                libraryDatabase.close()
                playbackSettingsDatabase.close()
            }
        }

        val iniciarSesion: () -> Unit = iniciar@{
            val inicio = servicios.inicioSesion
            if (inicio == null) {
                signInNotice = "Para iniciar sesión hace falta Edge, Chrome o Brave instalado."
                return@iniciar
            }
            if (signingIn) return@iniciar
            signingIn = true
            signInNotice = "Inicia sesión con Google en la ventana que se abrió. Al llegar a YouTube Music se cierra sola."
            scope.launch {
                val sesion = runCatching { inicio.iniciar() }.getOrNull()
                signingIn = false
                if (sesion == null) {
                    signInNotice = "No se completó el inicio de sesión (ventana cerrada o tiempo agotado)."
                } else {
                    signInNotice = null
                    accountHolder.completeWebSignIn(sesion.cookie, sesion.visitorData, sesion.dataSyncId)
                }
            }
        }

        val accountSubtitle = when (val state = account.account) {
            MusicAccountState.SignedOut -> "Invitado"
            is MusicAccountState.ChoosingChannel -> "Elige un canal de YouTube"
            is MusicAccountState.SignedIn -> state.account.name
        }
        val accountActionLabel = when (account.account) {
            MusicAccountState.SignedOut -> when {
                signingIn -> "Esperando a Google…"
                account.isRestoring -> "Revisando…"
                account.isWorking -> "Iniciando sesión…"
                else -> "Iniciar sesión"
            }
            is MusicAccountState.ChoosingChannel -> "Cancelar"
            is MusicAccountState.SignedIn -> "Cerrar sesión"
        }
        ConvxMusicClientShell(
            onModulesAction = { showModules = !showModules },
            accountSubtitle = accountSubtitle,
            accountActionLabel = accountActionLabel,
            accountActionEnabled = !account.isRestoring && !account.isWorking && !signingIn,
            statusMessages = listOfNotNull(account.message, signInNotice),
            onAccountAction = {
                when (account.account) {
                    MusicAccountState.SignedOut -> iniciarSesion()
                    is MusicAccountState.ChoosingChannel -> accountHolder.cancelSignIn()
                    is MusicAccountState.SignedIn -> accountHolder.signOut()
                }
            },
        ) { contentModifier ->
            if (showModules) {
                ModulesScreen(
                    repository = moduleEnvironment.repository,
                    onPlay = { playbackController.playTrack(it); showModules = false },
                    modifier = contentModifier,
                    onBack = { showModules = false },
                )
            } else {
                MusicBrowserScreen(
                    playbackController = playbackController,
                    crossfadeAvailable = true,
                    equalizerAvailable = true,
                    modifier = contentModifier,
                    isSignedIn = account.account is MusicAccountState.SignedIn,
                    isSleepTimerActive = sleepTimerState.isActive,
                    onSleepTimerRequested = { showSleepTimer = true },
                    onSignInRequested = iniciarSesion,
                )
            }
        }

        // Igual que el host de iOS: el temporizador vive en el controlador; aquí solo se muestra la hoja.
        if (showSleepTimer) {
            PlaybackSleepTimerSheet(
                timer = playbackController.sleepTimer,
                playback = playback,
                darkTheme = true,
                onDismissRequest = { showSleepTimer = false },
            )
        }

        val channels = (account.account as? MusicAccountState.ChoosingChannel)?.channels.orEmpty()
        if (channels.isNotEmpty()) {
            Dialog(onDismissRequest = accountHolder::cancelSignIn) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BasicText("Elige un canal de YouTube")
                    channels.forEach { channel ->
                        BasicText(
                            channel.name,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { accountHolder.selectChannel(channel.dataSyncId) }
                                .padding(vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

/** Busca el VLC empaquetado (appResources/windows/vlc) y crea la fábrica de libVLC solo-audio. */
internal fun createVlcFactory(): MediaPlayerFactory {
    locateBundledVlc()?.let { System.setProperty("jna.library.path", it.absolutePath) }
    check(NativeDiscovery().discover()) {
        "No encontré libVLC. Corre: python scripts/desktop/bajar-vlc.py"
    }
    return MediaPlayerFactory("--no-video", "--quiet", "--intf=dummy", "--no-metadata-network-access")
}

private fun locateBundledVlc(): File? = listOfNotNull(
    System.getProperty("compose.application.resources.dir")?.let { File(it, "vlc") },
    File(System.getProperty("user.dir"), "appResources/windows/vlc"),
    File(System.getProperty("user.dir"), "clients/kmp/desktopHost/appResources/windows/vlc"),
).firstOrNull { File(it, "libvlc.dll").isFile }
