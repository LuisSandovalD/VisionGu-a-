# Rediseño de accesibilidad de VisionGuía

## Auditoría inicial

La pantalla principal mostraba la cámara a pantalla completa, estados internos en inglés (`IDLE`, `THINKING`), disponibilidad de Vosk/YOLO/LLM, cantidad de detecciones y dos campos de escritura para el contacto SOS. La jerarquía dependía de la vista, la cámara seguía representándose aunque solo se necesitara su análisis y no había recuperación temporal para las solicitudes visuales o conversacionales.

Las funciones de voz, TTS, CameraX, YOLO, OCR, códigos, color, ESP32, Room, SOS y LLM ya existían. Se conservaron las optimizaciones de búfer, ejecutor único, adaptación térmica, reutilización de memoria ONNX, límites de anuncios y reconexión BLE presentes en la copia local.

## Cambios aplicados

- Inicio minimalista con identidad, estado humano en español, mensaje actual, botón de voz de 168 dp, detener, repetir, SOS, ayuda y configuración.
- Eliminación de estados técnicos, métricas de modelos, conteos de objetos y formularios manuales de la interfaz cotidiana.
- Vista de cámara oculta en inicio. CameraX puede enlazar únicamente `ImageAnalysis`; la vista previa se habilita expresamente en Configuración para diagnóstico.
- Cámara activa solo durante lectura, color, búsqueda, descripción, navegación/modo caminar o vista previa solicitada.
- Etiquetas semánticas, roles, descripciones de estado y objetivos táctiles mínimos de 48 dp. Los controles principales usan entre 56 y 168 dp.
- Diseño adaptable a fuentes del sistema y escalado adicional de 100 %, 125 % o 150 %, con contenido desplazable.
- Tema claro, oscuro, del sistema y alto contraste. La selección persiste en DataStore.
- Tonos breves y vibración configurables, además de TTS y TalkBack.
- Estado de sensor expresado como “Sensor conectado/desconectado”, sin exponer detalles técnicos.
- Ayuda por categorías con ejemplos naturales; no se presenta una lista cerrada de comandos.

## Contraste y sistema visual

El modo normal utiliza azul profundo sobre blanco y superficies claras u oscuras con pares de color de Material 3. Alto contraste usa fondo negro, texto blanco y acción primaria amarilla con contenido negro. La información importante tiene texto además de color. No se añadieron degradados, transparencias decorativas, animaciones continuas ni efectos pesados.

## Seguridad y autonomía

SOS conserva confirmación verbal y cuenta regresiva cancelable. El alta y cambio del contacto principal se realiza por voz: nombre, número dictado, lectura de comprobación y confirmación. La eliminación también exige confirmación. Negaciones como “no actives la emergencia” o “no llames a nadie” cancelan y nunca activan acciones.

La aplicación continúa indicando que complementa, y no reemplaza, el bastón, perro guía o entrenamiento de orientación y movilidad. Las estimaciones visuales se describen como aproximadas.

## Validación manual recomendada

1. Activar TalkBack y recorrer Inicio, Configuración y Ayuda en orden.
2. Probar fuentes del sistema al 200 % junto con cada escala interna.
3. Comprobar claro, oscuro y alto contraste con Accessibility Scanner.
4. Denegar y conceder cámara/micrófono, verificando mensajes de recuperación.
5. Validar tonos y vibración en un dispositivo físico.
6. Ejecutar los escenarios de voz de [voice-interaction.md](voice-interaction.md).

Las pruebas instrumentadas se compilan, pero la validación definitiva con TalkBack, sensores, cámara, latencia, sesiones de 5/15/30 minutos y personas con discapacidad visual requiere dispositivo físico, consentimiento y condiciones seguras.
