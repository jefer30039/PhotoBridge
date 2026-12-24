# PhotoBridge

Copia las fotos y videos originales del iPhone a una tablet Android por el Wi-Fi de casa, sin nube ni cables.

- `ios/`: la app del iPhone (Swift 6, iOS 26). La lógica está en el paquete `PhotoBridgeCore`.
- `android/`: la app de la tablet (Kotlin, Android 10+). `:server` es el protocolo, `:storage` guarda en `Pictures/iPhone` y `:app` es la pantalla y el servicio.
- `android/motionphoto`: une la foto y el video de una Live Photo en una Motion Photo de Google, sin recodificar.
- `android/devserver`: el mismo servidor, pero para la PC. Guarda en una carpeta y sirve para probar sin tablet.

## Uso

1. En la tablet, abre PhotoBridge y enciende «Recibir fotos».
2. En el iPhone, elige la tablet (o escribe su dirección) y pon el código de 6 dígitos.
3. Desde ahí, cada vez que abras la app se envía lo nuevo.
4. Para que se envíe solo, activa «Encender al cargar» en la tablet y deja los dos cargando en el mismo Wi-Fi. iOS elige el momento, casi siempre de noche.

La conexión es HTTP sin cifrar: úsala solo en una red de confianza.

## Desarrollo

```sh
cd android
./gradlew :server:test                 # pruebas del protocolo
./gradlew :app:installDebug            # instala en la tablet conectada por USB
./gradlew :devserver:run --args="/tmp/recibidas 8765 123456"
```

iOS se compila en GitHub Actions, sin Mac. El `.ipa` sale sin firmar y se instala con SideStore:

```sh
gh workflow run ios.yml --ref main -f ipa=true
```
