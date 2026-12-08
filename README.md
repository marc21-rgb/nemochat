# NemoChat — chat local con modelos GGUF para Android

App Android nativa (Kotlin + Jetpack Compose + Material 3 / Material You) que ejecuta modelos GGUF **100 % offline**
con [llama.cpp](https://github.com/ggml-org/llama.cpp) mediante JNI.

* Android 12–15 (minSdk 31, targetSdk 35), solo `arm64-v8a`, pensada para móviles con 8–12 GB de RAM.
* Descarga automática (reanudable, con reintentos) del modelo por defecto:
  `https://huggingface.co/monamoe/Nemotron-3.5-Bolt-E4B-Abliterated`
* Cambio de modelo desde Configuración: enlace de Hugging Face (repo, `/blob/…` o `/resolve/…`) o archivo local.

## Estructura

```
app/src/main/
├── cpp/                      CMakeLists.txt + llama_jni.cpp (puente JNI, sin excepciones hacia Java)
└── java/com/nemochat/app/
    ├── App.kt                dependencias a nivel de proceso
    ├── MainActivity.kt
    ├── data/                 SettingsStore, HistoryStore, ModelManager (descarga/validación), DownloadService
    ├── llm/                  LlmService (motor en proceso :llm), LlmEngine (cliente + RAM check), NativeLlama (JNI), LlmProto
    └── ui/                   Theme, ChatViewModel, ChatScreen, SettingsScreen
```

## Compilar el APK

### Requisitos
* **JDK 17**
* **Android SDK** con: plataforma 35, build-tools 35, **NDK 27.0.12077973**, **CMake 3.22.1**
  (Android Studio → *SDK Manager → SDK Tools*, o `sdkmanager "platforms;android-35" "build-tools;35.0.0" "ndk;27.0.12077973" "cmake;3.22.1"`)
* **git** e internet en la primera compilación (se descarga llama.cpp)

### Opción A — Android Studio (la más simple)
1. *File → Open* y elige esta carpeta. Deja que sincronice Gradle.
2. *Build → Build Bundle(s) / APK(s) → Build APK(s)*.
3. APK en `app/build/outputs/apk/debug/app-debug.apk`.

### Opción B — línea de comandos
```bash
echo "sdk.dir=/ruta/a/Android/Sdk" > local.properties
gradle wrapper --gradle-version 8.10.2      # una sola vez (genera ./gradlew)
./gradlew assembleRelease                    # APK optimizado
# → app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk
```
El build *release* se firma con la clave debug para que sea instalable; usa tu propia keystore si vas a publicarlo.

### Opción C — sin instalar nada
Sube la carpeta a un repositorio de GitHub: `.github/workflows/build.yml` compila el APK y lo deja como artefacto.

### Fijar la versión de llama.cpp
Por defecto CMake descarga la rama `master` (así tienes las arquitecturas más recientes). Para builds reproducibles:
```bash
git clone --depth 1 --branch <etiqueta, p. ej. b6000> https://github.com/ggml-org/llama.cpp app/src/main/cpp/llama.cpp
```
(o `-DLLAMA_CPP_TAG=<etiqueta>` en `externalNativeBuild.cmake.arguments`). `llama_jni.cpp` usa la API moderna
(`llama_model_load_from_file`, `llama_init_from_model`, `llama_memory_clear`, `llama_vocab_*`). Si una versión futura
cambia esos nombres, ajusta únicamente ese archivo.

## Cómo funciona la robustez

| Riesgo | Tratamiento |
|---|---|
| Sin espacio | Se comprueba antes de descargar/importar (+300 MB de margen) y ante `ENOSPC`; mensaje con lo que falta. |
| Sin RAM | `LlmEngine.checkMemory` estima pesos + KV-cache; mensaje con recomendaciones (cerrar apps, bajar contexto, cuantización menor). |
| Descarga cortada | `Range` + archivo `.part`, hasta 10 reintentos con espera 2-30 s; «Reintentar» reanuda donde quedó. |
| Archivo corrupto | Se verifica tamaño exacto + cabecera `GGUF` antes de instalarlo. |
| Fallo nativo / kill por memoria | El motor corre en un proceso aparte (`:llm`): si muere, la UI sigue viva, muestra un aviso y recarga el modelo sola (hasta 2 veces seguidas). |
| Cierre inesperado de la app | Se guarda el último error en `crash.log` y se muestra al reabrir, con botón para copiarlo. |
| Fallos de inferencia | Todo el código nativo va en `try/catch`; un solo hilo dedicado evita liberar el modelo en plena generación; errores → mensaje en español en la burbuja. |
| Respuesta lenta en chats largos | La caché KV se reutiliza entre turnos: solo se procesa el mensaje nuevo (y «Regenerar» es casi instantáneo). |
| Conversación larga | El nativo descarta los mensajes más antiguos hasta que el prompt cabe en el contexto. |
| Proceso muerto en segundo plano | Servicio en primer plano (`dataSync`) con notificación de progreso. |

## Uso
* Primera ejecución: si estás en Wi-Fi la descarga empieza sola; si no, pulsa **Descargar modelo**.
* Panel lateral (☰): varias conversaciones; crear, abrir y borrar. El título sale del primer mensaje.
* Cada respuesta muestra su velocidad (tok/s) y un botón para copiarla con un toque; «Regenerar» en la última.
* Estado del modelo (Descargando / Cargando / Listo / Error) en la barra superior; botón rojo ■ para detener la generación.
* Configuración: temperatura, top-p, top-k, tokens máximos, contexto (2048–16384), hilos de CPU, system prompt (6 presets + libre), tema,
  selector de modelo, borrar historial / caché / modelo.

## Limitaciones conocidas
* Solo CPU (ARM NEON + dotprod). Esperable: unos pocos tokens/s con un modelo de ~4 GB en gama alta.
* Un fallo fatal (SIGSEGV) dentro de llama.cpp mata solo el proceso `:llm`; la app lo detecta y recarga el modelo.
* La plantilla de chat se toma del propio GGUF; si llama.cpp no la reconoce se usa ChatML.
* Los archivos GGUF divididos en partes (`-00001-of-0000N`) no se descargan automáticamente.
* Markdown parcial: negrita, cursiva, código en línea y bloques de código y listas con viñetas o numeradas (sin títulos ni tablas).
