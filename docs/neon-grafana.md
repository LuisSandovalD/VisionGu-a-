# Neon PostgreSQL, FastAPI y Grafana

## Estado implementado

- Proyecto Neon gratuito: `visionguia` (`gentle-pine-09073597`), región `aws-us-east-1`, PostgreSQL 18 y compute 0.25 CU.
- Base de datos: `visionguia`.
- Migración Alembic aplicada: `0001`.
- API FastAPI segura con credencial aleatoria por instalación; la credencial se genera en Android y nunca se incluye en el APK.
- Rol PostgreSQL `visionguia_grafana` con `CONNECT`, `USAGE` y `SELECT`; una prueba real confirmó que no puede escribir.
- Room 3 conserva contactos/lugares y añade una cola local de telemetría mediante la migración no destructiva `2 -> 3`.
- WorkManager sincroniza lotes idempotentes solo con red y consentimiento activo.
- Grafana se aprovisiona por archivos con los dashboards **Seguridad y alertas** y **Uso y funcionamiento**.

## Modelo de datos

`app_installations` identifica una instalación mediante UUID y hash HMAC de su token. No almacena nombre, correo, teléfono ni identificadores publicitarios. `sync_batches` agrupa envíos y `telemetry_events` conserva los campos comunes. Las tablas `obstacle_events`, `alert_events`, `sos_events`, `sensor_events` y `device_health_events` mantienen detalles tipados en relaciones uno a uno. Todas dependen de la instalación con borrado en cascada.

La API acepta solamente cinco categorías:

- detecciones: etiqueta, confianza, dirección aproximada y cantidad;
- alertas: nivel y distancia, si existe;
- SOS: estado, sin contacto ni ubicación;
- sensores: tipo, distancia, ángulo, confianza y conexión;
- funcionamiento: batería, estado de la app, red general, sensor conectado y cola pendiente.

No se envían imágenes, audio, texto hablado, conversaciones, contactos, números telefónicos ni coordenadas. Al desactivar la telemetría se borra la cola local, se detienen los trabajos y se solicita al backend borrar la instalación y todos sus eventos en cascada. Si no hay red, WorkManager reintenta la eliminación.

## Secretos

`.env` y `.env.local` están ignorados por Git. `.env.example` solo contiene marcadores. El APK contiene únicamente la URL del backend; la contraseña de Neon, el pepper de tokens y las contraseñas de Grafana permanecen en el servidor. Para regenerar el archivo local desde la sesión autenticada:

```powershell
neon env pull --project-id gentle-pine-09073597 --branch main --no-analytics
python scripts\configure_env.py
```

No imprimas ni confirmes esos archivos. Si alguno se expone, rota la contraseña del rol correspondiente y vuelve a generar los secretos.

## Repetir backend y migraciones

```powershell
py -3.11 -m venv backend\.venv
backend\.venv\Scripts\python.exe -m pip install -r backend\requirements-dev.txt
cd backend
.\.venv\Scripts\python.exe -m alembic upgrade head
.\.venv\Scripts\python.exe -m scripts.provision_grafana_role
.\.venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000
```

`alembic upgrade head` es aditivo en la revisión actual. No ejecutes `alembic downgrade` en producción: la reversión `0001 -> base` elimina todas las tablas y es destructiva.

Pruebas:

```powershell
cd backend
.\.venv\Scripts\python.exe -m ruff check app tests scripts
.\.venv\Scripts\python.exe -m pytest -q
.\.venv\Scripts\python.exe -m alembic check
# Con uvicorn activo en el puerto 8000:
.\.venv\Scripts\python.exe -m scripts.smoke_test
```

El smoke test crea una instalación temporal, comprueba token inválido, escribe los cinco eventos, comprueba idempotencia y relaciones, valida el rol de solo lectura y elimina todos los registros de prueba.

## Android

La URL se configura con `VISIONGUIA_API_URL`, sin credenciales. En este equipo `local.properties` apunta a `http://127.0.0.1:8000`. El teléfono usa el reenvío USB de ADB para llegar al backend del PC. Reinicia el reenvío cada vez que vuelvas a conectar el teléfono:

```powershell
.\scripts\connect_android_usb.ps1
```

En el emulador también puedes usar `http://10.0.2.2:8000`. Para sincronizar desde un teléfono fuera de la conexión USB, publica el backend tras HTTPS y configura esa URL en la compilación. El manifiesto release exige HTTPS.

```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug
```

En la app abre **Configuración > Privacidad y datos > Compartir telemetría opcional**. Está desactivada por defecto.

## Grafana nativo en Windows

Desde la raíz del proyecto, ejecuta:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\setup_observability.ps1
```

- API: `http://localhost:8000/health`
- Grafana en este equipo: `http://localhost:3001`, configurado en `GRAFANA_PORT` porque el 3000 ya estaba ocupado.
- Usuario y contraseña: variables `GRAFANA_ADMIN_USER` y `GRAFANA_ADMIN_PASSWORD` del `.env` ignorado.

El arranque descarga Grafana OSS 12.4.16 con Python 3.13, verifica su SHA-256 y lo extrae bajo `grafana/data/runtime`. Esta versión incluye el conector PostgreSQL dentro de Grafana. VisionGuía guarda sus datos de Grafana en `grafana/data/windows-12` y usa SSL hacia Neon con su rol de solo lectura. Para consultar todos los paneles con datos temporales de prueba:

```powershell
cd backend
.\.venv\Scripts\python.exe -m scripts.smoke_test --grafana
```

En ejecuciones posteriores puedes iniciar cada proceso con `scripts\start_backend_windows.ps1` y `scripts\start_grafana_windows.ps1`.

Si Grafana registra que Control de aplicaciones bloqueó `gpx_grafana_postgresql_datasource_windows_amd64.exe`, el administrador de Windows debe revisar y autorizar el complemento PostgreSQL oficial según la política del equipo. Ejecuta primero `python -m scripts.smoke_test` desde el entorno virtual del backend para comprobar las consultas directamente en Neon mientras se resuelve el permiso.

## Verificaciones realizadas el 30 de noviembre de 2026

- CLI Neon 9.10.0 autenticada y proyecto gratuito creado.
- Conexión TLS a Neon y migración `0001 (head)` verificadas.
- `alembic check`: sin diferencias entre modelos y base.
- Rol Grafana: lectura correcta y escritura rechazada.
- FastAPI: `/health`, registro, autorización, lotes, duplicados y borrado probados contra Neon.
- Backend: pruebas unitarias y Ruff correctos.
- Android: pruebas unitarias, lint, APK debug y compilación de pruebas instrumentadas correctos.
- Las 13 consultas de ambos dashboards devolvieron resultados en Neon con el usuario de solo lectura y una instalación temporal. La prueba eliminó los eventos temporales.
- Grafana 13.3.0 responde en el puerto 3001 y su API devuelve ambos dashboards aprovisionados, con 8 y 5 paneles. Windows bloqueó el ejecutable del complemento PostgreSQL y el datasource respondió `404 Plugin not registered`. La visualización de datos dentro de Grafana requiere que el complemento pueda ejecutarse.
- Las pruebas con un teléfono y un ESP32 siguen pendientes de conectar los dispositivos.

