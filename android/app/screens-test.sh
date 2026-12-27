#!/bin/bash
# Recorre la pantalla como si llegaran fotos del iPhone, comprueba lo que dice y la captura.
# Uso: screens-test.sh <apk> <carpeta de salida>
set -euo pipefail
apk=$1 out=$2
mkdir -p "$out"
source "$(dirname "$0")/emulator.sh"
photos="$(cd "$(dirname "$0")/../../ios" && pwd)"

shot() { sleep 1; adb exec-out screencap -p > "$out/$1.png"; }
upload() { # archivo, nombre y límite de velocidad
  local key; key=$(printf '%s/L0/001/%s' "$2" "$2" | base64 -w0 | tr '+/' '-_' | tr -d '=')
  curl -sf --limit-rate "${3:-100M}" -T "$1" -H "Authorization: Bearer $token" -H "X-Filename: $2" \
    -H "X-Sha256: $(sha256sum "$1" | cut -d' ' -f1)" "$base/files/$key" >/dev/null || fail "no se pudo enviar $2"
}

adb shell cmd uimode night no
adb install -r "$apk"
adb shell pm grant $package android.permission.POST_NOTIFICATIONS 2>/dev/null || true
open_app
see "Recepción apagada"; shot 01-apagada
adb shell screenrecord --time-limit 50 --bit-rate 4000000 /sdcard/video.mp4 & video=$!

tap "Recibir fotos$"
see "Conecta el iPhone"; shot 02-codigo
see "\d( \d){5}$"; code=$(cut -d' ' -f3- <<< "$node" | tr -d ' ')
responds || fail "el servidor no responde"
token=$(curl -sf -H 'Content-Type: application/json' -d "{\"code\":\"$code\",\"device\":\"prueba\"}" $base/pair | jq -r .token)
see "Lista para recibir"; see "Todavía no llegó"; shot 03-lista

upload "$photos/e2e-photo.png" IMG_0001.PNG
upload "$photos/e2e-edited-seen.jpg" IMG_0002.JPG
head -c 6000000 /dev/urandom > "$out/lento.mov"
upload "$out/lento.mov" IMG_0003.MOV 400k & slow=$!
see "Recibiendo fotos"; see "2 hasta ahora"; shot 04-recibiendo
wait $slow || fail "no llegó el video"
rm "$out/lento.mov"
see "Llegaron 3 fotos y videos"; shot 05-recibidas
wait $video || true
adb pull /sdcard/video.mp4 "$out/video.mp4" >/dev/null || true

# El cristal: el menú se abre desde el botón, y el interruptor cambia una sola vez al tocar la fila o él mismo.
starts_on_boot() { adb shell su 0 cat /data/data/$package/shared_prefs/autostart.xml 2>/dev/null | grep -q 'onBoot" value="true"'; }
adb shell screenrecord --time-limit 25 --bit-rate 6000000 /sdcard/menu.mp4 & video=$!
sleep 2
tap "Opciones$"; see "Encender al iniciar la tablet"; read -r _ y _ <<< "$node"
width=$(adb shell wm size | tail -1 | sed 's/.* //; s/x.*//'); dp=$(adb shell wm density | tail -1 | tr -dc 0-9)
x=$((width - 64 * dp / 160)) # Márgenes y mitad del interruptor.
knob=$((y + 18 * dp / 160))  # Está a la altura del centro de la fila, no del título.
tap "Encender al iniciar la tablet"; sleep 2; starts_on_boot || fail "la fila no lo activó"
adb shell input tap $x "$knob"; sleep 2; ! starts_on_boot || fail "tocar el interruptor no lo desactivó"
adb shell input swipe $x "$knob" $x "$knob" 3000 & sleep 1.5; adb exec-out screencap -p > "$out/06-interruptor.png"; wait $!
sleep 1; starts_on_boot || fail "mantenerlo pulsado no lo activó al soltar"
adb shell input swipe $x "$knob" $((x - 40 * dp / 160)) "$knob" 600; sleep 2; ! starts_on_boot || fail "arrastrarlo no lo desactivó"
adb shell input keyevent BACK
wait $video || true
adb pull /sdcard/menu.mp4 "$out/menu.mp4" >/dev/null || true

tap "Opciones$"; see "Versión $(sed -n 's/^MARKETING_VERSION = //p' "$photos/../version.xcconfig")$"; shot 06-menu
tap "Registro$"; see "3 archivos recibidos"; see "(Hoy|Ayer)$"; see "IMG_0003.MOV"; shot 07-registro
tap "Cerrar$"; sleep 1
[ -z "$(find_node 'Versión ')" ] || fail "el menú cerrado sigue ahí"
tap "Opciones$"; tap "Conectar un iPhone"; see "\d( \d){5}$"; shot 08-conectar-otro
adb shell input keyevent BACK; sleep 1

# Un video cortado sigue donde iba, y la misma foto con otro identificador no se vuelve a pedir.
code_of() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
key_of() { printf '%s' "$1" | base64 -w0 | tr '+/' '-_' | tr -d '='; }
begin() { curl -sf -H "Authorization: Bearer $token" -H 'Content-Type: application/json' -d "{\"key\":\"$1\",\"sha256\":\"$2\"}" $base/begin; }
head -c 3000000 /dev/urandom > "$out/largo.mov"; sum=$(sha256sum "$out/largo.mov" | cut -d' ' -f1)
part() { # desde y hasta
  head -c "$2" "$out/largo.mov" | tail -c +$(($1 + 1)) | code_of -T - -H "Authorization: Bearer $token" -H "X-Filename: IMG_0009.MOV" \
    -H "X-Sha256: $sum" -H "X-Offset: $1" -H "X-Size: 3000000" "$base/files/$(key_of largo/L0/001/IMG_0009.MOV)"
}
[ "$(part 0 1000000)" = 202 ] || fail "no aceptó la primera parte"
adb shell am force-stop $package; open_app; tap "Recibir fotos$"
for _ in $(seq 10); do responds && break; sleep 1; done
begin largo/L0/001/IMG_0009.MOV "$sum" | grep -q '"offset":1000000' || fail "no recuerda lo que llegó antes de cerrarse"
[ "$(part 1000000 3000000)" = 201 ] || fail "no siguió el envío cortado"
begin otro/L0/001/IMG_0009.MOV "$sum" | grep -q '"stored":true' || fail "no reconoció el mismo contenido"
rm "$out/largo.mov"

adb shell cmd uimode night yes; sleep 2
shot 09-oscuro
tap "Opciones$"; shot 10-oscuro-menu
adb shell input keyevent BACK
adb shell svc wifi disable; see "Sin conexión al Wi-Fi"; shot 11-sin-wifi
adb shell svc wifi enable; see "(Llegó|Llegaron|Lista)"
adb shell cmd uimode night no
adb shell wm size 2560x1600; adb shell wm density 320; sleep 3
shot 12-tablet
adb shell wm size reset; adb shell wm density reset; sleep 2
# Letra grande: nada debe quedar cortado.
adb shell settings put system font_scale 1.5; sleep 2; shot 13-letra-grande
tap "Opciones$"; shot 14-letra-grande-menu; adb shell input keyevent BACK
adb shell settings put system font_scale 1.0; sleep 2

# Si el iPhone lleva días sin conectarse, avisa.
adb shell cmd jobscheduler run -f $package 2 >/dev/null; sleep 2
! adb shell dumpsys notification --noredact | grep -q "que el iPhone no se conecta" || fail "avisó antes de tiempo"
adb shell settings put global auto_time 0
adb shell su 0 date "@$(($(adb shell date +%s | tr -d '\r') + 4 * 86400))" >/dev/null
adb shell cmd jobscheduler run -f $package 2 >/dev/null; sleep 3
adb shell dumpsys notification --noredact | grep -q "Hace 4 días que el iPhone no se conecta" || fail "no avisó"
adb shell cmd statusbar expand-notifications; shot 15-aviso; adb shell cmd statusbar collapse
adb shell input keyevent HOME; open_app; see "Hace 4 días que el iPhone"; shot 16-sin-contacto
curl -sf -H "Authorization: Bearer $token" $base/status >/dev/null; sleep 2
! adb shell dumpsys notification --noredact | grep -q "Hace 4 días que el iPhone" || fail "el aviso no se quitó al volver"
adb shell settings put global auto_time 1

tap "Apagar$"; see "Recepción apagada"
sleep 3; ! responds || fail "sigue encendida después de apagarla"
no_crash
echo "OK: pantalla"
