#!/bin/bash
# Reinicia el emulador y comprueba que el servidor se enciende solo, y solo si se eligió.
# Uso: boot-test.sh <apk> <carpeta de salida>
set -euo pipefail
apk=$1 out=$2 package=io.github.jefer30039.photobridge
mkdir -p "$out"

fail() { adb logcat -d > "$out/logcat.txt" || true; adb exec-out screencap -p > "$out/error.png" || true; echo "::error::$*"; exit 1; }
reboot() {
  adb reboot; sleep 5
  timeout 300 adb wait-for-device
  for _ in $(seq 150); do
    # Se repone al reiniciar; BOOT_COMPLETED sale un poco después.
    [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && return
    sleep 2
  done
  fail "el emulador no volvió a arrancar"
}
# Cualquier respuesta HTTP vale: sin token contesta 401.
responds() { adb forward tcp:18765 tcp:8765 >/dev/null && curl -s -m 3 -o /dev/null http://127.0.0.1:18765/v1/status; }
tap() {
  for _ in $(seq 15); do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    point=$(adb shell cat /sdcard/ui.xml 2>/dev/null | python3 -I -c '
import re,sys
for node in re.findall(r"<node[^>]*>", sys.stdin.read()):
    if f"text=\"{sys.argv[1]}" in node:
        a,b,c,d = map(int, re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node).groups())
        print((a+c)//2, (b+d)//2); break' "$1" || true)
    # shellcheck disable=SC2086
    [ -n "$point" ] && adb shell input tap $point && return
    sleep 2
  done
  fail "no aparece «$1»"
}

adb install -r "$apk"
adb shell am start -W -n $package/.MainActivity
sleep 3
reboot
sleep 45
! responds || fail "se encendió sin haberlo elegido"
echo "OK: apagado, sigue apagado"

adb shell am start -W -n $package/.MainActivity
tap "Encender al iniciar la tablet"
sleep 2
adb exec-out screencap -p > "$out/interruptor.png"
reboot
for _ in $(seq 60); do responds && break; sleep 2; done
responds || fail "no se encendió al iniciar"
adb shell dumpsys activity services $package | grep -q "isForeground=true" || fail "el servicio no está en primer plano"
[ "$(adb shell dumpsys activity activities | grep -c "topResumedActivity.*$package" || true)" = 0 ] || fail "se abrió la pantalla"
adb logcat -d > "$out/logcat.txt"
! adb logcat -b crash -d | grep -q "$package" || fail "la app se cerró con un error"
echo "OK: encendido al iniciar"
