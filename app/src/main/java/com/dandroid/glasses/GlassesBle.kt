package com.dandroid.glasses

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.ParcelUuid
import java.util.UUID

/** All state and GATT operations are serialized on the handler, including callbacks. */
@SuppressLint("MissingPermission")
internal class GlassesBle(
    private val context: Context,
    private val handler: Handler,
    private val listener: Listener,
) {
    data class Device(val address: String, val name: String, val rssi: Int, val compatible: Boolean)

    interface Listener {
        fun onScanComplete(error: String?)
        fun onDevice(device: Device)
        fun onReady()
        fun onDisconnected(reason: String)
        fun onControl(message: String)
        fun onMic(samples: ShortArray)
    }

    private enum class Phase { IDLE, CONNECTING, MTU, SERVICES, CONTROL, MICROPHONE, READY }

    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var scan: ScanCallback? = null
    private var scanner: BluetoothLeScanner? = null
    private val scanTimeout = Runnable { finishScan() }
    private var gatt: BluetoothGatt? = null
    private var phase = Phase.IDLE
    private var control: BluetoothGattCharacteristic? = null
    private var mic: BluetoothGattCharacteristic? = null
    private var speaker: BluetoothGattCharacteristic? = null
    private var lastSequence: Int? = null
    private var lastControlWrite = false
    private val timeout = Runnable { fail(context.getString(R.string.glasses_link_timeout)) }
    private val commands = ArrayDeque<String>()
    private val audio = ArrayDeque<ByteArray>()
    private var frame = ShortArray(FRAME_SAMPLES)
    private var frameSize = 0
    private var codec = GlassesAudio()
    private var writing = false
    private val drain = Runnable { writeNext() }
    private val writeTimeout = Runnable { fail(context.getString(R.string.glasses_link_timeout)) }
    private val audioTail = Runnable {
        if (frameSize != 0) {
            frame.fill(0, frameSize)
            queueFrame()
            if (!handler.hasCallbacks(drain)) writeNext()
        }
    }

    fun scan() {
        stopScan()
        try {
            val radio = adapter
            if (radio == null) return finishScan(context.getString(R.string.glasses_no_bluetooth))
            val activeScanner = radio.bluetoothLeScanner
                ?: return finishScan(context.getString(R.string.glasses_bluetooth_off))
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    handler.post {
                        if (scan !== this) return@post
                        val name = result.scanRecord?.deviceName.orEmpty()
                        val ids = result.scanRecord?.serviceUuids.orEmpty()
                        val dani = ParcelUuid(SERVICE) in ids || name.startsWith("Dani-", true)
                        val dan = DAN_SERVICE in ids || name.startsWith("DAN-", true)
                        if (dani || dan) {
                            listener.onDevice(Device(result.device.address,
                                name.ifBlank { if (dani) "Dani" else "DAN" }, result.rssi, dani))
                        }
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    handler.post {
                        if (scan === this) finishScan(context.getString(R.string.glasses_scan_failed, errorCode))
                    }
                }
            }
            scanner = activeScanner
            scan = callback
            activeScanner.startScan(null, ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            handler.postDelayed(scanTimeout, 8_000L)
        } catch (_: SecurityException) {
            finishScan(context.getString(R.string.glasses_permission))
        } catch (_: IllegalStateException) {
            finishScan(context.getString(R.string.glasses_bluetooth_off))
        }
    }

    fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        scan?.let { callback -> runCatching { scanner?.stopScan(callback) } }
        scan = null
        scanner = null
    }

    private fun finishScan(error: String? = null) {
        stopScan()
        listener.onScanComplete(error)
    }

    fun connect(device: Device) {
        close()
        phase = Phase.CONNECTING
        handler.postDelayed(timeout, 25_000L)
        try {
            val radio = adapter
            if (radio?.isEnabled != true) {
                fail(context.getString(R.string.glasses_bluetooth_off))
                return
            }
            gatt = radio.getRemoteDevice(device.address)
                .connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) fail(context.getString(R.string.glasses_link_failed))
        } catch (_: SecurityException) {
            fail(context.getString(R.string.glasses_permission))
        } catch (_: IllegalArgumentException) {
            fail(context.getString(R.string.glasses_link_failed))
        }
    }

    fun close() {
        stopScan()
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(drain)
        handler.removeCallbacks(writeTimeout)
        handler.removeCallbacks(audioTail)
        val old = gatt
        gatt = null
        runCatching { old?.disconnect() }
        runCatching { old?.close() }
        phase = Phase.IDLE
        control = null
        mic = null
        speaker = null
        writing = false
        commands.clear()
        audio.clear()
        frameSize = 0
        codec = GlassesAudio()
        lastSequence = null
    }

    private fun fail(reason: String) {
        close()
        listener.onDisconnected(reason)
    }

    private inline fun withLink(link: BluetoothGatt, crossinline action: () -> Unit) {
        handler.post {
            if (gatt === link) {
                try {
                    action()
                } catch (_: SecurityException) {
                    fail(context.getString(R.string.glasses_permission))
                } catch (_: IllegalStateException) {
                    fail(context.getString(R.string.glasses_link_failed))
                }
            }
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) =
            withLink(link) {
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    fail(context.getString(R.string.glasses_gatt_error, status))
                } else if (newState == BluetoothProfile.STATE_CONNECTED && phase == Phase.CONNECTING) {
                    phase = Phase.MTU
                    link.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    if (!link.requestMtu(517)) fail(context.getString(R.string.glasses_mtu_failed))
                }
            }

        override fun onMtuChanged(link: BluetoothGatt, mtu: Int, status: Int) = withLink(link) {
            if (phase != Phase.MTU) return@withLink
            if (status != BluetoothGatt.GATT_SUCCESS || mtu < FRAME_BYTES + 3) {
                fail(context.getString(R.string.glasses_mtu_failed))
                return@withLink
            }
            phase = Phase.SERVICES
            if (!link.discoverServices()) fail(context.getString(R.string.glasses_link_failed))
        }

        override fun onServicesDiscovered(link: BluetoothGatt, status: Int) = withLink(link) {
            if (phase != Phase.SERVICES) return@withLink
            val service = link.getService(SERVICE)
            val ctrl = service?.getCharacteristic(CONTROL)
            val microphone = service?.getCharacteristic(MIC)
            val output = service?.getCharacteristic(SPEAKER)
            if (status != BluetoothGatt.GATT_SUCCESS || ctrl == null || microphone == null || output == null ||
                ctrl.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0 ||
                output.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE == 0
            ) {
                fail(context.getString(R.string.glasses_missing_channels))
                return@withLink
            }
            control = ctrl
            mic = microphone
            speaker = output
            phase = Phase.CONTROL
            enableNotifications(link, ctrl)
        }

        override fun onDescriptorWrite(link: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            withLink(link) {
                val expected = when (phase) {
                    Phase.CONTROL -> control
                    Phase.MICROPHONE -> mic
                    else -> return@withLink
                }
                if (descriptor.uuid != CCCD || descriptor.characteristic != expected) return@withLink
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail(context.getString(R.string.glasses_notifications_failed))
                } else if (phase == Phase.CONTROL) {
                    phase = Phase.MICROPHONE
                    enableNotifications(link, checkNotNull(mic))
                } else {
                    handler.removeCallbacks(timeout)
                    phase = Phase.READY
                    command("mic off")
                    listener.onReady()
                }
            }

        override fun onCharacteristicChanged(link: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
            value: ByteArray) = withLink(link) {
            when (characteristic.uuid) {
                CONTROL -> listener.onControl(value.toString(Charsets.UTF_8))
                MIC -> if (phase == Phase.READY) microphonePacket(value)
            }
        }

        override fun onCharacteristicWrite(link: BluetoothGatt, characteristic: BluetoothGattCharacteristic,
            status: Int) = withLink(link) {
            if (!writing || characteristic.uuid != (if (lastControlWrite) CONTROL else SPEAKER)) return@withLink
            handler.removeCallbacks(writeTimeout)
            writing = false
            if (status != BluetoothGatt.GATT_SUCCESS && lastControlWrite) {
                fail(context.getString(R.string.glasses_write_failed))
                return@withLink
            }
            handler.postDelayed(drain, if (lastControlWrite || commands.isNotEmpty()) 0L else 20L)
        }
    }

    private fun enableNotifications(link: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val descriptor = characteristic.getDescriptor(CCCD)
        if (descriptor == null || characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0 ||
            !link.setCharacteristicNotification(characteristic, true) ||
            link.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) != BluetoothStatusCodes.SUCCESS
        ) fail(context.getString(R.string.glasses_notifications_failed))
    }

    private fun microphonePacket(packet: ByteArray) {
        val (sequence, pcm) = GlassesAudio.decode(packet) ?: return
        val gap = lastSequence?.let { (sequence - it - 1) and 0xffff } ?: 0
        lastSequence = sequence
        if (gap in 1..50) listener.onMic(ShortArray(gap * FRAME_SAMPLES))
        listener.onMic(pcm)
    }

    fun command(text: String) {
        if (phase != Phase.READY) return
        if (text.startsWith("mic ")) lastSequence = null
        commands.addLast(text)
        handler.removeCallbacks(drain)
        writeNext()
    }

    fun play(samples: ShortArray) {
        if (phase != Phase.READY) return
        for (sample in samples) {
            frame[frameSize++] = sample
            if (frameSize == FRAME_SAMPLES) queueFrame()
        }
        handler.removeCallbacks(audioTail)
        if (frameSize != 0) handler.postDelayed(audioTail, 80L)
        if (!handler.hasCallbacks(drain)) writeNext()
    }

    private fun queueFrame() {
        // Each packet carries its own codec state, so skipping an old packet is safe.
        if (audio.size == 500) audio.removeFirst()
        audio.addLast(codec.encode(frame))
        frameSize = 0
    }

    fun flush() {
        audio.clear()
        frameSize = 0
        handler.removeCallbacks(audioTail)
        command("flush")
    }

    private fun writeNext() {
        val link = gatt ?: return
        if (phase != Phase.READY || writing) return
        val command = commands.firstOrNull()
        if (command == null && audio.isEmpty()) return
        val characteristic = (if (command != null) control else speaker) ?: return
        val result = try {
            link.writeCharacteristic(characteristic, command?.toByteArray() ?: audio.first(),
                if (command != null) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
        } catch (_: SecurityException) {
            fail(context.getString(R.string.glasses_permission))
            return
        }
        if (result == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY) {
            if (!handler.hasCallbacks(writeTimeout)) handler.postDelayed(writeTimeout, 4_000L)
            handler.postDelayed(drain, 20L)
            return
        }
        if (result != BluetoothStatusCodes.SUCCESS) {
            fail(context.getString(R.string.glasses_write_failed))
            return
        }
        if (command != null) commands.removeFirst() else audio.removeFirst()
        writing = true
        lastControlWrite = command != null
        if (!handler.hasCallbacks(writeTimeout)) handler.postDelayed(writeTimeout, 4_000L)
    }

    private companion object {
        val SERVICE: UUID = UUID.fromString("7b9a0001-3c2e-4f6a-8d1b-2e5f6a7b8c9d")
        val MIC: UUID = UUID.fromString("7b9a0002-3c2e-4f6a-8d1b-2e5f6a7b8c9d")
        val SPEAKER: UUID = UUID.fromString("7b9a0003-3c2e-4f6a-8d1b-2e5f6a7b8c9d")
        val CONTROL: UUID = UUID.fromString("7b9a0004-3c2e-4f6a-8d1b-2e5f6a7b8c9d")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val DAN_SERVICE: ParcelUuid = ParcelUuid.fromString("d4a10001-6c3b-4a5e-9e0b-0a7a5e5d0001")
    }
}
