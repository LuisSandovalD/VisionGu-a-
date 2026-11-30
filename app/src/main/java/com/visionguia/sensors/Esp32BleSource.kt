package com.visionguia.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.visionguia.core.model.SensorReading
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

enum class BleConnectionPhase(val label: String) {
    BLUETOOTH_UNAVAILABLE("Bluetooth LE no está disponible"),
    BLUETOOTH_DISABLED("Activa el Bluetooth de tu teléfono"),
    PERMISSION_REQUIRED("Faltan permisos de Bluetooth o ubicación"),
    IDLE("Desconectado"),
    SEARCHING("Buscando sensor"),
    DEVICE_FOUND("Sensor encontrado"),
    CONNECTING("Conectando con el sensor"),
    DISCOVERING_SERVICES("Descubriendo servicios del sensor"),
    ENABLING_NOTIFICATIONS("Activando recepción de mediciones"),
    CONNECTED_NO_DATA("Conectado, esperando medición"),
    CONNECTED("Recibiendo mediciones"),
    CONNECTED_STALE("Sin lecturas recientes"),
    DISCONNECTED("Desconectado"),
    RECONNECTING("Reconectando con el sensor"),
    ERROR("No pude completar la conexión con el sensor"),
}

data class BleConnectionStatus(
    val phase: BleConnectionPhase = BleConnectionPhase.IDLE,
    val detail: String? = null,
) {
    val isConnected: Boolean
        get() = phase in setOf(
            BleConnectionPhase.CONNECTED_NO_DATA,
            BleConnectionPhase.CONNECTED,
            BleConnectionPhase.CONNECTED_STALE,
        )

    val label: String
        get() = detail ?: phase.label
}

class Esp32BleSource(
    private val context: Context,
    private val parser: Esp32ProtocolParser = Esp32ProtocolParser(),
) : SensorSource {
    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("7e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val SENSOR_UUID: UUID = UUID.fromString("7e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val TAG = "VisionGuiaBLE"
        private const val SCAN_TIMEOUT_MS = 12_000L
        private const val GATT_TIMEOUT_MS = 12_000L
        private const val MAX_RECONNECT_ATTEMPTS = 3
        const val READING_STALE_AFTER_MS = 5_000L
    }

    private val mutableReadings = MutableSharedFlow<SensorReading>(extraBufferCapacity = 32)
    override val readings: SharedFlow<SensorReading> = mutableReadings
    private val mutableConnectionState = MutableStateFlow(BleConnectionStatus())
    val connectionState: StateFlow<BleConnectionStatus> = mutableConnectionState
    private val adapter: BluetoothAdapter?
        get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val handler = Handler(Looper.getMainLooper())
    private val framer = BleMessageFramer()

    @Volatile private var started = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var reconnectAttempts = 0
    private var scanTimeout: Runnable? = null
    private var operationTimeout: Runnable? = null
    private var reconnectTask: Runnable? = null
    private var readingStaleTask: Runnable? = null
    private var hasReceivedValidReading = false

    @SuppressLint("MissingPermission")
    override suspend fun start() {
        if (started && (scanning || gatt != null || reconnectTask != null)) return

        when {
            adapter == null -> {
                started = false
                setStatus(BleConnectionPhase.BLUETOOTH_UNAVAILABLE)
                return
            }
            !hasRequiredPermissions() -> {
                started = false
                setStatus(BleConnectionPhase.PERMISSION_REQUIRED)
                return
            }
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && !isLocationEnabled() -> {
                started = false
                setStatus(BleConnectionPhase.PERMISSION_REQUIRED, "Activa la ubicación para buscar dispositivos BLE en Android 11 o anterior")
                return
            }
            adapter?.isEnabled != true -> {
                started = false
                setStatus(BleConnectionPhase.BLUETOOTH_DISABLED)
                return
            }
        }

        started = true
        reconnectAttempts = 0
        startScan()
    }

    @SuppressLint("MissingPermission")
    override suspend fun stop() {
        started = false
        cancelTimeouts()
        reconnectTask?.let(handler::removeCallbacks)
        reconnectTask = null
        cancelReadingStaleTimeout()
        hasReceivedValidReading = false

        if (scanning && hasRequiredPermissions()) {
            runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
                .onFailure { Log.w(TAG, "No se pudo detener el escaneo: ${it.message}") }
        }
        scanning = false
        gatt?.let { activeGatt ->
            gatt = null
            runCatching { activeGatt.disconnect() }
            activeGatt.close()
        }
        framer.reset()
        setStatus(BleConnectionPhase.IDLE)
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        if (!started || scanning || gatt != null) return
        if (!hasRequiredPermissions()) {
            started = false
            setStatus(BleConnectionPhase.PERMISSION_REQUIRED)
            return
        }
        if (adapter?.isEnabled != true) {
            started = false
            setStatus(BleConnectionPhase.BLUETOOTH_DISABLED)
            return
        }

        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            failAttempt("El escáner Bluetooth LE no está disponible")
            return
        }

        val phase = if (reconnectAttempts == 0) BleConnectionPhase.SEARCHING else BleConnectionPhase.RECONNECTING
        setStatus(phase)
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        try {
            scanner.startScan(
                listOf(filter),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(),
                scanCallback,
            )
            scanning = true
            Log.i(TAG, "Escaneo BLE iniciado; filtro de servicio $SERVICE_UUID")
            cancelScanTimeout()
            scanTimeout = Runnable {
                if (!scanning) return@Runnable
                stopScan()
                started = false
                setStatus(
                    BleConnectionPhase.ERROR,
                    if (reconnectAttempts == 0) "No encontré el sensor. Comprueba que esté encendido y anunciando el servicio BLE."
                    else "Se perdió la conexión y no encontré el sensor para reconectar.",
                )
            }.also { handler.postDelayed(it, SCAN_TIMEOUT_MS) }
        } catch (error: SecurityException) {
            scanning = false
            started = false
            setStatus(BleConnectionPhase.PERMISSION_REQUIRED)
            Log.e(TAG, "Permiso denegado al iniciar el escaneo BLE", error)
        } catch (error: RuntimeException) {
            scanning = false
            failAttempt("No se pudo iniciar el escaneo BLE: ${error.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        cancelScanTimeout()
        if (scanning && hasRequiredPermissions()) {
            runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
                .onFailure { Log.w(TAG, "Error al detener el escaneo BLE: ${it.message}") }
        }
        scanning = false
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!started || !hasRequiredPermissions() || gatt != null) return
            stopScan()
            setStatus(BleConnectionPhase.DEVICE_FOUND)
            Log.i(TAG, "Dispositivo BLE encontrado: ${result.device.address}")
            setStatus(BleConnectionPhase.CONNECTING)
            try {
                gatt = result.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
                if (gatt == null) failAttempt("Android no pudo iniciar la conexión GATT")
                else armOperationTimeout(gatt!!, "conexión GATT")
            } catch (error: SecurityException) {
                started = false
                setStatus(BleConnectionPhase.PERMISSION_REQUIRED)
                Log.e(TAG, "Permiso denegado al conectar por GATT", error)
            } catch (error: RuntimeException) {
                failAttempt("No se pudo iniciar la conexión GATT: ${error.message}")
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            cancelScanTimeout()
            Log.e(TAG, "Escaneo BLE falló; código=$errorCode")
            failAttempt("El escaneo BLE falló (código $errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(
            callbackGatt: BluetoothGatt,
            status: Int,
            newState: Int,
        ) {
            if (callbackGatt !== gatt) {
                callbackGatt.close()
                return
            }
            cancelOperationTimeout()
            Log.i(TAG, "Cambio GATT: status=$status, state=$newState")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failAttempt("Conexión GATT rechazada (estado $status)", callbackGatt)
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.i(TAG, "Conexión LE establecida; solicitando MTU 185")
                    setStatus(BleConnectionPhase.DISCOVERING_SERVICES)
                    armOperationTimeout(callbackGatt, "negociación MTU y descubrimiento de servicios")
                    val requested = try {
                        callbackGatt.requestMtu(185)
                    } catch (error: SecurityException) {
                        failAttempt("Permiso Bluetooth insuficiente para negociar MTU", callbackGatt)
                        false
                    }
                    if (!requested) discoverServices(callbackGatt)
                }
                BluetoothProfile.STATE_DISCONNECTED ->
                    failAttempt("Se perdió la conexión con el sensor", callbackGatt)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(callbackGatt: BluetoothGatt, mtu: Int, status: Int) {
            if (callbackGatt !== gatt) return
            Log.i(TAG, "Transporte: MTU negociado=$mtu, carga útil máxima=${(mtu - 3).coerceAtLeast(0)} bytes, status=$status")
            discoverServices(callbackGatt)
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(callbackGatt: BluetoothGatt, status: Int) {
            if (callbackGatt !== gatt) return
            cancelOperationTimeout()
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failAttempt("El descubrimiento de servicios GATT falló (estado $status)", callbackGatt)
                return
            }

            val service = callbackGatt.getService(SERVICE_UUID)
            val characteristic = service?.getCharacteristic(SENSOR_UUID)
            if (characteristic == null) {
                failAttempt("El sensor no ofrece el servicio o la característica esperados", callbackGatt)
                return
            }
            if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0) {
                failAttempt("La característica del sensor no admite notificaciones", callbackGatt)
                return
            }

            val notificationEnabled = callbackGatt.setCharacteristicNotification(characteristic, true)
            if (!notificationEnabled) {
                failAttempt("Android no pudo habilitar las notificaciones GATT", callbackGatt)
                return
            }
            val descriptor = characteristic.getDescriptor(CCCD_UUID)
            if (descriptor == null) {
                failAttempt("No se encontró el descriptor CCCD de notificaciones", callbackGatt)
                return
            }

            setStatus(BleConnectionPhase.ENABLING_NOTIFICATIONS)
            val writeStarted = try {
                if (Build.VERSION.SDK_INT >= 33) {
                    callbackGatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    writeLegacyDescriptor(callbackGatt, descriptor)
                }
            } catch (error: SecurityException) {
                failAttempt("Permiso Bluetooth insuficiente para suscribirse a las mediciones", callbackGatt)
                false
            }
            if (!writeStarted) {
                failAttempt("No se pudo escribir el descriptor CCCD", callbackGatt)
                return
            }
            armOperationTimeout(callbackGatt, "suscripción a notificaciones")
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            callbackGatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (callbackGatt !== gatt || descriptor.uuid != CCCD_UUID) return
            cancelOperationTimeout()
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failAttempt("La suscripción CCCD fue rechazada (estado $status)", callbackGatt)
                return
            }
            reconnectAttempts = 0
            framer.reset()
            cancelReadingStaleTimeout()
            hasReceivedValidReading = false
            setStatus(BleConnectionPhase.CONNECTED_NO_DATA)
            Log.i(TAG, "Suscripción: servicios y CCCD confirmados; conexión lista para recibir datos")
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(
            callbackGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (callbackGatt === gatt && characteristic.uuid == SENSOR_UUID) consume(characteristic.value ?: byteArrayOf())
        }

        override fun onCharacteristicChanged(
            callbackGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (callbackGatt === gatt && characteristic.uuid == SENSOR_UUID) consume(value)
        }
    }

    @SuppressLint("MissingPermission")
    private fun discoverServices(activeGatt: BluetoothGatt) {
        if (activeGatt !== gatt) return
        cancelOperationTimeout()
        setStatus(BleConnectionPhase.DISCOVERING_SERVICES)
        armOperationTimeout(activeGatt, "descubrimiento de servicios")
        val startedDiscovery = try {
            activeGatt.discoverServices()
        } catch (error: SecurityException) {
            failAttempt("Permiso Bluetooth insuficiente para descubrir servicios", activeGatt)
            false
        }
        if (!startedDiscovery) failAttempt("Android no pudo iniciar el descubrimiento de servicios", activeGatt)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun writeLegacyDescriptor(activeGatt: BluetoothGatt, descriptor: BluetoothGattDescriptor): Boolean {
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return activeGatt.writeDescriptor(descriptor)
    }

    private fun consume(bytes: ByteArray) {
        val preview = bytes.toString(Charsets.UTF_8).replace("\n", "\\n").take(160)
        Log.d(TAG, "Transporte: notificación recibida bytes=${bytes.size}, contenido='$preview'")
        val messages = framer.append(bytes)
        Log.d(TAG, "Framing: tramas completas=${messages.size}, bytes pendientes=${framer.pendingByteCount}")
        messages.forEach { message ->
            val result = parser.parse(message, "esp32-ble")
            result.onSuccess { reading ->
                val phase = when {
                    reading.distanceCm != null -> {
                        hasReceivedValidReading = true
                        BleConnectionPhase.CONNECTED
                    }
                    hasReceivedValidReading -> mutableConnectionState.value.phase
                    else -> BleConnectionPhase.CONNECTED_NO_DATA
                }
                setStatus(phase)
                if (reading.distanceCm != null) armReadingStaleTimeout()
                Log.i(TAG, "Parser: medición válida distancia=${reading.distanceCm}, ángulo=${reading.angleDegrees}, recibidaEn=${reading.timestamp}")
                if (!mutableReadings.tryEmit(reading)) {
                    Log.w(TAG, "Entrega: no se pudo publicar la medición al ViewModel")
                } else {
                    Log.d(TAG, "Entrega: medición publicada al flujo de la interfaz")
                }
            }.onFailure { error ->
                Log.w(TAG, "Parser: trama inválida descartada (${error.message}); contenido='${message.take(160)}'")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun failAttempt(message: String, failedGatt: BluetoothGatt? = gatt) {
        Log.e(TAG, message)
        cancelTimeouts()
        cancelReadingStaleTimeout()
        hasReceivedValidReading = false
        framer.reset()
        if (scanning) stopScan()
        if (failedGatt != null) {
            if (gatt === failedGatt) gatt = null
            try {
                if (hasRequiredPermissions()) failedGatt.disconnect()
                failedGatt.close()
            } catch (error: SecurityException) {
                Log.e(TAG, "No se pudo liberar GATT por permisos Bluetooth insuficientes", error)
            }
        }
        if (!started) {
            setStatus(BleConnectionPhase.ERROR, message)
            return
        }
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            started = false
            setStatus(BleConnectionPhase.ERROR, message)
            return
        }

        reconnectAttempts += 1
        setStatus(BleConnectionPhase.RECONNECTING, "Reintentando conexión (${reconnectAttempts}/$MAX_RECONNECT_ATTEMPTS)")
        val delayMs = 750L * reconnectAttempts
        reconnectTask = Runnable {
            reconnectTask = null
            startScan()
        }.also { handler.postDelayed(it, delayMs) }
    }

    private fun armOperationTimeout(activeGatt: BluetoothGatt, operation: String) {
        cancelOperationTimeout()
        operationTimeout = Runnable {
            if (gatt === activeGatt) failAttempt("Tiempo agotado durante $operation", activeGatt)
        }.also { handler.postDelayed(it, GATT_TIMEOUT_MS) }
    }

    private fun cancelOperationTimeout() {
        operationTimeout?.let(handler::removeCallbacks)
        operationTimeout = null
    }

    private fun cancelScanTimeout() {
        scanTimeout?.let(handler::removeCallbacks)
        scanTimeout = null
    }

    private fun cancelTimeouts() {
        cancelScanTimeout()
        cancelOperationTimeout()
    }

    private fun armReadingStaleTimeout() {
        cancelReadingStaleTimeout()
        readingStaleTask = Runnable {
            readingStaleTask = null
            if (started && gatt != null && mutableConnectionState.value.phase == BleConnectionPhase.CONNECTED) {
                setStatus(BleConnectionPhase.CONNECTED_STALE)
                Log.w(TAG, "Entrega: no se reciben mediciones desde hace ${READING_STALE_AFTER_MS}ms")
            }
        }.also { handler.postDelayed(it, READING_STALE_AFTER_MS) }
    }

    private fun cancelReadingStaleTimeout() {
        readingStaleTask?.let(handler::removeCallbacks)
        readingStaleTask = null
    }

    private fun setStatus(phase: BleConnectionPhase, detail: String? = null) {
        val next = BleConnectionStatus(phase, detail)
        if (mutableConnectionState.value == next) return
        mutableConnectionState.value = next
        Log.i(TAG, "Estado: ${next.phase}; ${next.label}")
    }

    private fun hasRequiredPermissions(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun isLocationEnabled(): Boolean {
        val locationManager = context.getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            locationManager.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }
}
