# Firmware BLE de VisionGuía

## Requisitos

- ESP32 DevKit V1 y HC-SR04.
- Arduino IDE con el paquete **esp32 by Espressif Systems 4.0.0**.
- Placa **ESP32 Dev Module**.

## Cableado

| HC-SR04 | ESP32 DevKit V1 |
|---|---|
| TRIG | GPIO12 |
| ECHO | GPIO13 mediante divisor de voltaje |
| GND | GND |
| VCC | 5V |

El pin ECHO del HC-SR04 entrega 5 V y el ESP32 solo admite 3.3 V. Usa un divisor, por ejemplo 1 kΩ entre ECHO y GPIO13 y 2 kΩ entre GPIO13 y GND. Une las tierras. GPIO12 es un pin de configuración de arranque: evita mantenerlo en nivel alto durante el reinicio.

## Cargar el firmware

1. Abre `VisionGuia_BLE.ino` en Arduino IDE.
2. Selecciona **ESP32 Dev Module**, el puerto serie del ESP32 y una velocidad de carga compatible con tu placa.
3. Verifica y carga el sketch.
4. Abre el monitor serie a **115200 baudios**. Debe anunciar `VisionGuia-ESP32`, el UUID del servicio y la característica.

La compilación también se puede comprobar desde la raíz del proyecto:

```powershell
arduino-cli compile --fqbn esp32:esp32:esp32 firmware\ble\VisionGuia_BLE
```

## Conectar desde VisionGuía

En Configuración accesible, activa **Conectar sensor**, o di «Conecta mi ESP32». Acepta los permisos Bluetooth que Android solicite y activa Bluetooth si el teléfono lo pide. No hace falta emparejar el dispositivo desde los ajustes del sistema.

La característica transmite JSON delimitado por salto de línea. Si el MTU negociado no alcanza para una trama completa, el firmware la divide en notificaciones y Android vuelve a ensamblarla antes de interpretarla.
