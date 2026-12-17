# Convx Desktop (Windows) — guía

Fork personal de [Convx](https://github.com/cosmictaserdev-creator/Convx) (GPL-3.0) con una app de
escritorio para Windows. Usa la misma UI compartida de Convx (`ConvxMusicClientShell`,
`MusicBrowserScreen`, vidrio Liquid Glass) y los mismos módulos KMP (innertube, catálogo, cuenta,
biblioteca, reproducción, add-ons). Solo agrega la capa de Windows en `clients/kmp/desktopHost`.

> Uso personal. Si algún día se distribuye, la GPL-3.0 obliga a publicar el código fuente.

## Usarla

- Abrir: acceso directo **Convx** en el Escritorio o en el menú Inicio
  (`%LOCALAPPDATA%\Programs\Convx\Convx.exe`).
- Cerrar la ventana cierra la app. El ícono junto al reloj tiene Reproducir/Pausar, Siguiente,
  Anterior, Mostrar y Salir.
- Teclas multimedia del teclado (▶‖ ⏭ ⏮ ⏹) funcionan con Convx abierto.
- Temporizador de sueño: luna del reproductor completo (pausa tras N minutos o al terminar la canción).
- **Iniciar sesión** (arriba a la derecha) abre una ventana de Edge/Chrome con un perfil propio de
  Convx en el login de Google. Al llegar a YouTube Music se cierra sola. La sesión queda cifrada con
  DPAPI en `%APPDATA%\Convx\session.bin` y se borran las cookies del perfil del navegador.
- Solo puede haber una instancia abierta a la vez.

Datos: `%APPDATA%\Convx` (bases Room, sesión cifrada, `convx.log`, cache de ejs, perfil del
navegador). Actualizar o reinstalar la app no los toca.

## Compilar y actualizar

Requisitos: Windows 10/11 x64, Git, Python 3 y Edge o Chrome (Edge viene con Windows). Gradle baja
solo el JDK 21 (foojay).

```bash
python scripts/desktop/bajar-vlc.py           # VLC 3.0.24 verificado por SHA-256 (una sola vez)
bash scripts/desktop/gradle.sh :desktopHost:createDistributable
python scripts/desktop/instalar.py            # copia a %LOCALAPPDATA%\Programs\Convx + accesos directos
```

`scripts/desktop/gradle.sh` es `gradlew.bat -p clients/kmp … --no-configuration-cache` con menos
ruido. Para desarrollo: `bash scripts/desktop/gradle.sh :desktopHost:run`.

Opciones de `run`: `-PappdataPrueba` (datos aislados en `build/appdata-captura`), `-Pfps` (contador
de FPS de Skiko), `-PrenderApi=OPENGL|DIRECT3D|SOFTWARE_FAST`, `-Psilencio` (volumen 0),
`-Pautoplay=<videoId>` (reproduce al arrancar).

## Cómo funciona

| Pieza | Archivo | Qué hace |
| --- | --- | --- |
| Reproductor | `DesktopPlaybackController.kt` | libVLC (vlcj 4.12.1) con 2 decks: crossfade, cola, checkpoint, sleep timer, EQ (`VlcEqualizerMapper.kt`). |
| PoToken | `DesktopWebPoTokenProvider.kt` | BotGuard en Edge/Chrome invisible por DevTools, con el mismo `po_token.html` de Convx Android. |
| Firma y `n` | `EjsPlayerJsSolver.kt` | yt-dlp/ejs 0.9.0 en un Web Worker del navegador invisible; NewPipe queda de respaldo. |
| Navegador | `navegador/` | Busca Edge/Chrome/Brave, lo abre headless con perfil propio y habla CDP por WebSocket. |
| Login | `InicioSesionGoogle.kt` | Equivalente de `AndroidSignInDialog`: cookie + VISITOR_DATA + DATASYNC_ID. |
| Sesión | `DesktopSecureSessionStore.kt` | Cifrado DPAPI del usuario de Windows. |
| Sistema | `TeclasMultimedia.kt`, `Main.kt`, `Arranque.kt` | `RegisterHotKey`, bandeja, instancia única, log. |

### Por qué hace falta el navegador invisible

Diagnóstico con `diagStream` (diciembre de 2026):

- Sin PoToken, YouTube responde "Sign in to confirm you're not a bot" a casi todos los clientes.
- NewPipe 0.25–0.27 ya no puede descifrar el player actual (firma y `n`).
- El `pot` de streaming ligado al visitorData da 403 pasado el primer MB; ligado al videoId funciona.

Con BotGuard + ejs, el resolver de Convx obtiene URLs que se leen completas. Si no hay navegador
Chromium instalado, la app arranca igual pero solo con los clientes que no necesitan nada de esto.

## Herramientas de verificación

- `:desktopHost:capturaUi -PdatosLimpios` — dibuja la app real fuera de pantalla y ejecuta el guion
  de `desktopHost/build/capturas/guion.txt` (`esperar N`, `foto NOMBRE`, `clic X Y`, `rueda X Y DY`,
  `arrastrar X1 Y1 X2 Y2 [FOTO]`, `escribir TEXTO`, `tecla enter|escape|tab`). Guarda PNGs en
  `build/capturas/`. Corre en silencio. Coordenadas útiles (1280×820): mini reproductor `600 777`;
  en el reproductor completo, crossfade `1006 126`, Automix `1058 126`, ecualizador `1110 126`,
  temporizador `1162 126` y cola `1214 126`.
- `:desktopHost:diagStream -Pids=ID1,ID2` — prueba clientes de YouTube, firma, `n`, PoToken y el
  resolver completo.
- `:desktopHost:runSpike01 -Pq="canción"` — prueba mínima de sonido.

## Cambios fuera de `desktopHost`

Todo lo de Windows vive en `clients/kmp/desktopHost` y en archivos `desktopMain`. Las excepciones son:

- `core/innertube/src/desktopMain/.../InnertubePlatform.desktop.kt`: motor CIO y gancho del solver ejs.
- `clients/kmp/gradle/libs.versions.toml`: NewPipeExtractor 0.25.2 → 0.27.1.
- `feature/catalog/presentation/.../MusicBrowserScreen.kt` y
  `feature/playback/presentation/.../PlaybackSleepTimerSheet.kt`: la capa que captura el vidrio ya no
  contiene a quien la dibuja (mini reproductor y slider del temporizador). En Skia ese elemento se
  capturaba a sí mismo: el render se colgaba o la app moría por desbordamiento de pila
  (`0xC00000FD`). En Android se ve igual. Regla para cambios futuros: `layerBackdrop(x)` nunca debe
  envolver a un componente que use `x` como backdrop.
- `clients/kmp/settings.gradle.kts`: `include(":desktopHost")` y el resolver de toolchains.

El `.gitignore` de upstream ignora `*.md` y `scripts/`, así que los archivos de `docs/desktop` y
`scripts/desktop` se agregan con `git add -f`.

## Pendiente o por probar a mano

- Probar el login con una cuenta real de Google.
- Discord Rich Presence, Last.fm y descargas offline solo existen en la app Android (`:app`), no
  en los módulos KMP compartidos, así que no están en desktop. De Listen Together en KMP solo está el
  protocolo, sin pantalla.
- Fusionar cambios de upstream: base congelada en `00377fe` (tag `base-upstream-00377fe`) por la
  rama `refactor/drop-kmp`, que quita KMP.
