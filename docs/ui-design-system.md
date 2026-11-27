# Sistema de diseño de interfaz

## Principios

El sistema se basa en Jetpack Compose y Material 3: accesibilidad primero, voz como interacción primaria, posiciones estables, jerarquía reducida y retroalimentación multimodal. No se añadieron dependencias visuales nuevas.

## Componentes

- `VisionGuiaTheme`: paletas clara, oscura y de alto contraste; respeta el modo del sistema.
- Tarjeta de estado: anuncia el estado comprensible y el último mensaje, sin detalles de implementación.
- Botón Hablar: circular, 168 dp, acción primaria y etiqueta/estado para TalkBack.
- Acciones secundarias: detener y repetir, mínimo 56 dp.
- Acción crítica: SOS en color de error, mínimo 64 dp y descripción explícita de confirmación.
- `SettingSwitch`: patrón reutilizable de título, explicación y conmutador.
- Pantalla de Ayuda: ejemplos agrupados por finalidad.

## Estados en español

| Estado interno | Presentación accesible |
|---|---|
| IDLE | Asistente disponible |
| LISTENING | Escuchando |
| PROCESSING / THINKING | Procesando tu solicitud |
| SPEAKING | Respondiendo |
| READING | Leyendo con la cámara |
| SEARCHING_OBJECT / ANALYZING_ENVIRONMENT | Analizando el entorno |
| SOS | Esperando confirmación de emergencia |
| ERROR | Necesito tu atención |

Los nombres internos nunca se muestran directamente.

## Adaptación

Todas las pantallas son desplazables y usan tipografía de Material, escalado del sistema y un multiplicador persistente de hasta 1.5. Los botones tienen texto además de color. Se evitan alturas rígidas para textos y filas de contenido denso. La vista de cámara de diagnóstico se mantiene fuera de Inicio y no es necesaria para que `ImageAnalysis` funcione.

## Preferencias persistentes

DataStore guarda tema, escala, vibración, sonido y vista previa diagnóstica. La vista previa está desactivada por defecto.
