# Revisión de seguridad (solo lectura) — Convx Desktop

Fecha: 16/12/2026 · Base: upstream `00377fe` · Alcance: los 24 módulos KMP que usa `clients/kmp/desktopHost`
(solo `commonMain`/`jvmMain`/`desktopMain`; `androidMain`/`iosMain`/tests quedan fuera porque no entran al `.exe`).

## Veredicto
**Apto para uso personal.** Sin telemetría, sin actualizador, sin ejecución de procesos y sin carga de código nativo o JVM dinámico.
El único código de terceros en tiempo de ejecución son los add-ons, en un sandbox de JavaScript (ver abajo).

## Qué se buscó y qué salió

| Búsqueda | Resultado |
|---|---|
| Telemetría / analítica (Firebase, Crashlytics, Sentry, Mixpanel, Amplitude, PostHog, Bugsnag) | **Nada.** Las 17 coincidencias de "amplitude" son matemática del ecualizador (`EqualizerBiquadFilter.kt`). |
| Ejecución de procesos (`ProcessBuilder`, `Runtime.exec`) | **Nada.** |
| Actualizador / chequeo de versiones | **Nada** en los módulos KMP. `tools/publish_updater_metadata.py` es del app Android y no entra al `.exe`. |
| Carga de código (`ClassLoader`, `ScriptEngine`, `eval`) | Solo **QuickJS** en `modules-runtime` (add-ons). El `eval(...)` de `hig/CupertinoTopBars.kt` es un shader SkSL, no ejecución de código. |

## A dónde se conecta (dominios fijos en el código)
- **YouTube Music:** `music.youtube.com`, `www.youtube.com`, `s.youtube.com` (este último registra las reproducciones en tu historial, igual que la app oficial).
- **Dislikes:** `returnyoutubedislikeapi.com` (tercero; recibe IDs de video).
- **Letras (terceros; reciben título/artista de lo que escuchas):** lrclib.net, musixmatch, kugou, genius, megalobiz, paxsenix, simpmusic, binimum, boidu, atomix, prjktla (workers/vercel), lrc.red, `amp-api.music.apple.com`/`music.apple.com`.
- `github.com`, `gnu.org`, `apache.org`, `material.io`: solo enlaces en comentarios o licencias.

Nada de esto recibe tus cookies de Google: la sesión de YouTube solo viaja a dominios de YouTube (`innertube`).

## Add-ons (QuickJS, `feature/modules/data/.../QuickJsModuleRuntime.kt`)
- Una VM nueva por llamada, límite de 64 MB, 5 s por evaluación y 30 s por llamada. Solo exporta `searchTracks` y `getTrackStreamUrl`.
- APIs expuestas: `console` (no hace nada), `__spine.fetch` (HTTP con método, headers y body), timers, `atob` y `url`. **Sin archivos, sin procesos, sin acceso a la app.**
- **Riesgo real:** `fetch` puede llamar a cualquier URL, incluida tu red local (router, `localhost`). Un add-on malicioso podría hacer peticiones a equipos de tu casa; no podría leer tus archivos.
- **Regla:** instalar solo add-ons de fuentes conocidas. Su lista se guarda en `%APPDATA%\Convx\modules.json` (`DesktopModuleStore`).

## Datos locales
- Bases Room/SQLite y `modules.json` en `%APPDATA%\Convx\`.
- Cookies de la cuenta de Google (Fase 4): cifradas con DPAPI de Windows; nunca en el repo.
