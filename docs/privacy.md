# Privacidad

- Cámara y audio se procesan en memoria y se descartan; no se guardan por defecto.
- No se envían imágenes, voz, conversaciones, contactos ni ubicación a la nube.
- La telemetría de seguridad y funcionamiento es opcional y está desactivada por defecto. El servidor agrupa eventos mediante un identificador aleatorio por instalación.
- Con consentimiento se envían únicamente detecciones resumidas, alertas, estados SOS sin contacto ni ubicación, mediciones de sensores y salud técnica del dispositivo.
- Cada instalación usa una credencial aleatoria creada en el dispositivo; Neon solo conserva su hash HMAC.
- Al retirar el consentimiento se borra la cola Room y se solicita el borrado en cascada de los datos sincronizados. Si no hay red, WorkManager reintenta.
- Los modelos se descargan por HTTPS, se validan con SHA-256 y se almacenan en espacio privado.
- El ESP32 se conecta directamente por BLE o red local.
- Room conserva contactos de emergencia, lugares elegidos y, con consentimiento, una cola temporal de eventos pendientes.
- “Borra mi historial” elimina el historial local. Los lugares tienen una operación separada.
- `allowBackup=false`; los modelos quedan fuera de transferencia.
- Los logs de producción no incluyen contenido hablado ni notificaciones.
