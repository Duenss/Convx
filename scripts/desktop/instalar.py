"""Instala (o actualiza) Convx Desktop para el usuario actual, sin instalador ni permisos de admin.

1. Copia la carpeta de createDistributable a %LOCALAPPDATA%\\Programs\\Convx (Convx.exe + JRE + VLC).
2. Crea los accesos directos "Convx" en el Escritorio y en el menú Inicio.

Los datos (biblioteca, sesión cifrada, ajustes) viven aparte en %APPDATA%\\Convx: actualizar no los toca.

Uso (desde la raíz del repo, después de ./gradlew -p clients/kmp :desktopHost:createDistributable):
    python scripts/desktop/instalar.py
"""
from __future__ import annotations

import os
import shutil
import stat
import subprocess
import sys
import time
from pathlib import Path

RAIZ = Path(__file__).resolve().parents[2]
ORIGEN = RAIZ / "clients/kmp/desktopHost/build/compose/binaries/main/app/Convx"
DESTINO = Path(os.environ["LOCALAPPDATA"]) / "Programs" / "Convx"


def convx_abierto() -> bool:
    salida = subprocess.run(
        ["tasklist", "/FI", "IMAGENAME eq Convx.exe", "/NH"], capture_output=True, text=True, errors="replace"
    ).stdout
    return "Convx.exe" in salida


def _quitar_solo_lectura(funcion, ruta, _error) -> None:
    # jpackage deja Convx.exe como solo lectura y rmtree no puede borrarlo en Windows.
    os.chmod(ruta, stat.S_IWRITE)
    funcion(ruta)


def borrar_carpeta(ruta: Path) -> None:
    if sys.version_info >= (3, 12):
        shutil.rmtree(ruta, onexc=_quitar_solo_lectura)
    else:
        shutil.rmtree(ruta, onerror=_quitar_solo_lectura)


def crear_acceso(carpeta_ps: str, exe: Path) -> str:
    script = (
        f"$d = {carpeta_ps}; "
        "if (-not (Test-Path $d)) { New-Item -ItemType Directory -Path $d | Out-Null }; "
        "$s = (New-Object -ComObject WScript.Shell).CreateShortcut((Join-Path $d 'Convx.lnk')); "
        f"$s.TargetPath = '{exe}'; "
        f"$s.WorkingDirectory = '{exe.parent}'; "
        f"$s.IconLocation = '{exe},0'; "
        "$s.Description = 'Convx Desktop - YouTube Music'; "
        "$s.Save(); "
        "Join-Path $d 'Convx.lnk'"
    )
    r = subprocess.run(
        ["powershell", "-NoProfile", "-NonInteractive", "-Command", script], capture_output=True, text=True, errors="replace"
    )
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip() or "PowerShell falló")
    return r.stdout.strip()


def main() -> int:
    if not (ORIGEN / "Convx.exe").is_file():
        print(f"No encuentro {ORIGEN / 'Convx.exe'}. Primero: ./gradlew -p clients/kmp :desktopHost:createDistributable")
        return 1
    if convx_abierto():
        print("Convx está abierto: ciérralo (también desde el ícono junto al reloj) y vuelve a correr esto.")
        return 1

    print(f"Copiando {ORIGEN}\n      -> {DESTINO}")
    if DESTINO.exists():
        for intento in range(5):
            try:
                borrar_carpeta(DESTINO)
                break
            except PermissionError:
                time.sleep(1.5)
        else:
            print("No pude borrar la versión anterior (¿algún archivo abierto?).")
            return 1
    shutil.copytree(ORIGEN, DESTINO)
    exe = DESTINO / "Convx.exe"
    tam = sum(f.stat().st_size for f in DESTINO.rglob("*") if f.is_file())
    print(f"Copiado: {tam / 1_048_576:.0f} MB")

    escritorio = crear_acceso("[Environment]::GetFolderPath('Desktop')", exe)
    inicio = crear_acceso("(Join-Path ([Environment]::GetFolderPath('Programs')) 'Convx')", exe)
    print(f"Acceso directo: {escritorio}")
    print(f"Menú Inicio:    {inicio}")
    print(f"Listo. Abre Convx desde el Escritorio o ejecuta: {exe}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
