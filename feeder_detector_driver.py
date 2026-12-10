"""
Dokarmiaczka: poziom syropu z bezdotykowego czujnika cieczy XKC-Y25-V na ściance zbiornika.

Od wersji 1.1.0 (2026-12-10) zostaje tylko JEDEN czujnik – dolny:
  GPIO17 (pin 11, nakładka IO0) – czujnik przy dnie
Odczyt daje dwa stany: 100 % „Pełny” (czujnik widzi ciecz) albo 15 % „Prawie pusty” (nie widzi).
Pełny = 100 %, więc app.py dalej wykrywa napełnienie (brzęczyk, data) przy przejściu prawie pusty → pełny.

Dawniej (do wersji 1.0.0) trzy czujniki – żeby wrócić, odkomentuj stare wartości poniżej:
  GPIO17 (pin 11) – czujnik nr 1 (dół)
  GPIO27 (pin 13) – czujnik nr 2 (środek)
  GPIO22 (pin 15) – czujnik nr 3 (góra)

Wyjście czujnika (5 V) idzie przez dzielnik 1 kΩ / 2 kΩ, więc na GPIO jest 3,3 V. Dzielnik ściąga też
pin do masy, gdy czujnik milczy; wewnętrzne ściąganie do masy (pd) dodatkowo pilnuje odłączonego przewodu.
Czarny przewód czujnika decyduje, czy wyjście jest wysokie przy cieczy, czy bez niej → LIQUID_IS_HIGH.

Czujniki widzą tylko ciecz (syrop). Ciasta / fondantu przez ściankę nie wykryją.

Data ostatniego napełnienia NIE pochodzi z czujnika: app.py sam ją wykrywa
(gdy poziom nagle wzrośnie) i zapisuje w bazie.
"""

import hardware

KEYS = ("f_level",)

SENSOR_PINS = (17,)                 # jeden czujnik przy dnie (IO0)
LIQUID_IS_HIGH = True               # 2026-12-10: wysoki = ciecz; odpięty czujnik (dzielnik do masy) = brak cieczy
# Trzy czujniki (do wersji 1.0.0):
# SENSOR_PINS = (17, 27, 22)          # od dołu do góry
# LIQUID_IS_HIGH = False              # wyjście odwrócone czarnym przewodem (2026-11-27): wysoki = brak cieczy
LEVEL_PERCENT = (15, 100)           # poziom w %: dolny czujnik nie widzi cieczy / widzi
# Słownie (strona, ustawienie „Słowny stan dokarmiaczki”): Prawie pusty, Pełny
# Trzy czujniki (do wersji 1.0.0):
# LEVEL_PERCENT = (15, 40, 80, 100)   # poziom w %, gdy ciecz widzi: żaden, dolny, środkowy, górny czujnik
# Słownie: Wymaga napełnienia, Połowa zbiornika, Zapas płynu, Pełny

_ready = False


def read() -> dict:
    """
    f_level  – poziom pokarmu w zbiorniku   [%]  (jeden czujnik: 15 / 100; trzy czujniki: 15 / 40 / 80 / 100)
    """
    global _ready
    if hardware.DEMO:
        return {"f_level": 80.0}
    if not _ready:
        hardware.gpio_input(SENSOR_PINS, "pd")
        _ready = True
    levels = hardware.gpio_read(SENSOR_PINS)
    wet = [levels[p] == LIQUID_IS_HIGH for p in SENSOR_PINS]
    # Najwyższy czujnik, który widzi ciecz, wyznacza poziom. Gdy wyższy widzi, a niższy nie,
    # to raczej niższy jest zepsuty / źle przyklejony niż syrop wisi w powietrzu.
    highest = max((i + 1 for i, w in enumerate(wet) if w), default=0)
    return {"f_level": float(LEVEL_PERCENT[highest])}
