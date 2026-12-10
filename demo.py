"""
Niejawny tryb demo: wymyślone, ale wiarygodne odczyty wszystkich czujników (bez kamery).

Włączenie (przez SSH, bez sudo):   python3 BEENest/app.py --demo
Wyłączenie: tylko ponowne uruchomienie Raspberry – baza demo leży w /dev/shm (pamięć RAM), więc znika sama.

Jak to działa:
  * `--demo` tworzy bazę DEMO_DB z wymyśloną historią (do 6 miesięcy wstecz, co HISTORY_STEP), a jej istnienie
    jest znacznikiem trybu. Serwer sprawdza go przy każdym odczycie – działa po kilku sekundach, bez restartu,
    i przeżywa restart samego serwera.
  * app.py bierze wtedy odczyty z read() i feeder(), a db() wskazuje bazę demo – wykresy, min / maks z 24 godzin
    i zapis historii działają jak zwykle, a prawdziwa data/beenest.db zostaje nietknięta.
  * Wylotek tylko udaje ruch (serwo stoi), brzęczyk milczy. Kamery, zasilanie i zegar działają naprawdę.
  * Strona niczego nie wie – telefony i wyświetlacz dostają te same liczby z /api/data.

Wartości to funkcje czasu: pora roku + cykl dobowy + wolna „pogoda” (suma sinusów o stałych fazach),
więc historia i bieżący odczyt do siebie pasują. Do bieżącego odczytu dochodzi drobny losowy szum.
"""
import contextlib
import math
import os
import pathlib
import random
import sqlite3
import tempfile
import time

_RAM = "/dev/shm" if os.path.isdir("/dev/shm") else tempfile.gettempdir()
DEMO_DB = os.path.join(_RAM, "beenest-demo.db")

HISTORY_STEP = 600          # s – odstęp wymyślonych próbek historii
HISTORY_MAX_MONTHS = 6      # najdłuższy zakres wykresów
FEEDER_CYCLE = 8 * 86400    # s – od napełnienia do napełnienia dokarmiaczki
PANEL_MAX_W = 30            # W – jak w battery_detector_driver.py

_rng = random.Random(2026)  # stałe fazy: te same krzywe w historii i na żywo, także po restarcie serwera


def _waves(*hours):
    return [(2 * math.pi / (h * 3600), _rng.uniform(0, 2 * math.pi)) for h in hours]


_NOISE = {
    "weather": _waves(55, 98, 185, 310),      # ciepłe / zimne okresy (kilka dni)
    "pressure": _waves(41, 79, 146),
    "humidity": _waves(7, 19, 61),
    "fast": _waves(0.7, 2.9, 5.3),            # drobne wahania w ciągu godzin
    "hive": _waves(3.7, 11, 29),
    "bees": _waves(1.3, 4.1, 17),
    "clouds": _waves(2.2, 6.5, 27),
    "load": _waves(0.4, 1.7),
}


def _noise(name, t):
    """Gładki szum w zakresie −1…1 (zwykle ±0,5)."""
    waves = _NOISE[name]
    return sum(math.sin(w * t + p) for w, p in waves) / len(waves)


def _clamp(v, lo, hi):
    return max(lo, min(hi, v))


def active():
    return os.path.exists(DEMO_DB)


def connect():
    """
    Połączenie z bazą demo. mode=rw: gdy plik zniknie między active() a otwarciem, będzie błąd jednego zapytania –
    zwykłe otwarcie założyłoby pusty plik i tryb demo zostałby włączony na bazie bez tabel.
    """
    return sqlite3.connect(pathlib.Path(DEMO_DB).as_uri() + "?mode=rw", uri=True, timeout=10)


def _model(t):
    """Wartości bez szumu losowego w chwili t (sekundy od 1970)."""
    lt = time.localtime(t)
    hour = lt.tm_hour + lt.tm_min / 60
    season = math.cos(2 * math.pi * (lt.tm_yday - 196) / 365.25)    # +1 w połowie lipca, −1 w połowie stycznia
    summer = (season + 1) / 2
    weather = _noise("weather", t)

    # Na zewnątrz: najzimniej nad ranem, najcieplej po 14
    out_mean = 8.5 + 10 * season + 4 * weather
    daily = math.cos(2 * math.pi * (hour - 14.5) / 24)
    out_temp = out_mean + (2.5 + 3 * summer) * daily + 0.4 * _noise("fast", t)
    out_hum = _clamp(77 - 9 * season - 3 * (out_temp - out_mean) + 7 * _noise("humidity", t), 28, 99)
    pressure = 1013 + 10 * _noise("pressure", t) + 0.3 * _noise("fast", t)

    # W ulu: w sezonie czerwiu stałe ~34,5 °C, zimą kłąb (sensor obok kłębu) chłodniej
    brood = _clamp((out_mean - 6) / 8, 0, 1)
    in_temp = (20 + 2 * weather + 0.1 * (out_temp - out_mean)) * (1 - brood) + 34.6 * brood + 0.3 * _noise("hive", t)
    in_hum = _clamp(61 + 6 * (1 - brood) + 4 * _noise("hive", t + 9000), 40, 90)

    # Pszczoły: zimą ciszej i niżej, latem w dzień żywiej (cały czas w strefie „Dobre”)
    day_activity = brood * max(0.0, math.sin(math.pi * (hour - 6) / 14)) if 6 <= hour <= 20 else 0.0
    frequency = 122 + 32 * brood + 14 * day_activity + 10 * _noise("bees", t)
    sound = 36 + 11 * brood + 5 * day_activity + 2.5 * _noise("bees", t + 5000)

    # Akumulator i panel: dzień zimą ~8 h, latem ~16 h
    day_len = 12 + 4.3 * season
    rise = 12.6 - day_len / 2
    sun = max(0.0, math.sin(math.pi * (hour - rise) / day_len)) if rise <= hour <= rise + day_len else 0.0
    clouds = _clamp(0.55 + 0.6 * _noise("clouds", t), 0.15, 1)
    panel = PANEL_MAX_W * (0.35 + 0.6 * summer) * sun * clouds
    soc = _clamp(60 + 28 * summer + 8 * weather + (6 + 4 * summer) * math.cos(2 * math.pi * (hour - 16.5) / 24),
                 8, 100)
    if panel < 0.5:
        state, volts = 0, 11.8 + soc / 100 * 1.05
    elif soc >= 98:
        state, volts = 5, 13.8
    elif soc >= 90:
        state, volts = 4, 14.1
    else:
        state, volts = 3, 11.8 + soc / 100 * 1.05 + 0.25 + panel / PANEL_MAX_W * 0.6

    return {
        "temp_current": in_temp, "temp_humidity": in_hum, "temp_pressure": pressure + 0.4,
        "temp_outside": out_temp, "temp_outside_humidity": out_hum, "temp_outside_pressure": pressure,
        "w_frequency": frequency, "w_sound": sound,
        "b_percent": soc, "b_voltage": volts, "b_current": 0.47 + 0.06 * _noise("load", t),
        "b_panel": panel, "b_panel_percent": min(100.0, panel / PANEL_MAX_W * 100),
        "b_state": float(state), "b_error": 0.0,
    }


def feeder(t):
    """(poziom dokarmiaczki w %, czas ostatniego napełnienia) – jeden czujnik (od 1.1.0): pełny, pod koniec cyklu
    prawie pusty (100 / 15 %), co FEEDER_CYCLE napełnienie."""
    start = t - (t + 3 * 86400) % FEEDER_CYCLE
    part = (t - start) / FEEDER_CYCLE
    level = 100.0 if part < 0.85 else 15.0
    # Trzy czujniki (do wersji 1.0.0): syrop schodził progami
    # level = 100.0 if part < 0.15 else 80.0 if part < 0.5 else 40.0 if part < 0.85 else 15.0
    return level, int(start)


# Drobny szum pomiarowy bieżącego odczytu (odchylenie standardowe)
_JITTER = {"temp_current": 0.04, "temp_outside": 0.05, "temp_humidity": 0.3, "temp_outside_humidity": 0.4,
           "temp_pressure": 0.08, "temp_outside_pressure": 0.08, "w_frequency": 1.5, "w_sound": 0.4,
           "b_voltage": 0.005, "b_current": 0.015}


def read(t, outlet_position):
    """Wszystkie pola czujników (jak read_sensors w app.py) w chwili t."""
    raw = _model(t)
    for key, sd in _JITTER.items():
        raw[key] += random.gauss(0, sd)
    if raw["b_panel"] > 0:
        raw["b_panel"] = max(0.0, raw["b_panel"] + random.gauss(0, 0.15))
        raw["b_panel_percent"] = min(100.0, raw["b_panel"] / PANEL_MAX_W * 100)
    raw["temp_humidity"] = _clamp(raw["temp_humidity"], 0, 100)
    raw["temp_outside_humidity"] = _clamp(raw["temp_outside_humidity"], 0, 100)
    raw["b_updated"] = t
    raw["o_position"] = outlet_position
    raw["f_level"] = feeder(t)[0]
    return raw


def create(history_keys, months):
    """Buduje bazę demo z historią (atomowo przez plik tymczasowy). Zwraca liczbę zapisanych próbek."""
    now = int(time.time())
    first = now - min(months, HISTORY_MAX_MONTHS) * 30 * 86400
    tmp = DEMO_DB + ".tmp"
    with contextlib.suppress(FileNotFoundError):
        os.remove(tmp)
    con = sqlite3.connect(tmp)
    try:
        con.execute("CREATE TABLE kv (key TEXT PRIMARY KEY, value TEXT)")
        con.execute("CREATE TABLE readings (ts INTEGER, key TEXT, value REAL)")
        rows = []
        for ts in range(first - first % HISTORY_STEP, now, HISTORY_STEP):
            values = _model(ts)
            values["f_level"] = feeder(ts)[0]
            rows.extend((ts, k, round(values[k], 3)) for k in history_keys)
        con.executemany("INSERT INTO readings VALUES (?, ?, ?)", rows)
        con.execute("CREATE INDEX idx_readings ON readings (key, ts)")
        con.commit()
    finally:
        con.close()
    os.replace(tmp, DEMO_DB)
    return len(rows)

