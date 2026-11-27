#include <Arduino.h>
#include <BLE.h>

namespace {
constexpr char DEVICE_NAME[] = "VisionGuia-ESP32";
constexpr char SERVICE_UUID_TEXT[] = "7e400001-b5a3-f393-e0a9-e50e24dcca9e";
constexpr char CHARACTERISTIC_UUID_TEXT[] = "7e400003-b5a3-f393-e0a9-e50e24dcca9e";
constexpr uint8_t TRIG_PIN = 12;
constexpr uint8_t ECHO_PIN = 13;
constexpr uint32_t ECHO_TIMEOUT_US = 30'000;
constexpr uint32_t MEASUREMENT_INTERVAL_MS = 200;
constexpr uint16_t DEFAULT_ATT_MTU = 23;
constexpr uint8_t ATT_NOTIFICATION_OVERHEAD = 3;
constexpr uint8_t NOTIFICATION_GAP_MS = 5;

const BLEUUID SERVICE_UUID(SERVICE_UUID_TEXT);
const BLEUUID CHARACTERISTIC_UUID(CHARACTERISTIC_UUID_TEXT);
BLEServer server;
BLECharacteristic sensorCharacteristic;

String latestFrame = "{\"v\":1,\"type\":\"ultrasonic\",\"angle\":0,\"distanceCm\":null}\n";
uint16_t activeMtu = DEFAULT_ATT_MTU;
bool notificationsEnabled = false;
uint32_t lastMeasurementAt = 0;

float measureDistanceCm() {
  digitalWrite(TRIG_PIN, LOW);
  delayMicroseconds(3);
  digitalWrite(TRIG_PIN, HIGH);
  delayMicroseconds(10);
  digitalWrite(TRIG_PIN, LOW);

  const uint32_t echoDuration = pulseIn(ECHO_PIN, HIGH, ECHO_TIMEOUT_US);
  if (echoDuration == 0) return -1.0f;

  const float distanceCm = echoDuration * 0.0343f / 2.0f;
  if (distanceCm < 2.0f || distanceCm > 400.0f) return -1.0f;
  return distanceCm;
}

void updateFrame(float distanceCm) {
  char payload[96];
  if (distanceCm < 0.0f) {
    snprintf(
      payload,
      sizeof(payload),
      "{\"v\":1,\"type\":\"ultrasonic\",\"angle\":0,\"distanceCm\":null}\n"
    );
  } else {
    snprintf(
      payload,
      sizeof(payload),
      "{\"v\":1,\"type\":\"ultrasonic\",\"angle\":0,\"distanceCm\":%.1f}\n",
      distanceCm
    );
  }
  latestFrame = payload;
  sensorCharacteristic.setValue(latestFrame);
}

void notifyFrame() {
  if (!notificationsEnabled || sensorCharacteristic.getSubscribedCount() == 0) return;

  const size_t maxChunk = activeMtu > ATT_NOTIFICATION_OVERHEAD
    ? activeMtu - ATT_NOTIFICATION_OVERHEAD
    : DEFAULT_ATT_MTU - ATT_NOTIFICATION_OVERHEAD;
  const uint8_t* bytes = reinterpret_cast<const uint8_t*>(latestFrame.c_str());
  const size_t totalBytes = latestFrame.length();
  size_t offset = 0;
  uint8_t chunks = 0;

  while (offset < totalBytes) {
    const size_t chunkBytes = min(maxChunk, totalBytes - offset);
    const BTStatus status = sensorCharacteristic.notify(bytes + offset, chunkBytes);
    if (!status) {
      Serial.printf("BLE: notificación fallida (offset=%u, estado=%s)\n",
                    static_cast<unsigned>(offset), status.toString());
      return;
    }
    offset += chunkBytes;
    ++chunks;
    if (offset < totalBytes) delay(NOTIFICATION_GAP_MS);
  }

  Serial.printf("BLE: trama completa enviada en %u fragmento(s), MTU=%u\n", chunks, activeMtu);
}

void setupBle() {
  BTStatus status = BLE.begin(DEVICE_NAME);
  if (!status) {
    Serial.printf("BLE: inicialización fallida: %s\n", status.toString());
    while (true) delay(1000);
  }

  status = BLE.setMTU(247);
  if (!status) {
    Serial.printf("BLE: no se pudo fijar MTU preferido: %s\n", status.toString());
  }

  server = BLE.createServer();
  if (!server) {
    Serial.println("BLE: no se pudo crear el servidor GATT");
    while (true) delay(1000);
  }

  server.onConnect([](BLEServer&, const BLEConnInfo& connection) {
    activeMtu = connection.getMTU();
    Serial.printf("BLE: cliente conectado; MTU inicial=%u\n", activeMtu);
  });
  server.onMtuChanged([](BLEServer&, const BLEConnInfo&, uint16_t mtu) {
    activeMtu = mtu;
    Serial.printf("BLE: MTU negociado=%u, carga útil por notificación=%u\n",
                  mtu, mtu > ATT_NOTIFICATION_OVERHEAD ? mtu - ATT_NOTIFICATION_OVERHEAD : 0);
  });
  server.onDisconnect([](BLEServer& activeServer, const BLEConnInfo&, uint8_t reason) {
    notificationsEnabled = false;
    activeMtu = DEFAULT_ATT_MTU;
    Serial.printf("BLE: cliente desconectado (razón 0x%02X); reiniciando publicidad\n", reason);
    const BTStatus advertisingStatus = activeServer.startAdvertising();
    if (!advertisingStatus) {
      Serial.printf("BLE: no se pudo reiniciar publicidad: %s\n", advertisingStatus.toString());
    }
  });

  BLEService service = server.createService(SERVICE_UUID);
  sensorCharacteristic = service.createCharacteristic(
    CHARACTERISTIC_UUID,
    BLEProperty::Read | BLEProperty::Notify,
    BLEPermission::ReadOpen
  );
  if (!sensorCharacteristic) {
    Serial.println("BLE: no se pudo crear la característica de lectura/notificación");
    while (true) delay(1000);
  }
  sensorCharacteristic.setValue(latestFrame);
  sensorCharacteristic.onSubscribe([](BLECharacteristic&, const BLEConnInfo& connection, uint16_t value) {
    activeMtu = connection.getMTU();
    notificationsEnabled = (value & 0x0001) != 0;
    Serial.printf("BLE: CCCD %s; MTU=%u\n",
                  notificationsEnabled ? "suscrito" : "cancelado", activeMtu);
  });

  status = server.start();
  if (!status) {
    Serial.printf("BLE: no se pudo iniciar el servidor GATT: %s\n", status.toString());
    while (true) delay(1000);
  }

  BLEAdvertisementData advertisementData;
  advertisementData.setFlags(BLEAdvFlag::GeneralDisc | BLEAdvFlag::BrEdrNotSupported);
  advertisementData.addServiceUUID(SERVICE_UUID);
  BLEAdvertisementData scanResponseData;
  scanResponseData.setName(DEVICE_NAME);

  BLEAdvertising advertising = server.getAdvertising();
  advertising.setAdvertisementData(advertisementData);
  advertising.setScanResponseData(scanResponseData);
  advertising.setScanResponse(true);
  status = advertising.start();
  if (!status) {
    Serial.printf("BLE: no se pudo iniciar publicidad conectable: %s\n", status.toString());
    while (true) delay(1000);
  }

  Serial.printf("BLE: anunciando %s\n", DEVICE_NAME);
  Serial.printf("BLE: servicio %s\n", SERVICE_UUID_TEXT);
  Serial.printf("BLE: característica %s\n", CHARACTERISTIC_UUID_TEXT);
  Serial.println("BLE: CCCD se crea y administra mediante la API BLE 4.0 de Espressif");
}
}

void setup() {
  Serial.begin(115200);
  pinMode(TRIG_PIN, OUTPUT);
  pinMode(ECHO_PIN, INPUT);
  digitalWrite(TRIG_PIN, LOW);

  Serial.println();
  Serial.println("VisionGuia - Sensor ultrasónico BLE");
  Serial.println("HC-SR04: TRIG GPIO12, ECHO GPIO13");
  Serial.println("Comprueba que ECHO esté reducido a 3.3 V antes de conectarlo al ESP32.");
  setupBle();
}

void loop() {
  const uint32_t now = millis();
  if (now - lastMeasurementAt < MEASUREMENT_INTERVAL_MS) {
    delay(2);
    return;
  }
  lastMeasurementAt = now;

  const float distanceCm = measureDistanceCm();
  updateFrame(distanceCm);
  if (distanceCm < 0.0f) {
    Serial.println("HC-SR04: sin eco válido; se notificará distanceCm=null");
  } else {
    Serial.printf("HC-SR04: %.1f cm\n", distanceCm);
  }
  notifyFrame();
}
