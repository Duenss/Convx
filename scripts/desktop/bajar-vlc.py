"""Baja VLC 3.0.24 (win64) de VideoLAN, verifica su SHA-256 oficial y lo descomprime en
clients/kmp/desktopHost/appResources/windows/vlc (carpeta ignorada por git).

Uso (desde la raíz del repo):  python scripts/desktop/bajar-vlc.py
"""
import hashlib
import os
import shutil
import sys
import tempfile
import urllib.request
import zipfile

VERSION = "3.0.24"
BASE = f"https://download.videolan.org/pub/videolan/vlc/{VERSION}/win64/vlc-{VERSION}-win64.zip"
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DEST = os.path.join(ROOT, "clients", "kmp", "desktopHost", "appResources", "windows", "vlc")


def main() -> int:
    if os.path.exists(os.path.join(DEST, "libvlc.dll")):
        print(f"VLC ya está en {DEST}")
        return 0
    expected = urllib.request.urlopen(BASE + ".sha256", timeout=60).read().decode().split()[0].lower()
    tmp = os.path.join(tempfile.gettempdir(), f"vlc-{VERSION}-win64.zip")
    print(f"Bajando {BASE} ...", flush=True)
    with urllib.request.urlopen(BASE, timeout=120) as r, open(tmp, "wb") as f:
        total = int(r.headers.get("Content-Length", 0))
        done = 0
        while chunk := r.read(1 << 20):
            f.write(chunk)
            done += len(chunk)
            print(f"  {done >> 20} / {total >> 20} MB", flush=True)
    digest = hashlib.sha256(open(tmp, "rb").read()).hexdigest()
    if digest != expected:
        print(f"SHA-256 NO coincide: {digest} != {expected}")
        return 1
    print("SHA-256 verificado contra VideoLAN.")
    shutil.rmtree(DEST, ignore_errors=True)
    with zipfile.ZipFile(tmp) as z:
        for m in z.infolist():
            rel = m.filename.split("/", 1)[1] if "/" in m.filename else ""
            if not rel:
                continue
            out = os.path.join(DEST, rel)
            if m.is_dir():
                os.makedirs(out, exist_ok=True)
                continue
            os.makedirs(os.path.dirname(out), exist_ok=True)
            with z.open(m) as src, open(out, "wb") as dst:
                shutil.copyfileobj(src, dst)
    print(f"VLC {VERSION} listo en {DEST}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
