# Spike 001 — ¿Suena YouTube Music en Windows con el código de Convx?

**Fecha:** 16/12/2026 · **Código:** `clients/kmp/desktopHost/src/desktopMain/kotlin/spike/Spike01Sonido.kt`
**Comando:** `gradlew.bat -p clients/kmp :desktopHost:runSpike01 [-Pq="artista canción"]`

## Pregunta
Dado el InnerTube de Convx (`core/innertube`, `desktopMain` con NewPipeExtractor v0.25.2) y libVLC 3.0.24 vía vlcj 4.12.1:
cuando busco una canción y resuelvo su stream con `InnertubeAudioStreamResolver`, ¿VLC la reproduce en Windows, avanza y permite saltar (seek)?

## Resultado (salida real)
```
libVLC encontrado: true (jna.library.path=...\desktopHost\appResources\windows\vlc)
Encontrado en 3827 ms: Solo Otra Vez - Grupo 5 (A2aYszrp5ug)
Stream resuelto en 983 ms: audio/mp4; codecs="mp4a.40.2", 129 kbps, duración 232187 ms
Host del stream: rr3---sn-ja5gv2x-aphee.googlevideo.com
play() aceptado: true
posición 650 ms | sonando=true | largo=232188 ms
... (11 líneas, +1000 ms cada una)
tras seek a 60000 ms: 62559 ms
VEREDICTO: VALIDADO (avanzó 11/11 segundos, seek ok)
```

## Verdict: VALIDATED

### Qué funcionó
- Búsqueda y resolución de streams 100 % con el código de Convx, **sin PoToken** (el resolver eligió AAC itag 140).
- libVLC empaquetado (no instalado) se encontró por `jna.library.path`; no hace falta VLC en el sistema.
- El seek cae a ±2.5 s del objetivo (VLC salta al keyframe más cercano), suficiente para la barra de progreso.

### Qué no funcionó / pendiente
- La primera búsqueda tarda ~3.8 s en frío (arranque de Ktor/NewPipe); las siguientes son más rápidas.
- La búsqueda "Gian Marco Te mueves tu" devolvió primero otra canción: es el orden de YouTube Music, no un error del host.

### Sorpresas
- Toda la parte multiplataforma de Convx (21 módulos) compila en Windows sin tocar una línea.

### Recomendación para el build real
- `DesktopPlaybackController` usa el mismo camino (resolver → `media().prepare` → `play`), con opciones `:network-caching=2000` y `:http-reconnect`.
- PoToken (KCEF) queda como plan B: solo si aparecen 403 con el uso diario.
