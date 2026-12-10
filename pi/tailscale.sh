#!/bin/bash
# =============================================================
#  BEENest – modem LTE (SIMCom SIM7600, USB 1e0e:9001), czas z internetu i Tailscale
#  (można uruchamiać wielokrotnie)
#
#    sudo bash pi/tailscale.sh                    APN dobrany sam według karty SIM
#    sudo bash pi/tailscale.sh --apn internet     własny APN (gdy samo dobranie zawiedzie)
#    sudo bash pi/tailscale.sh --pin 1234         karta SIM z PIN-em
#
#  Potrzebny internet do pobrania programów (pierwsze uruchomienie): LAN albo kabel z laptopa
#  z udostępnianiem połączenia. Później ul łączy się sam przez modem.
#
#  Na końcu skrypt pokazuje kod QR i adres logowania Tailscale (tylko za pierwszym razem):
#  zeskanuj go telefonem z aplikacją Tailscale i zaloguj się na swoje konto – ul pojawi się
#  w aplikacji jako „beenest”, a panel będzie pod http://beenest (albo adresem 100.x.y.z).
# =============================================================
set -euo pipefail

[ "$(id -u)" = 0 ] || { echo "Uruchom przez sudo: sudo bash $0 $*"; exit 1; }

USER_NAME=${SUDO_USER:-beenest}
MODEM_CON=modem-lte          # nazwa połączenia w NetworkManagerze
TS_NAME=beenest              # nazwa ula w aplikacji Tailscale
APN=""
PIN=""
while [ $# -gt 0 ]; do
    case "$1" in
        --apn) APN=$2; shift 2 ;;
        --pin) PIN=$2; shift 2 ;;
        *) echo "Nieznana opcja: $1"; exit 1 ;;
    esac
done

say() { echo; echo "== $*"; }

# ---------------------------------------------------------------------------
say "Programy: ModemManager, narzędzia QMI, baza operatorów, Tailscale"
CODENAME=$(. /etc/os-release && echo "$VERSION_CODENAME")    # trixie
KEYRING=/usr/share/keyrings/tailscale-archive-keyring.gpg
if [ ! -s "$KEYRING" ] || [ ! -s /etc/apt/sources.list.d/tailscale.list ]; then
    curl -fsSL "https://pkgs.tailscale.com/stable/debian/$CODENAME.noarmor.gpg" -o "$KEYRING"
    curl -fsSL "https://pkgs.tailscale.com/stable/debian/$CODENAME.tailscale-keyring.list" \
        -o /etc/apt/sources.list.d/tailscale.list
fi
apt-get update
DEBIAN_FRONTEND=noninteractive apt-get install -y \
    modemmanager libqmi-utils mobile-broadband-provider-info usb-modeswitch tailscale

# ModemManager nie może zaczepiać kabla VE.Direct (FTDI) – to też port szeregowy USB
cat > /etc/udev/rules.d/77-beenest-mm-ignore.rules <<'EOF'
# BEENest: kabel Victron VE.Direct to nie modem – ModemManager ma go nie sprawdzać
ATTRS{idVendor}=="0403", ATTRS{idProduct}=="6015", ENV{ID_MM_DEVICE_IGNORE}="1"
EOF
udevadm control --reload-rules
# Modem był wpięty, zanim ModemManager (i jego reguły udev) się pojawił – bez ponownego „wpięcia”
# urządzenia nie mają znacznika ID_MM_CANDIDATE i ModemManager ich nie widzi
udevadm trigger --action=add --subsystem-match=tty --subsystem-match=usbmisc --subsystem-match=net
udevadm settle

systemctl enable ModemManager
systemctl restart ModemManager

# ---------------------------------------------------------------------------
say "Modem LTE"
MODEM=""
for i in $(seq 1 30); do     # ModemManager potrzebuje kilkunastu sekund na rozpoznanie modemu
    MODEM=$(mmcli -L 2>/dev/null | grep -o '/org/freedesktop/ModemManager1/Modem/[0-9]*' | head -1 || true)
    [ -n "$MODEM" ] && break
    sleep 2
done
if [ -z "$MODEM" ]; then
    echo "UWAGA: ModemManager nie widzi modemu (lsusb powinno pokazać 1e0e:9001). Połączenie i tak"
    echo "zostanie założone – wstanie samo, gdy modem się pojawi."
else
    mmcli -m "$MODEM" | grep -E 'manufacturer|model|state|signal quality|operator name|SIM' || true
fi

nmcli -t -f NAME con show | grep -qx "$MODEM_CON" || nmcli con add type gsm con-name "$MODEM_CON" ifname '*'
if [ -n "$APN" ]; then
    nmcli con modify "$MODEM_CON" gsm.auto-config no gsm.apn "$APN"
else
    # APN, użytkownik i hasło z bazy operatorów (mobile-broadband-provider-info) według karty SIM
    nmcli con modify "$MODEM_CON" gsm.auto-config yes gsm.apn ""
fi
[ -n "$PIN" ] && nmcli con modify "$MODEM_CON" gsm.pin "$PIN" gsm.pin-flags 0
# Metryka 700: gdy jest LAN (eth0, metryka 100), to on zostaje trasą domyślną; modem tylko jako zapas
# i jedyne łącze w terenie. Ponawianie bez końca – po zaniku zasięgu łączy się samo.
nmcli con modify "$MODEM_CON" connection.autoconnect yes connection.autoconnect-retries 0 \
    ipv4.route-metric 700 ipv6.route-metric 700 ipv6.method auto
nmcli con up "$MODEM_CON" || echo "UWAGA: modem się nie połączył – sprawdź: mmcli -m 0 oraz nmcli dev"

# ---------------------------------------------------------------------------
say "Czas z serwerów czasu przy każdym starcie"
mkdir -p /etc/systemd/timesyncd.conf.d
cat > /etc/systemd/timesyncd.conf.d/beenest.conf <<'EOF'
# BEENest: Pi nie ma podtrzymania zegara (RTC bez baterii) – czas z internetu zaraz po połączeniu
[Time]
NTP=tempus1.gum.gov.pl tempus2.gum.gov.pl pl.pool.ntp.org
FallbackNTP=time.google.com time.cloudflare.com 0.debian.pool.ntp.org
EOF
timedatectl set-ntp true
# Po każdym nowym połączeniu (modem, LAN) od razu nowa próba – bez czekania na kolejne odpytanie
cat > /etc/NetworkManager/dispatcher.d/90-beenest-time <<'EOF'
#!/bin/sh
# BEENest: po wstaniu łącza od razu pobierz czas z serwera czasu
case "$2" in
    up|connectivity-change) systemctl restart systemd-timesyncd ;;
esac
EOF
chmod 755 /etc/NetworkManager/dispatcher.d/90-beenest-time
systemctl restart systemd-timesyncd

# ---------------------------------------------------------------------------
say "Tailscale"
systemctl enable --now tailscaled
# --operator: użytkownik $USER_NAME może sprawdzać stan (tailscale status) bez sudo
# --accept-dns=false: Pi samo jest serwerem DNS hotspotu, nie zmieniamy mu resolv.conf
if tailscale status >/dev/null 2>&1; then
    tailscale set --hostname="$TS_NAME" --operator="$USER_NAME" --accept-dns=false
    echo "Tailscale już zalogowany:"
    tailscale status | head -5
else
    echo "Zeskanuj kod telefonem (aplikacja Tailscale albo aparat) i zaloguj się na swoje konto."
    echo "Skrypt poczeka, aż ul zostanie dodany."
    tailscale up --qr --hostname="$TS_NAME" --operator="$USER_NAME" --accept-dns=false
fi

say "Gotowe"
echo "Adres ula w Tailscale: $(tailscale ip -4 2>/dev/null || echo '—')"
echo "Panel z telefonu w Tailscale: http://$TS_NAME  (albo http://$(tailscale ip -4 2>/dev/null || echo '100.x.y.z'))"
echo "Stan: nmcli dev | mmcli -m 0 | timedatectl | tailscale status"
