# Optimización de rendimiento y estabilidad

## Alcance

Los cambios reducen trabajo y asignaciones en la cámara, mueven la inicialización/inferencia del LLM fuera del hilo de UI, liberan el modelo conversacional tras inactividad y limitan el estado de monitorización. No cambian los modelos, el protocolo del ESP32, Room, los comandos básicos ni la operación offline de las funciones locales. La descarga opcional del LLM sigue siendo una operación existente que requiere red sin medidor; los demás modelos siguen instalándose desde los assets.

## Diagnóstico del código

### Causas confirmadas por inspección

- `CameraPreview` inicializaba `YoloObjectDetector` dentro de `remember`, por lo tanto la creación de la sesión ONNX podía ocurrir durante composición en el hilo principal. La actividad también registraba otra combinación de casos de uso cada vez que `AndroidView` se actualizaba, lo que podía provocar `unbindAll`/`bindToLifecycle` repetidos durante recomposiciones.
- La conversión RGBA creaba una copia `ByteArray` del fotograma, un `IntArray` y un `Bitmap`; YOLO además creaba una imagen escalada, otro arreglo de píxeles y un `FloatArray` por inferencia. Las imágenes de CameraX se cerraban con `finally`, pero las imágenes/bitmaps de algunas rutas de error no tenían liberación garantizada.
- OCR y códigos de barras podían acumular tareas y bitmaps cuando la lectura tardaba más que el intervalo de muestreo; no había una exclusión de fotogramas de lectura en curso.
- `LiteRtLocalLlmEngine.initialize()` ejecutaba la inicialización nativa directamente en la corrutina que lo invocaba. `MainViewModel` llama desde `viewModelScope`, cuyo dispatcher por defecto es Main. No había exclusión mutua de conversaciones ni descarga automática del motor inactivo.
- `SpeechOrchestrator` retenía en un `ConcurrentHashMap` cada texto anunciado durante toda la vida del proceso, sin límite de tamaño.
- BLE solicitaba escaneo `SCAN_MODE_LOW_LATENCY` y lo mantenía mientras no encontraba el ESP32. `start()` tampoco impedía solicitudes repetidas de escaneo. Las notificaciones ya usaban un `SharedFlow` con buffer finito de 32 elementos.
- No se encontró una llamada de Room síncrona en las rutas revisadas: las consultas/escrituras observadas son `suspend` o `Flow`. No hay evidencia en este código de que SQLite sea el origen principal de la lentitud.

### Hipótesis que necesitan medición en hardware

- Las asignaciones frecuentes y la inferencia sostenida probablemente contribuyen a GC, CPU y temperatura; su magnitud depende de resolución, SoC, memoria y aceleración disponible.
- La sesión Vosk permanece cargada como singleton tras detener la captura. Esto evita recargas costosas y preserva respuesta offline; no se midió su huella ni se encontró evidencia de instancias paralelas en el flujo actual.
- No se puede atribuir sobrecalentamiento ni crecimiento de RSS a una fuga sin comparar Heap/PSS durante sesiones prolongadas. Tampoco es posible cuantificar la mejora sin una medición previa y posterior en el mismo dispositivo.
- `Esp32WifiSource` existe, pero no se encontró integrado en el flujo activo de la aplicación; no debe confundirse con una conexión Wi-Fi ejecutada actualmente por la interfaz.

## Correcciones aplicadas

- **CameraX (`MainActivity.kt`)**: una sola vinculación por ciclo de vida composable; uso de `KEEP_ONLY_LATEST`, resolución de análisis objetivo 640×480, conversión RGBA sin crear un `ByteArray` intermedio, descarte de fotogramas por modo y estado térmico, exclusión de OCR/códigos concurrentes y liberación de `ImageProxy`/bitmaps. El detector YOLO se crea por primera vez en el ejecutor de análisis y se cierra allí al desmontar la pantalla.
- **YOLO (`YoloObjectDetector.kt`)**: el bitmap escalado, el arreglo de píxeles y el tensor de entrada en forma de `FloatBuffer` se reutilizan; `detect` y `close` se serializan para proteger esos buffers.
- **Rendimiento (`DevicePerformanceMonitor.kt`, `FrameProcessingPolicy.kt`)**: se registra en Logcat, como contadores de ventana de 30 segundos y sin persistencia, la frecuencia efectiva, fotogramas procesados/descartados, latencia media de análisis, heap de Java, PSS y estado térmico oficial de Android. No se guarda imagen, audio ni historial ilimitado. Los estados moderado/severo reducen la frecuencia de análisis visual no crítico; lectura y análisis ambiental solicitados por la persona continúan.
- **LLM (`LocalLlmEngine.kt`, `MainViewModel.kt`)**: inicialización en `Dispatchers.IO`; generación serializada en `Dispatchers.Default`; cancelación de la conversación en cancelación de corrutina; liberación del motor a los cinco minutos sin solicitudes; errores de inicialización/inferencia informados en Logcat y al usuario. Los comandos resueltos por `IntentRouter` siguen evitando el LLM.
- **Anuncios (`SpeechOrchestrator.kt`)**: la deduplicación retiene como máximo 32 textos recientes.
- **Voz (`VoskSpeechRecognitionEngine.kt`, `AndroidSpeechSynthesisEngine.kt`)**: las operaciones de inicio/detención/cancelación de Vosk se serializan para no crear dos servicios de micrófono por solicitudes simultáneas. El TTS comparte la espera de inicialización y conserva el resultado de error en vez de tratar un motor fallido como listo.
- **ESP32 BLE (`Esp32BleSource.kt`)**: escaneo de bajo consumo, inicio idempotente, estado de conexión observable y reintento de escaneo al desconectarse mientras la fuente siga activa. El formato de mensajes y los UUID no cambian.
- **Prueba unitaria (`FrameProcessingPolicyTest.kt`)**: verifica frecuencia en actividad normal y degradación térmica sin suspender lectura/análisis solicitados.

## Validación disponible y límites

En este entorno se ejecutaron satisfactoriamente:

- `:app:testDebugUnitTest`: 17 pruebas JVM, sin fallos ni omisiones.
- `:app:assembleDebug`: APK de depuración generado.
- `:app:assembleDebugAndroidTest`: fuentes de instrumentación compiladas.
- `:app:lintDebug`: completó sin errores; queda la advertencia de API obsoleta por `ImageAnalysis.Builder.setTargetResolution`.
- `git diff --check`: sin errores de whitespace.

La primera ejecución falló antes de compilar: Gradle seleccionó el JRE 25 de la extensión Java de VS Code, al que le falta `jlink.exe`. Las ejecuciones verificadas posteriores usaron el JDK completo Adoptium 21 configurado temporalmente con `JAVA_HOME`; no se modificó la configuración Java del repositorio.

No se ejecutaron pruebas instrumentadas en dispositivo, ni pruebas físicas de 5/15/30 minutos. `adb devices` no mostró dispositivos conectados. Tampoco se midieron CPU, memoria, temperatura, batería, FPS o latencias antes/después en un teléfono; no se presentan cifras de mejora como resultados.

## Compilar y probar

En Android Studio, configura un JDK completo compatible con Gradle en **Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK** y confirma que `jlink.exe` existe en su carpeta `bin`. El proyecto requiere Android SDK Platform 35, SDK mínimo 26 y Kotlin/JVM 17 para el código de la aplicación. Para reproducir las verificaciones en el entorno de desarrollo usado:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-21.0.13.9-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
```

Desde PowerShell, en la raíz:

```powershell
.\gradlew.bat :app:testDebugUnitTest
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:lintDebug
.\gradlew.bat :app:connectedDebugAndroidTest
.\gradlew.bat :app:installDebug
```

El APK de depuración queda en `app\build\outputs\apk\debug\app-debug.apk`. `installDebug` y la última tarea requieren un emulador o dispositivo conectado. Las pruebas LLM instrumentadas requieren además que el modelo Qwen local esté disponible en el dispositivo; los escenarios BLE requieren el firmware y sensores ESP32.

## Perfilado y pruebas físicas

1. En Android Studio abre **View → Tool Windows → Profiler**, selecciona el proceso `com.visionguia` y registra una sesión con la cámara activa.
2. En **Memory**, observa Java/Kotlin Heap y Native; captura heap dumps al inicio y tras 5, 15 y 30 minutos. Compara tipos y retenciones, no solo el valor instantáneo de memoria.
3. En **CPU**, verifica que `main` no ejecute inicialización/inferencia ONNX o LiteRT. Identifica los hilos de CameraX/ONNX y confirma que el análisis visual baja su frecuencia al subir la temperatura.
4. Comprueba en Logcat el filtro `VisionGuiaPerformance`: cada ventana de 30 s informa heap/PSS, FPS, fotogramas descartados, latencia media del análisis y estado térmico. `VisionGuiaCamera` y `VisionGuiaBLE` informan errores concretos.
5. Ejecuta las pruebas de continuidad a 5, 15 y 30 minutos en el mismo teléfono, con el mismo brillo, batería, escena y estado de conectividad. Repite con cámara/YOLO, voz, LLM y ESP32 activos de forma individual y simultánea. Verifica comandos, anuncios de proximidad, OCR, accesibilidad y uso offline; registra temperatura superficial/estado térmico y consumo de batería.
6. Cierra y vuelve a abrir la app. Confirma liberación de CameraX, recuperación del escaneo BLE y que el LLM pueda volver a cargarse tras su descarga por inactividad.

Los perfiles térmicos y los límites de temperatura exactos dependen del fabricante. La cámara no sustituye al sensor ESP32 ni a las ayudas de movilidad: la política térmica degrada la descripción visual no crítica; no modifica las notificaciones de proximidad BLE.
