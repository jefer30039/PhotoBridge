#!/bin/bash
# Sincroniza la fototeca del simulador contra el servidor Kotlin y comprueba lo que llegó.
# Uso: e2e.sh <udid> <ruta a PhotoBridge.app> <ruta al binario devserver> <carpeta de salida>
set -euo pipefail
udid=$1 app=$2 devserver=$3 out=$4
bundle=io.github.jefer30039.photobridge
mkdir -p "$out"
log="$out/devserver.log"

say() { echo "[$(date +%T)] $*"; }
# En los runners simctl a veces se cuelga sin más: se corta a los N segundos y se repite.
sim() {
  local seconds=$1; shift
  for try in 1 2 3; do
    say "simctl $* (intento $try)"
    perl -e 'alarm shift; exec @ARGV' "$seconds" xcrun simctl "$@" && return
  done
  echo "::error::simctl $1 no responde"; return 1
}
received() { grep -c '^RECIBIDO' "$log" || true; }

"$devserver" "$out/received" 8765 123456 > "$log" 2>&1 &
server=$!
trap 'kill $server' EXIT

# Una foto conocida: tiene que llegar byte a byte.
photo="$(dirname "$0")/e2e-photo.png"
known=$(shasum -a 256 "$photo" | cut -d' ' -f1)
# Una de más de 16 MB, que va por partes. Y un video de 240 fps, a ver si el simulador lo trata como cámara lenta.
large="$out/grande.png"
python3 - "$large" <<'PY'
import os, struct, sys, zlib
width, height = 3000, 2000
rows = b"".join(b"\0" + os.urandom(width * 3) for _ in range(height))
chunk = lambda kind, data: struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
with open(sys.argv[1], "wb") as file:
    file.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
               + chunk(b"IDAT", zlib.compress(rows, 0)) + chunk(b"IEND", b""))
PY
large_hash=$(shasum -a 256 "$large" | cut -d' ' -f1)
sim 90 addmedia "$udid" "$photo" "$large" "$(dirname "$0")/PhotoBridgeCore/Tests/PhotoBridgeCoreTests/240fps.mov"
# La misma en JPEG: para el atajo hace falta una foto que tarde algo en enviarse.
heavy="$out/pesada.jpg"
sips -s format jpeg -s formatOptions best "$large" --out "$heavy" > /dev/null
rm "$large"
sim 90 install "$udid" "$app"
sim 60 privacy "$udid" grant photos "$bundle"

# Y una editada: tiene que llegar como se ve, no el original.
folder="$(cd "$(dirname "$0")" && pwd)"
original="$folder/e2e-edited-original.jpg" seen="$folder/e2e-edited-seen.jpg"
seen_hash=$(shasum -a 256 "$seen" | cut -d' ' -f1)
original_hash=$(shasum -a 256 "$original" | cut -d' ' -f1)

export SIMCTL_CHILD_PB_PAIR=127.0.0.1:8765:123456 SIMCTL_CHILD_PB_EDITED="$original:$seen"
sim 120 launch --terminate-running-process --stderr="$out/app.log" "$udid" "$bundle"
unset SIMCTL_CHILD_PB_EDITED
say "esperando las fotos"
for _ in $(seq 240); do grep -q " $known " "$log" && grep -q " $seen_hash " "$log" && break; sleep 1; done
last=-1 # Y a que pasen 10 s sin archivos nuevos.
while [ "$(received)" != "$last" ]; do last=$(received); sleep 10; done
cat "$log"
grep -q " $known " "$log" || { sim 120 io "$udid" screenshot "$out/error.png"; echo "::error::no llegó la foto conocida"; exit 1; }
grep PB_ "$out/app.log" || true
sim 120 io "$udid" screenshot "$out/tras-editar.png"
grep -q "^RECIBIDO EDITADA.JPG [0-9]* $seen_hash .*/EDITADA~pb[0-9]*.JPG$" "$log" || { echo "::error::no llegó la foto editada"; exit 1; }
! grep -q " $original_hash " "$log" || { echo "::error::llegó el original de la foto editada"; exit 1; }
for file in "$out"/received/*; do
  grep -q " $(shasum -a 256 "$file" | cut -d' ' -f1) " "$log" || { echo "::error::$file está dañado"; exit 1; }
done
grep -q "^RECIBIDO .* $large_hash .* por partes$" "$log" || { echo "::error::no llegó por partes la foto grande"; exit 1; }
if grep -q "^RECIBIDO .*240fps~pb[0-9]*2.MOV$" "$log"; then
  cp "$out"/received/*.MOV "$out" # Para medirlo aparte.
else
  echo "::warning::el simulador no trata el video de 240 fps como cámara lenta"
fi
sim 120 io "$udid" screenshot "$out/terminado.png"

# Parada antes de ejecutar nada: lo que se ve es la pantalla de inicio.
for look in light dark; do
  sim 30 ui "$udid" appearance "$look"
  sim 120 launch --wait-for-debugger --terminate-running-process "$udid" "$bundle"
  sleep 3
  sim 120 io "$udid" screenshot "$out/inicio-$look.png"
done
sim 30 ui "$udid" appearance light

# Al volver a abrirla recuerda la tablet y no reenvía nada.
unset SIMCTL_CHILD_PB_PAIR
# Con el envío sin cargador activado, para ver su texto.
sim 120 launch --terminate-running-process "$udid" "$bundle" -syncsOnBattery YES
sleep 15
sim 120 io "$udid" screenshot "$out/sin-novedades.png"
# Lo que hace la acción de Atajos, sin la app abierta por el usuario: una foto nueva tiene que llegar.
# La crea la app: a estas alturas «simctl addmedia» a veces se cuelga.
SIMCTL_CHILD_PB_EDITED="$original:$heavy" SIMCTL_CHILD_PB_SHORTCUT=1 sim 120 launch --terminate-running-process --stderr="$out/atajo.log" "$udid" "$bundle"
for _ in $(seq 40); do grep -q "PB_SHORTCUT: .*\.$" "$out/atajo.log" && break; sleep 1; done
grep PB_ "$out/atajo.log" || true
sim 120 io "$udid" screenshot "$out/atajo.png"
grep -q "PB_SHORTCUT: 1 archivo enviado\.$" "$out/atajo.log" || { echo "::error::el atajo no envió la foto nueva"; exit 1; }
grep -q "PB_SHORTCUT: pide más tiempo$" "$out/atajo.log" || { echo "::error::el atajo no pidió más tiempo para enviar"; exit 1; }
[ "$(received)" = "$((last + 1))" ] || { echo "::error::el atajo envió de más o de menos"; exit 1; }
last=$(received)
# Sin nada nuevo no pide más tiempo: así iOS no muestra la tarjeta de progreso.
SIMCTL_CHILD_PB_SHORTCUT=1 sim 120 launch --terminate-running-process --stderr="$out/atajo-sin-nada.log" "$udid" "$bundle"
for _ in $(seq 40); do grep -q "PB_SHORTCUT: .*\.$" "$out/atajo-sin-nada.log" && break; sleep 1; done
grep PB_ "$out/atajo-sin-nada.log" || true
grep -q "PB_SHORTCUT: 0 archivos enviados\.$" "$out/atajo-sin-nada.log" || { echo "::error::el atajo sin nada nuevo no terminó bien"; exit 1; }
! grep -q "pide más tiempo" "$out/atajo-sin-nada.log" || { echo "::error::el atajo pidió más tiempo sin nada que enviar"; exit 1; }

# La misma foto otra vez en la fototeca, como tras cambiar de iPhone: la reconoce y no la vuelve a pedir.
SIMCTL_CHILD_PB_EDITED="$original:$seen" SIMCTL_CHILD_PB_SHORTCUT=1 sim 120 launch --terminate-running-process --stderr="$out/atajo-repetida.log" "$udid" "$bundle"
for _ in $(seq 40); do grep -q "PB_SHORTCUT: .*\.$" "$out/atajo-repetida.log" && break; sleep 1; done
grep PB_ "$out/atajo-repetida.log" || true
grep -q "^RECONOCIDO $seen_hash " "$log" || { echo "::error::no reconoció una foto que ya tenía"; exit 1; }

# «Liberar espacio» solo busca: borrar pide una confirmación de iOS que simctl no puede tocar.
SIMCTL_CHILD_PB_FREE=1 sim 120 launch --terminate-running-process "$udid" "$bundle"
sleep 12
sim 120 io "$udid" screenshot "$out/liberar-espacio.png"
[ "$(received)" = "$last" ] || { echo "::error::reenvió archivos que ya estaban"; exit 1; }
say "OK: $last archivos"
rm -r "${out:?}/received" "$heavy"
