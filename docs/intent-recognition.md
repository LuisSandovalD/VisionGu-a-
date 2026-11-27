# Reconocimiento de intenciones

## Diagnóstico

El enrutador original comparaba la transcripción normalizada con siete frases completas. “Qué tengo al frente” y “qué tengo enfrente” no estaban en ese conjunto, por lo que se derivaban a Qwen3. Esto introducía latencia, posible inicialización del modelo y un estado `THINKING` sin límite temporal. La puntuación no era la causa: ya se eliminaban signos y tildes, pero la coincidencia seguía siendo exacta.

## Arquitectura nueva

`IntentRouter` usa un catálogo tipado de intenciones y patrones contextualizados. La normalización:

- convierte a minúsculas;
- elimina diacríticos y puntuación;
- compacta espacios;
- conserva dígitos y el signo `+` para teléfonos.

El orden prioriza cancelación y confirmación, información de emergencia, contactos, código de barras, OCR, color, obstáculos, distancia y percepción. Solo después evalúa utilidades, SOS estricto, configuración y conversación general.

La percepción exige una combinación de vocabulario perceptivo, referencia espacial/contextual y forma de solicitud. Así se generaliza sin activar por una palabra aislada. Dirección izquierda, derecha, frente o alrededor se conserva en la intención. Las consultas locales nunca llegan automáticamente al LLM.

## Operaciones sensibles

SOS acepta expresiones directas y explícitas. Mencionar “emergencia” en una consulta general no basta. Información, registro, actualización y eliminación son intenciones distintas. Cancelaciones y negaciones se reconocen antes que SOS. La capa de presentación exige confirmación y el validador de herramientas mantiene políticas obligatorias.

## Cámara y resultados

- Descripción/obstáculo activa `ImageAnalysis` y espera un resultado nuevo; expira a los 7 segundos.
- OCR y códigos usan modos excluyentes para evitar que texto incidental gane a un código solicitado.
- Color usa su analizador local y expira a los 10 segundos.
- La distancia prioriza una lectura ultrasónica válida de menos de 2 segundos. Sin ella no inventa una medición.
- Qwen3 queda reservado a conversación general y tiene un límite de 25 segundos.

## Pruebas

`IntentRouterTest` cubre signos, tildes, mayúsculas, cortesía, sinónimos, expresiones indirectas, percepción, obstáculos, distancia, OCR, códigos, color, contactos, negaciones, cancelación, confirmación, SOS y conversación general. `VoiceContactFlowTest` cubre números dictados, doble/triple, validación, confirmación y cancelación.

Para ejecutar:

```powershell
$env:JAVA_HOME='C:\Program Files\Eclipse Adoptium\jdk-21.0.13.9-hotspot'
.\gradlew.bat --no-configuration-cache :app:testDebugUnitTest
```

La configuración del daemon se fija en JDK 21 para evitar que una extensión de VS Code aporte un JRE sin `jlink`.
