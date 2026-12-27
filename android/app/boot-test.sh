#!/bin/bash
# Reinicia el emulador y comprueba que el servidor se enciende solo, y solo si se eligió.
# Uso: boot-test.sh <apk> <carpeta de salida>
set -euo pipefail
apk=$1 out=$2
mkdir -p "$out"
source "$(dirname "$0")/emulator.sh"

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

adb install -r "$apk"
open_app
sleep 3
reboot
sleep 45
! responds || fail "se encendió sin haberlo elegido"
echo "OK: apagado, sigue apagado"

open_app
tap "Opciones$"
tap "Encender al iniciar la tablet"
sleep 2
adb exec-out screencap -p > "$out/interruptor.png"
# Una app recién instalada está «detenida» y no recibe avisos hasta que se abre. Android tarda unos
# 10 segundos en guardar que ya se abrió.
sleep 15
reboot
for _ in $(seq 60); do responds && break; sleep 2; done
responds || { adb shell dumpsys package $package | grep -m1 "stopped="; fail "no se encendió al iniciar"; }
adb shell dumpsys activity services $package | grep -q "isForeground=true" || fail "el servicio no está en primer plano"
[ "$(adb shell dumpsys activity activities | grep -c "topResumedActivity.*$package" || true)" = 0 ] || fail "se abrió la pantalla"
adb logcat -d > "$out/logcat.txt"
no_crash
echo "OK: encendido al iniciar"
