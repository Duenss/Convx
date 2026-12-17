package com.convx.music.client.desktop

import com.convx.music.modules.isModuleProvider
import com.convx.music.playback.AudioStreamResolver
import com.convx.music.playback.CrossfadeEnvelope
import com.convx.music.playback.PlaybackCheckpoint
import com.convx.music.playback.PlaybackCheckpointRepository
import com.convx.music.playback.PlaybackCheckpointWriter
import com.convx.music.playback.PlaybackController
import com.convx.music.playback.PlaybackPhase
import com.convx.music.playback.PlaybackQueueEntry
import com.convx.music.playback.PlaybackQueueNavigator
import com.convx.music.playback.PlaybackQueueSnapshot
import com.convx.music.playback.PlaybackRepeatMode
import com.convx.music.playback.PlaybackRequestTrack
import com.convx.music.playback.PlaybackSettings
import com.convx.music.playback.PlaybackSettingsRepository
import com.convx.music.playback.PlaybackSleepTimer
import com.convx.music.playback.PlaybackSnapshot
import com.convx.music.playback.PlaybackTrackAnalysisCache
import com.convx.music.playback.PlaybackTrackAnalysisRepository
import com.convx.music.playback.PlaybackTrackSnapshot
import com.convx.music.playback.analysisIdentity
import com.convx.music.playback.moveQueueIndices
import com.convx.music.playback.planPlaybackTransitionWindow
import com.convx.music.playback.shouldPauseOnToggle
import com.convx.music.playback.smart.TransitionStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.player.base.Equalizer
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Adaptador de reproducción para Windows (libVLC vía vlcj). Es un port 1:1 de
 * `AndroidPlaybackController`: misma cola, checkpoints, sleep timer y planificador de crossfade
 * de `playback-core`; solo cambia el motor (dos "decks" de VLC en vez de dos ExoPlayer).
 *
 * Toda la lógica corre confinada en un hilo propio ("convx-player"): los eventos nativos de VLC
 * llegan en hilos de libVLC y se re-encolan aquí, y las llamadas bloqueantes de VLC 3 (stop)
 * nunca tocan el hilo de la interfaz.
 */
internal class DesktopPlaybackController(
    private val factory: MediaPlayerFactory,
    private val streamResolver: AudioStreamResolver,
    private val playbackSettingsRepository: PlaybackSettingsRepository,
    private val playbackCheckpointRepository: PlaybackCheckpointRepository,
    trackAnalysisRepository: PlaybackTrackAnalysisRepository,
) : PlaybackController {
    private val playerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "convx-player").apply { isDaemon = true }
    }
    private val playerDispatcher = playerExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + playerDispatcher)
    private val checkpointWriter = PlaybackCheckpointWriter(scope, playbackCheckpointRepository)
    private val trackAnalysisCache = PlaybackTrackAnalysisCache(trackAnalysisRepository, scope)
    private val primary = Deck("A")
    private val secondary = Deck("B")
    private var active = primary
    private var standby = secondary
    private var equalizer: Equalizer? = null

    private val mutableSnapshot = MutableStateFlow(PlaybackSnapshot.EMPTY)
    override val playbackSnapshot: StateFlow<PlaybackSnapshot> = mutableSnapshot.asStateFlow()
    override val sleepTimer = PlaybackSleepTimer(scope, System::currentTimeMillis) { post { doPause() } }
    private val mutableQueueSnapshot = MutableStateFlow(PlaybackQueueSnapshot.EMPTY)
    override val queueSnapshot: StateFlow<PlaybackQueueSnapshot> = mutableQueueSnapshot.asStateFlow()

    private var queue: List<PlaybackRequestTrack> = emptyList()
    private val queueNavigator = PlaybackQueueNavigator()
    private var currentTrack: PlaybackRequestTrack? = null
    private var currentIndex = -1
    private var resolveJob: Job? = null
    private var startupTimeoutJob: Job? = null
    private var progressJob: Job? = null
    private var crossfadePreloadJob: Job? = null
    private var crossfadeJob: Job? = null
    private var crossfadePreloadKey: String? = null
    private var generation = 0L
    private var playbackSettings = PlaybackSettings()
    private var repeatMode = PlaybackRepeatMode.OFF
    private var shuffleEnabled = false
    private var phase = PlaybackPhase.IDLE
    private var shouldPlayAfterResolve = false
    private var errorMessage: String? = null
    private var hasUserPlaybackChanges = false
    private var restoredPositionPendingMs: Long? = null

    @Volatile
    private var released = false

    init {
        attachEvents(primary)
        attachEvents(secondary)
        scope.launch {
            playbackSettingsRepository.observeSettings().collect { settings ->
                playbackSettings = settings.normalized()
                primary.applyVolume()
                secondary.applyVolume()
                applyEqualizer(primary)
                applyEqualizer(secondary)
            }
        }
        scope.launch {
            val checkpoint = try {
                playbackCheckpointRepository.getCheckpoint()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                return@launch
            }
            if (hasUserPlaybackChanges) return@launch
            queue = checkpoint.queue
            currentIndex = checkpoint.currentIndex
            currentTrack = queue.getOrNull(currentIndex)
            repeatMode = checkpoint.repeatMode
            shuffleEnabled = checkpoint.shuffleEnabled
            restoredPositionPendingMs = checkpoint.positionMs.takeIf { currentTrack != null && it > 0L }
            queueNavigator.replaceQueue(queue.size, currentIndex, shuffleEnabled)
            publishQueueSnapshot()
            publish()
        }
        progressJob = scope.launch {
            while (isActive) {
                delay(PROGRESS_INTERVAL_MS)
                updateCrossfade()
                publish()
            }
        }
    }

    // ---------------------------------------------------------------- API pública (hilo de UI)

    override fun updateQueue(tracks: List<PlaybackRequestTrack>) = post { doUpdateQueue(tracks) }

    override fun appendQueue(tracks: List<PlaybackRequestTrack>) = post {
        val existing = queue.mapTo(mutableSetOf()) { it.providerId to it.id }
        val additions = tracks.filter { (it.providerId to it.id) !in existing }
        if (additions.isEmpty()) return@post
        hasUserPlaybackChanges = true
        val previousCount = queue.size
        queue = queue + additions
        queueNavigator.append(previousCount, additions.size, shuffleEnabled)
        publishQueueSnapshot()
        publish()
    }

    override fun playTrack(track: PlaybackRequestTrack) = post {
        hasUserPlaybackChanges = true
        restoredPositionPendingMs = null
        playTrackAt(track, queue.indexOfFirst { it.sameTrack(track) })
    }

    override fun playQueueItem(index: Int) = post { doPlayQueueItem(index) }

    override fun playQueue(tracks: List<PlaybackRequestTrack>, startIndex: Int) = post {
        hasUserPlaybackChanges = true
        doUpdateQueue(tracks)
        queueNavigator.replaceQueue(queue.size, startIndex, shuffleEnabled)
        doPlayQueueItem(startIndex)
    }

    override fun togglePlayPause() = post {
        if (mutableSnapshot.value.shouldPauseOnToggle()) doPause() else doPlay()
    }

    override fun play() = post { doPlay() }

    override fun pause() = post { doPause() }

    override fun seekTo(positionMs: Long) = post {
        hasUserPlaybackChanges = true
        val duration = durationMs() ?: return@post
        stopCrossfade(clearPrepared = true)
        if (active.loaded) active.player.controls().setTime(positionMs.coerceIn(0L, duration))
        publish()
    }

    override fun requestSkip(forward: Boolean) = post { doRequestSkip(forward) }

    override fun moveQueueItem(fromIndex: Int, toIndex: Int) = post {
        val order = moveQueueIndices(queue.indices.toList(), fromIndex, toIndex)
        if (order == queue.indices.toList()) return@post
        hasUserPlaybackChanges = true
        val oldCurrentIndex = currentIndex
        queue = order.map(queue::get)
        currentIndex = order.indexOf(oldCurrentIndex).takeIf { oldCurrentIndex >= 0 } ?: -1
        queueNavigator.move(fromIndex, toIndex, queue.size, shuffleEnabled)
        publishQueueSnapshot()
        publish()
    }

    override fun removeQueueItem(index: Int) = post {
        if (index !in queue.indices) return@post
        hasUserPlaybackChanges = true
        val removedCurrent = index == currentIndex
        queue = queue.toMutableList().apply { removeAt(index) }
        queueNavigator.remove(index, queue.size, shuffleEnabled)
        if (removedCurrent) {
            if (queue.isEmpty()) {
                resolveJob?.cancel()
                generation += 1L
                stopCrossfade(clearPrepared = true)
                active.clear()
                standby.clear()
                currentTrack = null
                currentIndex = -1
                phase = PlaybackPhase.IDLE
                shouldPlayAfterResolve = false
                startupTimeoutJob?.cancel()
                startupTimeoutJob = null
                errorMessage = null
                publishQueueSnapshot()
                publish()
            } else {
                doPlayQueueItem(index.coerceAtMost(queue.lastIndex))
            }
            return@post
        }
        if (index < currentIndex) currentIndex -= 1
        publishQueueSnapshot()
        publish()
    }

    override fun removeQueueItemsAfterCurrent() = post {
        val retainedCount = (currentIndex + 1).coerceAtLeast(0)
        if (retainedCount >= queue.size) return@post
        hasUserPlaybackChanges = true
        queue = queue.take(retainedCount)
        queueNavigator.truncate(retainedCount, shuffleEnabled)
        publishQueueSnapshot()
        publish()
    }

    override fun setRepeatMode(mode: PlaybackRepeatMode) = post {
        hasUserPlaybackChanges = true
        repeatMode = mode
        publish()
    }

    override fun setShuffleEnabled(enabled: Boolean) = post {
        if (shuffleEnabled == enabled) return@post
        hasUserPlaybackChanges = true
        shuffleEnabled = enabled
        queueNavigator.setShuffleEnabled(enabled, queue.size, currentIndex)
        publish()
    }

    override fun release() {
        post { doRelease() }
    }

    /** Cierre ordenado al salir: guarda el checkpoint final y libera los dos decks. */
    suspend fun shutdown() {
        if (released) return
        withContext(playerDispatcher) { doRelease() }
    }

    // ---------------------------------------------------------------- lógica (hilo convx-player)

    private fun post(block: () -> Unit) {
        if (released) return
        scope.launch { if (!released) block() }
    }

    private fun doUpdateQueue(tracks: List<PlaybackRequestTrack>) {
        if (queue == tracks) return
        hasUserPlaybackChanges = true
        val current = currentTrack
        queue = tracks
        currentIndex = current?.let { track -> queue.indexOfFirst { it.sameTrack(track) } } ?: -1
        queueNavigator.replaceQueue(queue.size, currentIndex, shuffleEnabled)
        publishQueueSnapshot()
        publish()
    }

    private fun doPlayQueueItem(index: Int) {
        queue.getOrNull(index)?.let { track ->
            hasUserPlaybackChanges = true
            restoredPositionPendingMs = null
            playTrackAt(track, index)
        }
    }

    private fun doRequestSkip(forward: Boolean) {
        val nextIndex = queueNavigator.nextIndex(
            currentIndex = currentIndex,
            itemCount = queue.size,
            forward = forward,
            repeatMode = repeatMode,
            shuffleEnabled = shuffleEnabled,
        ) ?: return
        doPlayQueueItem(nextIndex)
    }

    private fun doPlay() {
        val track = currentTrack ?: return
        hasUserPlaybackChanges = true
        if (phase == PlaybackPhase.IDLE || phase == PlaybackPhase.ENDED || errorMessage != null) {
            playTrackAt(track, currentIndex)
        } else {
            shouldPlayAfterResolve = true
            errorMessage = null
            if (active.loaded) active.player.controls().setPause(false)
            if (crossfadeJob != null && standby.loaded) standby.player.controls().setPause(false)
            publish()
        }
    }

    private fun doPause() {
        hasUserPlaybackChanges = true
        shouldPlayAfterResolve = false
        if (active.loaded) active.player.controls().setPause(true)
        if (crossfadeJob != null && standby.loaded) standby.player.controls().setPause(true)
        publish()
        persistCheckpoint(force = true)
    }

    private fun playTrackAt(track: PlaybackRequestTrack, requestedIndex: Int) {
        if (track.providerId != YOUTUBE_MUSIC_PROVIDER && !isModuleProvider(track.providerId)) {
            fail("Este proveedor de música todavía no funciona en la versión de escritorio.")
            return
        }
        resolveJob?.cancel()
        generation += 1
        val requestGeneration = generation
        val previousIndex = currentIndex
        currentTrack = track
        currentIndex = requestedIndex.takeIf { queue.getOrNull(it)?.sameTrack(track) == true }
            ?: queue.indexOfFirst { it.sameTrack(track) }
        queueNavigator.trackSelected(currentIndex, previousIndex, queue.size, shuffleEnabled)
        phase = PlaybackPhase.BUFFERING
        errorMessage = null
        stopCrossfade(clearPrepared = true)
        active.clear()
        standby.clear()
        shouldPlayAfterResolve = true
        publishQueueSnapshot()
        publish()

        startupTimeoutJob?.cancel()
        startupTimeoutJob = scope.launch {
            delay(STARTUP_TIMEOUT_MS)
            if (generation == requestGeneration && phase == PlaybackPhase.BUFFERING) {
                generation += 1L
                resolveJob?.cancel()
                fail("Se agotó el tiempo al abrir el audio.")
            }
        }
        resolveJob = scope.launch {
            try {
                val stream = withContext(Dispatchers.IO) {
                    streamResolver.resolve(track).getOrElse { throw it }
                }
                if (generation != requestGeneration) return@launch
                val restoreAt = restoredPositionPendingMs
                active.load(
                    url = stream.url,
                    startPaused = restoreAt != null || !shouldPlayAfterResolve,
                    startAtMs = restoreAt ?: 0L,
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                if (generation == requestGeneration) fail(error.message ?: "No se pudo iniciar la reproducción.")
            }
        }
    }

    // ---------------------------------------------------------------- eventos de VLC

    private fun attachEvents(deck: Deck) {
        deck.player.events().addMediaPlayerEventListener(object : MediaPlayerEventAdapter() {
            override fun playing(mediaPlayer: MediaPlayer) = post { onOpened(deck, playing = true) }
            override fun paused(mediaPlayer: MediaPlayer) = post { onOpened(deck, playing = false) }
            override fun buffering(mediaPlayer: MediaPlayer, newCache: Float) = post {
                if (deck === active && !deck.ready && phase != PlaybackPhase.BUFFERING) {
                    phase = PlaybackPhase.BUFFERING
                    publish()
                }
            }
            override fun finished(mediaPlayer: MediaPlayer) = post { onFinished(deck) }
            override fun error(mediaPlayer: MediaPlayer) = post {
                if (deck === active) fail("VLC no pudo reproducir este audio.") else deck.clear()
            }
            override fun lengthChanged(mediaPlayer: MediaPlayer, newLength: Long) = post {
                if (deck === active) publish()
            }
        })
    }

    private fun onOpened(deck: Deck, playing: Boolean) {
        if (!deck.loaded) return
        deck.ready = true
        if (deck !== active) return
        if (phase == PlaybackPhase.BUFFERING || phase == PlaybackPhase.IDLE) {
            phase = PlaybackPhase.READY
            startupTimeoutJob?.cancel()
            startupTimeoutJob = null
            if (restoredPositionPendingMs != null) {
                restoredPositionPendingMs = null
                if (shouldPlayAfterResolve && !playing) deck.player.controls().setPause(false)
            }
        }
        publish()
    }

    private fun onFinished(deck: Deck) {
        if (deck !== active) {
            deck.clear()
            return
        }
        if (sleepTimer.onTrackEnded()) {
            shouldPlayAfterResolve = false
            phase = PlaybackPhase.ENDED
            publish()
            return
        }
        if (repeatMode == PlaybackRepeatMode.ONE) {
            deck.player.controls().play()
            return
        }
        shouldPlayAfterResolve = false
        phase = PlaybackPhase.ENDED
        publish()
        doRequestSkip(forward = true)
    }

    // ---------------------------------------------------------------- crossfade / Automix

    private fun updateCrossfade() {
        if (crossfadeJob != null) return
        val target = createCrossfadeTarget()
        if (target == null) {
            clearCrossfadePreload()
            return
        }
        if (crossfadePreloadKey != target.key) {
            crossfadePreloadJob?.cancel()
            crossfadePreloadKey = target.key
            val targetDeck = standby
            targetDeck.clear()
            crossfadePreloadJob = scope.launch {
                try {
                    val stream = withContext(Dispatchers.IO) {
                        streamResolver.resolve(target.incoming).getOrElse { throw it }
                    }
                    if (!isCrossfadeTargetCurrent(target) || standby !== targetDeck) return@launch
                    targetDeck.gain = 0f
                    targetDeck.load(
                        url = stream.url,
                        startPaused = true,
                        startAtMs = target.incomingCuePositionMs,
                        rate = target.incomingPlaybackRate,
                    )
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    if (standby === targetDeck) targetDeck.clear()
                }
            }
        }
        if (active.isPlaying && active.positionMs >= target.startAtMs && standby.ready) {
            startCrossfade(target)
        }
    }

    private fun createCrossfadeTarget(): CrossfadeTarget? {
        if (repeatMode == PlaybackRepeatMode.ONE || sleepTimer.state.value.pauseWhenTrackEnds) return null
        val outgoing = currentTrack ?: return null
        val outgoingDurationMs = durationMs() ?: return null
        val incomingIndex = queueNavigator.nextIndex(
            currentIndex = currentIndex,
            itemCount = queue.size,
            forward = true,
            repeatMode = repeatMode,
            shuffleEnabled = shuffleEnabled,
        ) ?: return null
        if (incomingIndex == currentIndex) return null
        val incoming = queue.getOrNull(incomingIndex) ?: return null
        val outgoingIdentity = outgoing.analysisIdentity
        val incomingIdentity = incoming.analysisIdentity
        trackAnalysisCache.preload(outgoingIdentity)
        trackAnalysisCache.preload(incomingIdentity)
        val positionMs = active.positionMs
        val window = planPlaybackTransitionWindow(
            settings = playbackSettings,
            outgoing = outgoing,
            incoming = incoming,
            currentPositionMs = positionMs,
            outgoingDurationMs = outgoingDurationMs,
            outgoingAnalysis = trackAnalysisCache.analysisFor(outgoingIdentity),
            incomingAnalysis = trackAnalysisCache.analysisFor(incomingIdentity),
        ) ?: return null
        val prepareAtMs = (window.startAtMs - CROSSFADE_PRELOAD_LEAD_MS).coerceAtLeast(0L)
        if (positionMs < prepareAtMs) return null
        return CrossfadeTarget(
            generation = generation,
            outgoing = outgoing,
            incoming = incoming,
            incomingIndex = incomingIndex,
            durationMs = window.durationMs,
            startAtMs = window.startAtMs,
            incomingCuePositionMs = window.incomingCuePositionMs,
            incomingPlaybackRate = window.incomingPlaybackRate,
            transitionStyle = window.style,
            key = "$generation:$incomingIndex:${incoming.providerId}:${incoming.id}:${window.startAtMs}:" +
                "${window.incomingCuePositionMs}:${window.incomingPlaybackRate}:${window.style}",
        )
    }

    private fun startCrossfade(target: CrossfadeTarget) {
        if (crossfadeJob != null || !active.isPlaying || !isCrossfadeTargetCurrent(target)) return
        val outgoing = active
        val incoming = standby
        if (!incoming.ready) return
        active = incoming
        standby = outgoing
        if (!onCrossfadeHandoff(target)) {
            active = outgoing
            standby = incoming
            return
        }
        incoming.gain = 0f
        incoming.player.controls().setPause(false)
        crossfadeJob = scope.launch {
            var elapsedMs = 0L
            while (elapsedMs < target.durationMs && active === incoming && isActive) {
                val progress = CrossfadeEnvelope.progress(elapsedMs, target.durationMs)
                incoming.gain = CrossfadeEnvelope.incomingGain(progress)
                outgoing.gain = CrossfadeEnvelope.outgoingGain(progress)
                if (incoming.isPlaying) elapsedMs = (elapsedMs + CROSSFADE_FRAME_MS).coerceAtMost(target.durationMs)
                delay(CROSSFADE_FRAME_MS)
            }
            if (active === incoming) {
                incoming.gain = 1f
                incoming.player.controls().setRate(1f)
                outgoing.clear()
                crossfadeJob = null
                crossfadePreloadKey = null
            }
        }
    }

    private fun onCrossfadeHandoff(target: CrossfadeTarget): Boolean {
        if (!isCrossfadeTargetCurrent(target)) return false
        val previousIndex = currentIndex
        currentTrack = target.incoming
        currentIndex = target.incomingIndex
        queueNavigator.trackSelected(currentIndex, previousIndex, queue.size, shuffleEnabled)
        crossfadePreloadJob?.cancel()
        crossfadePreloadJob = null
        crossfadePreloadKey = null
        generation += 1L
        phase = PlaybackPhase.READY
        errorMessage = null
        publishQueueSnapshot()
        publish()
        return true
    }

    private fun isCrossfadeTargetCurrent(target: CrossfadeTarget): Boolean =
        generation == target.generation &&
            crossfadePreloadKey == target.key &&
            currentTrack?.sameTrack(target.outgoing) == true &&
            queue.getOrNull(target.incomingIndex)?.sameTrack(target.incoming) == true

    private fun clearCrossfadePreload() {
        if (crossfadePreloadKey == null) return
        crossfadePreloadJob?.cancel()
        crossfadePreloadJob = null
        crossfadePreloadKey = null
        standby.clear()
    }

    private fun stopCrossfade(clearPrepared: Boolean) {
        crossfadeJob?.cancel()
        crossfadeJob = null
        crossfadePreloadJob?.cancel()
        crossfadePreloadJob = null
        crossfadePreloadKey = null
        active.gain = 1f
        standby.gain = 1f
        if (clearPrepared) standby.clear()
    }

    // ---------------------------------------------------------------- ecualizador

    private fun applyEqualizer(deck: Deck) {
        val settings = playbackSettings
        if (!settings.equalizerEnabled || settings.bitPerfectEnabled) {
            deck.player.audio().setEqualizer(null)
            return
        }
        val target = equalizer ?: factory.equalizer().newEqualizer().also { equalizer = it }
        VlcEqualizerMapper.apply(target, factory.equalizer().bands(), settings.equalizerProfile)
        deck.player.audio().setEqualizer(target)
    }

    // ---------------------------------------------------------------- estado publicado

    private fun doRelease() {
        if (released) return
        val finalCheckpoint = currentCheckpoint()
        released = true
        resolveJob?.cancel()
        startupTimeoutJob?.cancel()
        progressJob?.cancel()
        crossfadePreloadJob?.cancel()
        crossfadeJob?.cancel()
        sleepTimer.release()
        primary.release()
        secondary.release()
        scope.launch {
            try {
                checkpointWriter.flush(finalCheckpoint)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Sin canal de error al cerrar: el checkpoint anterior sigue en disco.
            } finally {
                scope.cancel()
                playerExecutor.shutdown()
            }
        }
    }

    private fun fail(message: String) {
        startupTimeoutJob?.cancel()
        startupTimeoutJob = null
        stopCrossfade(clearPrepared = true)
        if (active.loaded) active.player.controls().setPause(true)
        shouldPlayAfterResolve = false
        phase = PlaybackPhase.IDLE
        errorMessage = message
        publish()
    }

    private fun durationMs(): Long? = active.lengthMs ?: currentTrack?.durationMs?.takeIf { it > 0L }

    private fun publish() {
        val track = currentTrack ?: run {
            mutableSnapshot.value = PlaybackSnapshot.EMPTY
            return
        }
        val position = restoredPositionPendingMs ?: active.positionMs
        mutableSnapshot.value = PlaybackSnapshot(
            track = PlaybackTrackSnapshot(
                id = track.id,
                title = track.title,
                artists = track.artists,
                providerId = track.providerId,
                artworkUrl = track.artworkUrl,
            ),
            phase = phase,
            playWhenReady = shouldPlayAfterResolve,
            isPlaying = active.isPlaying,
            positionMs = position,
            durationMs = durationMs(),
            mediaItemIndex = currentIndex,
            mediaItemCount = queue.size,
            repeatMode = repeatMode,
            shuffleEnabled = shuffleEnabled,
            canSkipPrevious = currentIndex > 0 || repeatMode == PlaybackRepeatMode.ALL,
            canSkipNext = currentIndex in queue.indices &&
                (currentIndex < queue.lastIndex || repeatMode == PlaybackRepeatMode.ALL),
            errorMessage = errorMessage,
        )
        persistCheckpoint()
    }

    private fun persistCheckpoint(force: Boolean = false) {
        if (released) return
        checkpointWriter.save(currentCheckpoint(), force = force)
    }

    private fun currentCheckpoint() = PlaybackCheckpoint(
        queue = queue,
        currentIndex = currentIndex,
        positionMs = restoredPositionPendingMs ?: active.positionMs,
        repeatMode = repeatMode,
        shuffleEnabled = shuffleEnabled,
    )

    private fun publishQueueSnapshot() {
        mutableQueueSnapshot.value = PlaybackQueueSnapshot(
            entries = queue.map { track ->
                PlaybackQueueEntry(
                    id = track.id,
                    title = track.title,
                    artists = track.artists,
                    artworkUrl = track.artworkUrl,
                    providerId = track.providerId,
                    durationMs = track.durationMs,
                    origin = track.queueOrigin,
                )
            },
            currentIndex = currentIndex,
        )
    }

    private fun PlaybackRequestTrack.sameTrack(other: PlaybackRequestTrack): Boolean =
        providerId == other.providerId && id == other.id

    /** Un reproductor de VLC con su ganancia de crossfade; el volumen final = ganancia × volumen de ajustes. */
    private inner class Deck(val name: String) {
        val player: MediaPlayer = factory.mediaPlayers().newMediaPlayer()
        var loaded = false
        var ready = false
        var gain = 1f
            set(value) {
                field = value.coerceIn(0f, 1f)
                applyVolume()
            }

        val isPlaying: Boolean get() = loaded && player.status().isPlaying
        val positionMs: Long get() = if (loaded) player.status().time().coerceAtLeast(0L) else 0L
        val lengthMs: Long? get() = if (loaded) player.status().length().takeIf { it > 0L } else null

        fun applyVolume() {
            // Modo silencio para verificaciones automáticas (capturador): -Dconvx.silencio=true
            val muted = System.getProperty("convx.silencio") == "true"
            val volume = if (muted) 0 else (gain * playbackSettings.volume.coerceIn(0f, 1f) * 100f).roundToInt()
            player.audio().setVolume(volume.coerceIn(0, 100))
        }

        fun load(url: String, startPaused: Boolean, startAtMs: Long = 0L, rate: Double = 1.0) {
            val options = buildList {
                addAll(MEDIA_OPTIONS)
                if (startPaused) add(":start-paused")
                if (startAtMs > 0L) add(":start-time=${startAtMs / 1000.0}")
            }
            loaded = true
            ready = false
            player.media().prepare(url, *options.toTypedArray())
            player.controls().setRate(rate.toFloat())
            applyVolume()
            applyEqualizer(this)
            player.controls().play()
        }

        fun clear() {
            if (loaded) player.controls().stop()
            loaded = false
            ready = false
            player.controls().setRate(1f)
            gain = 1f
        }

        fun release() {
            clear()
            player.release()
        }
    }

    private data class CrossfadeTarget(
        val generation: Long,
        val outgoing: PlaybackRequestTrack,
        val incoming: PlaybackRequestTrack,
        val incomingIndex: Int,
        val durationMs: Long,
        val startAtMs: Long,
        val incomingCuePositionMs: Long,
        val incomingPlaybackRate: Double,
        val transitionStyle: TransitionStyle,
        val key: String,
    )

    private companion object {
        const val YOUTUBE_MUSIC_PROVIDER = "youtube_music"
        const val PROGRESS_INTERVAL_MS = 500L
        const val CROSSFADE_FRAME_MS = 50L
        const val CROSSFADE_PRELOAD_LEAD_MS = 8_000L
        const val STARTUP_TIMEOUT_MS = 60_000L
        val MEDIA_OPTIONS = listOf(
            ":no-video",
            ":network-caching=2000",
            ":http-reconnect",
            // Mismas cabeceras que usa el probe de Convx: las URLs de clientes web las esperan.
            ":http-user-agent=Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
            ":http-referrer=https://music.youtube.com/",
        )
    }
}
