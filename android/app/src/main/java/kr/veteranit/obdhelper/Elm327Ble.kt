package kr.veteranit.obdhelper

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.UUID

/**
 * BLE 방식 ELM327 어댑터(KONNWEI BT 5.0 등)와 통신한다.
 * 명령을 보내고 ELM327 프롬프트('>')가 올 때까지 응답을 모은다.
 */
@SuppressLint("MissingPermission")
class Elm327Ble(
    private val context: Context,
    private val device: BluetoothDevice,
    private val log: (String) -> Unit,
) {
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val buffer = StringBuilder()
    @Volatile private var pending: CompletableDeferred<String>? = null
    @Volatile private var ready: CompletableDeferred<Unit>? = null
    private val mutex = Mutex()

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> g.discoverServices()
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val err = IOException("연결 끊김 (status=$status)")
                    ready?.completeExceptionally(err)
                    pending?.completeExceptionally(err)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val pair = findCharacteristics(g)
            if (pair == null) {
                ready?.completeExceptionally(IOException("OBD 통신 채널을 찾지 못했습니다"))
                return
            }
            val (notifyC, writeC) = pair
            writeChar = writeC
            log("통신 채널: 수신 ${notifyC.uuid.short()} / 송신 ${writeC.uuid.short()}")
            g.setCharacteristicNotification(notifyC, true)
            val cccd = notifyC.getDescriptor(CCCD)
            if (cccd == null) {
                ready?.complete(Unit)
                return
            }
            val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, value)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            ready?.complete(Unit)
        }

        // Android 12 이하
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            c.value?.let { onData(it) }
        }

        // Android 13 이상
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onData(value)
        }
    }

    private fun onData(bytes: ByteArray) {
        val text = String(bytes, Charsets.US_ASCII)
        synchronized(buffer) {
            buffer.append(text)
            val idx = buffer.indexOf(">")
            if (idx >= 0) {
                val response = buffer.substring(0, idx)
                buffer.clear()
                pending?.complete(response)
            }
        }
    }

    suspend fun connect() {
        val r = CompletableDeferred<Unit>()
        ready = r
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        try {
            withTimeout(15_000) { r.await() }
        } catch (e: TimeoutCancellationException) {
            close()
            throw IOException("연결 시간 초과")
        }
    }

    /** 명령을 보내고 정리된 응답 문자열을 돌려준다. */
    suspend fun send(cmd: String, timeoutMs: Long = 3_000): String = mutex.withLock {
        val g = gatt ?: throw IOException("연결되어 있지 않습니다")
        val c = writeChar ?: throw IOException("송신 채널이 없습니다")
        synchronized(buffer) { buffer.clear() }
        val d = CompletableDeferred<String>()
        pending = d

        val bytes = (cmd + "\r").toByteArray(Charsets.US_ASCII)
        val type = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, bytes, type)
        } else {
            @Suppress("DEPRECATION")
            c.writeType = type
            @Suppress("DEPRECATION")
            c.value = bytes
            @Suppress("DEPRECATION")
            g.writeCharacteristic(c)
        }

        try {
            val raw = withTimeout(timeoutMs) { d.await() }
            clean(raw, cmd)
        } catch (e: TimeoutCancellationException) {
            throw IOException("응답 없음: $cmd")
        } finally {
            pending = null
        }
    }

    fun close() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        writeChar = null
    }

    /** 에코된 명령과 빈 줄을 지우고 줄바꿈을 \n으로 통일한다. */
    private fun clean(raw: String, cmd: String): String =
        raw.replace("\r", "\n")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(cmd, ignoreCase = true) }
            .joinToString("\n")

    private fun findCharacteristics(
        g: BluetoothGatt,
    ): Pair<BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        // 1) 흔한 ELM327 BLE 구성 먼저
        for ((svc, notifyId, writeId) in KNOWN_LAYOUTS) {
            val s = g.getService(uuid16(svc)) ?: continue
            val n = s.getCharacteristic(uuid16(notifyId)) ?: continue
            val w = s.getCharacteristic(uuid16(writeId)) ?: continue
            return n to w
        }
        // 2) 그 밖에는 알림 + 쓰기 특성이 같이 있는 첫 서비스
        for (s in g.services) {
            if (s.uuid in STANDARD_SERVICES) continue
            val n = s.characteristics.firstOrNull {
                it.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            } ?: continue
            val w = s.characteristics.firstOrNull {
                it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            } ?: continue
            return n to w
        }
        return null
    }

    private fun UUID.short(): String = toString().substring(4, 8).uppercase()

    companion object {
        private fun uuid16(id: Int): UUID =
            UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", id))

        private val CCCD: UUID = uuid16(0x2902)

        // (서비스, 수신 특성, 송신 특성)
        private val KNOWN_LAYOUTS = listOf(
            Triple(0xFFF0, 0xFFF1, 0xFFF2),
            Triple(0xFFE0, 0xFFE1, 0xFFE1),
            Triple(0x18F0, 0x2AF0, 0x2AF1),
        )

        private val STANDARD_SERVICES = setOf(uuid16(0x1800), uuid16(0x1801), uuid16(0x180A))
    }
}
