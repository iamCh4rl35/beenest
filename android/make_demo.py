"""
Tryb demonstracyjny aplikacji: ta sama strona co na ulu, zapisana w zasobach aplikacji.

    python3 android/make_demo.py        (woła go samo budowanie – zadanie makeDemo w app/build.gradle.kts)

Renderuje main.html z ustawieniami domyślnymi (administrator, bez zabezpieczeń, motyw Material You) i dokłada
static/demo.js, który odpowiada na zapytania /api/... losowymi danymi. Wynik: android/app/src/main/assets/demo/
(index.html + pliki ze static/ bez beenest.apk). Aplikacja serwuje je pod http://demo.beenest/ (MainActivity).
"""
import os
import shutil
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "android", "app", "src", "main", "assets", "demo")
sys.path.insert(0, ROOT)
os.chdir(ROOT)

import app as beenest  # noqa: E402

settings = {k: d for k, (d, _) in beenest.SERVER_SETTINGS.items()}
settings.update({k: d for k, (d, _) in beenest.DEVICE_SETTINGS.items()})
settings["theme"] = "material-you"
auth = {"code": 0, "decided": None, "device": {"name": "Demo", "remembered": True}, "display": False, "level": "admin",
        "lockout": 0.0, "no_security": True, "pin_length": 6, "pin_set": True, "request": None, "via": "no-security"}

with beenest.app.test_request_context("/"):
    html = beenest.render_template(
        "main.html", look_css=beenest.look_css(), auth=auth, app=True,
        device={"settings": settings, "known": True, "network_name": None, "transfer": None, "apk": None})

# demo.js zaraz po ustawieniach z serwera, przed app.js
marker = "<script src=\"/static/qr.js\"></script>"
assert marker in html, "w main.html zmieniło się wczytywanie skryptów – popraw make_demo.py"
html = html.replace(marker, "<script src=\"/static/demo.js\"></script>\n  " + marker)

if os.path.isdir(OUT):
    shutil.rmtree(OUT)
shutil.copytree(os.path.join(ROOT, "static"), os.path.join(OUT, "static"),
                ignore=shutil.ignore_patterns("beenest.apk", "manifest.webmanifest"))
with open(os.path.join(OUT, "index.html"), "w", encoding="utf-8") as f:
    f.write(html)
print(f"tryb demonstracyjny: {OUT}")
