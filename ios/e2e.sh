#!/bin/bash
# Sincroniza la fototeca del simulador contra el servidor Kotlin y comprueba lo que llegó.
# Uso: e2e.sh <udid> <ruta a PhotoBridge.app> <ruta al binario devserver> <carpeta de salida>
set -euo pipefail
udid=$1 app=$2 devserver=$3 out=$4
bundle=io.github.jefer30039.photobridge
mkdir -p "$out"
log="$out/devserver.log"

"$devserver" "$out/received" 8765 123456 > "$log" 2>&1 &
server=$!
trap 'kill $server' EXIT

xcrun simctl install "$udid" "$app"
xcrun simctl launch "$udid" "$bundle"
sleep 6
xcrun simctl io "$udid" screenshot "$out/1-conectar.png"
xcrun simctl terminate "$udid" "$bundle"

# Esta captura también sirve de foto conocida: tiene que llegar byte a byte.
xcrun simctl addmedia "$udid" "$out/1-conectar.png"
known=$(shasum -a 256 "$out/1-conectar.png" | cut -d' ' -f1)
xcrun simctl privacy "$udid" grant photos "$bundle"

received() { grep -c '^RECIBIDO' "$log" || true; }
settle() { # Espera a que pasen 8 s sin archivos nuevos.
  local last=-1 quiet=0
  for _ in $(seq 60); do
    local now; now=$(received)
    if [ "$now" = "$last" ]; then quiet=$((quiet + 1)); else quiet=0; last=$now; fi
    [ "$quiet" -ge 8 ] && return
    sleep 1
  done
}

SIMCTL_CHILD_PB_PAIR=127.0.0.1:8765:123456 xcrun simctl launch "$udid" "$bundle"
settle
xcrun simctl io "$udid" screenshot "$out/2-terminado.png"
first=$(received)
cat "$log"
grep -q "^RECIBIDO .* $known " "$log" || { echo "::error::no llegó la foto conocida"; exit 1; }
for file in "$out"/received/*; do
  grep -q "$(shasum -a 256 "$file" | cut -d' ' -f1)" "$log" || { echo "::error::$file está dañado"; exit 1; }
done

# Al volver a abrirla recuerda la tablet y no reenvía nada.
xcrun simctl terminate "$udid" "$bundle"
xcrun simctl launch "$udid" "$bundle"
sleep 8
xcrun simctl io "$udid" screenshot "$out/3-sin-novedades.png"
[ "$(received)" = "$first" ] || { echo "::error::reenvió archivos que ya estaban"; exit 1; }
echo "OK: $first archivos"
rm -r "${out:?}/received"
