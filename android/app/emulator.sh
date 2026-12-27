# Lo común de las pruebas en el emulador. Quien lo usa define «out», la carpeta de salida.
package=io.github.jefer30039.photobridge
base=http://127.0.0.1:18765/v1

fail() { adb logcat -d > "$out/logcat.txt" || true; adb exec-out screencap -p > "$out/error.png" || true; echo "::error::$*"; exit 1; }
open_app() { adb shell am start -W -n $package/.MainActivity; }
# Cualquier respuesta HTTP vale: sin token contesta 401.
responds() { adb forward tcp:18765 tcp:8765 >/dev/null && curl -s -m 3 -o /dev/null $base/status; }
# Imprime el centro y la descripción del primer elemento cuyo texto o descripción empieza así (regex).
find_node() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
  adb shell cat /sdcard/ui.xml 2>/dev/null | python3 -I -c '
import html,re,sys
for node in re.findall(r"<node[^>]*>", sys.stdin.read()):
    at = dict(re.findall(r"([\w-]+)=\"([^\"]*)\"", node))
    for text in (at["text"], at["content-desc"]):
        if text and re.match(sys.argv[1], html.unescape(text)):
            a, b, c, d = map(int, re.findall(r"\d+", at["bounds"]))
            print((a + c) // 2, (b + d) // 2, html.unescape(text)); sys.exit()' "$1" || true
}
# Espera a que aparezca un texto y deja lo encontrado en «node».
see() {
  for _ in $(seq 15); do node=$(find_node "$1"); [ -n "$node" ] && return; sleep 1; done
  fail "no aparece «$1»"
}
tap() { local x y; see "$1"; read -r x y _ <<< "$node"; adb shell input tap "$x" "$y"; }
no_crash() { ! adb logcat -b crash -d | grep -q "$package" || fail "la app se cerró con un error"; }
