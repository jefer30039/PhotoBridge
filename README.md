# PhotoBridge

Copia las fotos y videos del iPhone a una tablet Android por el Wi-Fi de casa, sin nube ni cables.

Se copian los archivos tal cual, sin recomprimir. Los retratos y las fotos y videos editados llegan como se ven en el iPhone: si los editas después, la tablet cambia la versión anterior por la nueva y deja la vieja 30 días en la papelera. Los videos en cámara lenta llegan lentos enteros, como los guarda Android y sin recomprimir la imagen: el tramo lento se elige en Google Fotos, porque el del iPhone no se puede indicar en el archivo.

Un envío cortado sigue donde iba, y lo que la tablet ya recibió no se envía otra vez aunque cambies de iPhone. Si el iPhone lleva 3 días sin conectarse, la tablet avisa.

- `ios/`: la app del iPhone (Swift 6, iOS 26). La lógica está en el paquete `PhotoBridgeCore`.
- `android/`: la app de la tablet (Kotlin, Android 10+). `:server` es el protocolo, `:storage` guarda en `Pictures/iPhone` (las capturas, en `Pictures/iPhone Capturas`) y `:app` es la pantalla y el servicio.
- `android/motionphoto`: une la foto y el video de una Live Photo en una Motion Photo de Google, sin recodificar.
- `android/devserver`: el mismo servidor, pero para la PC. Guarda en una carpeta y sirve para probar sin tablet.

## Uso

1. En la tablet, abre PhotoBridge y toca «Recibir fotos».
2. En el iPhone, elige la tablet (o escribe su dirección) y pon el código de 6 dígitos.
3. Desde ahí, cada vez que abras la app se envía lo nuevo.
4. Para que se envíe solo, activa «Encender al cargar» en el menú de la tablet y deja los dos cargando en el mismo Wi-Fi. iOS elige el momento, casi siempre de noche. En el menú del iPhone se puede activar también sin cargador; entonces deja la recepción encendida. Con «Encender al iniciar la tablet», también en el menú, se enciende solo después de un reinicio, al desbloquearla por primera vez.
5. Para elegir tú el momento, crea en Atajos una automatización con la acción «Sincronizar fotos» (al conectar el cargador, al llegar al Wi-Fi de casa…). Con iOS 26 tiene unos 25 segundos por vez; con iOS 27, más.
6. «Liberar espacio», en el menú del iPhone, borra de él lo que tiene más de un mes y sigue completo en la tablet. Lo que llegó pero ya no está allí se puede incluir aparte, con una advertencia. iOS pide confirmación y, con iCloud Fotos, se borra también de iCloud.

7. Las capturas y grabaciones de pantalla van a la carpeta «iPhone Capturas». Google Fotos no la guarda hasta que la actives en su configuración de copia de seguridad.
8. Para enviar fuera de casa, instala [Tailscale](https://tailscale.com) en los dos con la misma cuenta, enciéndelo, sincroniza una vez en casa y activa «Enviar fuera de casa» en el menú del iPhone. Usa datos móviles solo si lo permites ahí mismo.

La conexión es HTTP sin cifrar: úsala solo en una red de confianza. Por Tailscale sí va cifrada. El iPhone solo entrega sus credenciales a una tablet que demuestre conocerlas.

Las dos apps se actualizan a la vez: con versiones distintas no se conectan.

## Desarrollo

Las dos apps llevan siempre la misma versión, la de `version.xcconfig`.

```sh
cd android
./gradlew :server:test                 # pruebas del protocolo
./gradlew :storage:connectedDebugAndroidTest  # pruebas con la galería, en un emulador
./gradlew :app:installRelease          # instala en la tablet conectada por USB (la de depuración va lenta)
./gradlew :devserver:run --args="/tmp/recibidas 8765 123456"
```

iOS se compila en GitHub Actions, sin Mac. El `.ipa` sale sin firmar y se instala con SideStore:

```sh
gh workflow run ios.yml --ref main -f ipa=true
```

## Créditos

El cristal de la app de Android usa [Backdrop](https://github.com/Kyant0/AndroidLiquidGlass), de Kyant, y adapta sus ejemplos (Apache 2.0). Los iconos son [Material Symbols](https://github.com/google/material-design-icons), de Google (Apache 2.0).
