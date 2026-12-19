package com.dandroid.glasses

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.dandroid.glasses.GlassesOutput.Channel
import com.dandroid.glasses.GlassesSetup.Step
import java.util.UUID

/** Main-thread link. The service selects an address and owns all reconnect decisions. */
@SuppressLint("MissingPermission") // Checked before connecting; every Bluetooth operation also handles revocation.
class GlassesLink(private val context: Context, private val listener: Listener) : AutoCloseable {
    interface Listener {
        fun onLog(text: String)
        fun onConnection(connected: Boolean, name: String?)
        fun onEvent(text: String)
        fun onStat(level: Int, bufferMs: Int)
        /** Consume the first [count] samples before returning; the buffer is reused. */
        fun onMicAudio(pcm: ShortArray, count: Int)
    }

    private companion object {
        val SERVICE: UUID = UUID.fromString("7b9a0001-3c2e-4f6a-8d1b-2e5f6a7b8c9d")
        val DAN_SERVICE: UUID = UUID.fromString("d4a10001-6c3b-4a5e-9e0b-0a7a5e5d0001")
        val MIC: UUID = UUID.fromString("7b9a0002-3c2e-4f6a-8d1b-2e5f6a7b8c9d")
        val SPK: UUID = UUID.fromString("7b9a0003-3c2e-4f6a-8d1b-2e5f6a7b8c9d")
        val CTRL: UUID = UUID.fromString("7b9a0004-3c2e-4f6a-8d1b-2e5f6a7b8c9d")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val IDLE_LIMIT_MS = 8_000L
        val FLUSH = "flush".toByteArray()
    }

    private val main = Handler(Looper.getMainLooper())
    private val setup = GlassesSetup(::advance, ::dropped)
    private val discovery = GlassesDiscovery()
    private val output = GlassesOutput(BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY, failed = setup::fail)
    private val microphone = MicWatch()
    private val echo = PlaybackReference()
    private val input = GlassesMic(onDecodedFrame = { microphone.frame(SystemClock.elapsedRealtime()) }) { pcm, count ->
        if (connected) listener.onMicAudio(echo.clean(pcm, count, SystemClock.elapsedRealtime()), count)
    }
    private var closed = false
    private var disconnectDone: (() -> Unit)? = null
    private var gatt: BluetoothGatt? = null
    private var ctrl: BluetoothGattCharacteristic? = null
    private var mic: BluetoothGattCharacteristic? = null
    private var spk: BluetoothGattCharacteristic? = null
    private var activityAt = 0L
    private val setupTimeout = Runnable { setup.fail("Glasses ${setup.step} timed out") }
    private val writeTimeout = Runnable { setup.fail("Glasses ${output.inFlight} write timed out") }
    private val releasePending = Runnable { input.releasePending() }
    private val pump = Runnable { sendNext() }
    private val writer = ::write
    private val watchdog = object : Runnable {
        override fun run() {
            if (!connected) return
            if (!permitted()) return setup.fail("Allow Nearby devices to use the glasses")
            val now = SystemClock.elapsedRealtime()
            when {
                microphone.stalled(now) -> setup.fail("Glasses mic stopped sending audio")
                now - activityAt >= IDLE_LIMIT_MS -> setup.fail("Glasses stopped sending notifications")
                else -> main.postDelayed(this, 1_000L)
            }
        }
    }

    val connected get() = setup.step == Step.READY
    val incompatible get() = setup.incompatible
    val mtu get() = setup.mtu
    val micPackets get() = input.packets
    val micLost get() = input.lost
    val speakerDropped get() = output.dropped
    var bufferMs = 0
        private set

    fun queuedMs() = output.queuedMs

    private fun permitted() = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED

    private inline fun bluetooth(operation: () -> Unit) {
        try {
            operation()
        } catch (_: SecurityException) {
            setup.fail("Allow Nearby devices to use the glasses")
        } catch (error: IllegalArgumentException) {
            setup.fail("Invalid Bluetooth request: ${error.message}")
        } catch (error: IllegalStateException) {
            setup.fail("Bluetooth unavailable: ${error.message}")
        }
    }

    fun connect(address: String) {
        if (closed) return
        disconnect()
        input.reset()
        output.reset()
        setup.begin()
        if (!permitted()) return setup.fail("Allow Nearby devices to use the glasses")
        bluetooth {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) return setup.fail("Bluetooth is off or unavailable")
            val device = adapter.getRemoteDevice(address)
            // The explicit Handler serializes stack callbacks, service calls, and timers without waits.
            @Suppress("DEPRECATION")
            gatt = device.connectGatt(context, false, callbacks, BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK, main)
            if (gatt == null) return setup.fail("Could not start glasses connection")
            main.postDelayed(setupTimeout, 15_000)
        }
    }

    /** Finish the queued shutdown commands, including the final confirmed CTRL write. */
    fun disconnectAfterWrites(done: () -> Unit) {
        if (!connected) {
            disconnect()
            done()
            return
        }
        disconnectDone = done
        main.removeCallbacks(watchdog) // Notifications are ignored during shutdown; writes retain their own timeout.
        sendNext()
    }

    fun disconnect() {
        setup.cancel()
        release(false)
    }

    override fun close() {
        closed = true
        disconnect()
    }

    private fun dropped(reason: String) {
        val done = disconnectDone
        release(true)
        listener.onLog(reason)
        if (done != null) done() else listener.onConnection(false, null)
    }

    private fun release(failed: Boolean) {
        disconnectDone = null
        val previous = gatt
        gatt = null // A late callback from this GATT must not act on a new link to the same address.
        main.removeCallbacksAndMessages(null)
        ctrl = null
        mic = null
        spk = null
        bufferMs = 0
        input.restart()
        microphone.disable()
        echo.clear()
        output.clear(failed)
        if (previous != null) {
            bluetooth { previous.disconnect() }
            bluetooth { previous.close() }
        }
    }

    private fun advance(step: Step) {
        val g = gatt ?: return
        main.removeCallbacks(setupTimeout)
        if (step != Step.READY) main.postDelayed(setupTimeout, 8_000)
        bluetooth {
            when (step) {
                Step.MTU -> {
                    if (!g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)) {
                        listener.onLog("Bluetooth high priority unavailable")
                    }
                    if (!g.requestMtu(517)) setup.fail("Could not start glasses MTU negotiation")
                }
                Step.DISCOVER -> if (!g.discoverServices()) setup.fail("Could not start service discovery")
                Step.CTRL -> subscribe(g, ctrl)
                Step.MIC -> subscribe(g, mic)
                Step.READY -> {
                    val name = g.device.name
                    discovery.ready(g.device.address)
                    activityAt = SystemClock.elapsedRealtime()
                    main.postDelayed(watchdog, 1_000L)
                    listener.onConnection(true, name)
                }
                Step.CONNECT, Step.CLOSED -> error("Not a setup operation: $step")
            }
        }
    }

    private fun subscribe(g: BluetoothGatt, channel: BluetoothGattCharacteristic?) {
        val descriptor = channel?.getDescriptor(CCCD)
            ?: return setup.fail("Missing ${setup.step} notification descriptor")
        if (!g.setCharacteristicNotification(channel, true)) {
            return setup.fail("Could not enable ${setup.step} notifications")
        }
        val status = g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        if (status != BluetoothStatusCodes.SUCCESS) setup.fail("${setup.step} subscription rejected (Bluetooth $status)")
    }

    private fun BluetoothGattCharacteristic?.supports(flags: Int) =
        this != null && (properties and flags) == flags

    private val callbacks = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            when {
                newState == BluetoothProfile.STATE_CONNECTED && setup.step == Step.CONNECT -> setup.connected(status)
                status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED ->
                    setup.fail("Glasses disconnected (GATT $status)")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g === gatt) setup.negotiated(mtu, status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt || setup.step != Step.DISCOVER) return
            // A matching name is not proof of wire compatibility. Require all three
            // documented channels even when firmware advertises the newer service.
            val service = if (status == BluetoothGatt.GATT_SUCCESS) {
                g.getService(SERVICE) ?: g.getService(DAN_SERVICE)
            } else null
            if (status == BluetoothGatt.GATT_SUCCESS && service == null) {
                val empty = g.services.isEmpty()
                if (discovery.retryMissingService(g.device.address, empty)) {
                    // Use the service's cancellable, backed-off reconnect to the selected address.
                    return setup.fail(if (empty) "Bluetooth returned an empty service list"
                        else "Previously verified glasses service missing; checking again")
                }
            }
            ctrl = service?.getCharacteristic(CTRL)
            mic = service?.getCharacteristic(MIC)
            spk = service?.getCharacteristic(SPK)
            setup.discovered(status,
                ctrl.supports(BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_WRITE) &&
                    ctrl?.getDescriptor(CCCD) != null,
                mic.supports(BluetoothGattCharacteristic.PROPERTY_NOTIFY) && mic?.getDescriptor(CCCD) != null,
                spk.supports(BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE))
        }

        override fun onServiceChanged(g: BluetoothGatt) {
            // Before discovery the upcoming request already covers this change.
            if (g !== gatt || setup.step == Step.CONNECT || setup.step == Step.MTU) return
            setup.fail("Glasses services changed")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt || d.uuid != CCCD) return
            when (d.characteristic) {
                ctrl -> setup.subscribed(Step.CTRL, status)
                mic -> setup.subscribed(Step.MIC, status)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (g !== gatt || !connected) return
            val channel = when (c) {
                ctrl -> Channel.CTRL
                spk -> Channel.SPK
                else -> return
            }
            if (channel != output.inFlight) return
            main.removeCallbacks(writeTimeout)
            output.written(channel, status)
            sendNext()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (g !== gatt || disconnectDone != null) return
            when (c) {
                ctrl -> {
                    if (value.isEmpty()) return
                    activityAt = SystemClock.elapsedRealtime()
                    val text = value.toString(Charsets.UTF_8)
                    if (connected || text.startsWith("hello ")) control(text)
                }
                mic -> {
                    if (!connected) return
                    val waiting = input.waiting
                    val held = input.heldSequence
                    val malformed = input.malformed
                    if (input.receive(value)) {
                        if (g !== gatt) return
                        activityAt = SystemClock.elapsedRealtime()
                        // Additional candidates share the original deadline. A new successor gets its own.
                        if (waiting != input.waiting || held != input.heldSequence) {
                            if (waiting) main.removeCallbacks(releasePending)
                            if (input.waiting) main.postDelayed(releasePending, 40)
                        }
                    }
                    if (malformed == 0 && input.malformed != 0) listener.onLog("Invalid Dani microphone frame")
                }
            }
        }
    }

    private fun control(text: String) {
        if (!text.startsWith("stat ")) {
            if (text == "ok flush") {
                echo.flushConfirmed()
                bufferMs = 0
            }
            listener.onEvent(text)
            return
        }
        var level = 0
        for (part in text.split(' ')) {
            when {
                part.startsWith("level=") -> level = part.substringAfter('=').toIntOrNull()?.coerceAtLeast(0) ?: 0
                part.startsWith("buffer=") -> bufferMs = part.substringAfter('=').toIntOrNull()?.coerceAtLeast(0) ?: 0
            }
        }
        listener.onStat(level, bufferMs)
    }

    fun command(text: String) {
        if (!connected || disconnectDone != null) return
        if (text.isEmpty() || text.length > 128) return listener.onLog("Invalid glasses command length")
        if (text == "mic on" || text == "mic off") {
            main.removeCallbacks(releasePending)
            input.restart()
            if (text == "mic on") microphone.enable(SystemClock.elapsedRealtime()) else microphone.disable()
        }
        output.command(text)
        sendNext()
    }

    fun stop() = command("flush")

    fun streamAudio(pcm: ShortArray, count: Int = pcm.size) {
        if (!connected || disconnectDone != null) return
        val before = speakerDropped
        output.enqueue(pcm, count, SystemClock.elapsedRealtime())
        if (before == 0 && speakerDropped != 0) listener.onLog("Glasses playback queue full; audio dropped")
        sendNext()
    }

    private fun sendNext() {
        if (!connected || output.inFlight != null) return
        main.removeCallbacks(pump)
        bluetooth {
            val delay = output.pump(SystemClock.elapsedRealtime(), writer)
            if (output.inFlight != null) {
                main.postDelayed(writeTimeout, 3_000)
                return
            }
            if (delay != null) {
                main.postDelayed(pump, delay)
                return
            }
        }
        val done = disconnectDone ?: return
        disconnect()
        done()
    }

    private fun write(channel: Channel, bytes: ByteArray): Int {
        val g = checkNotNull(gatt)
        return when (channel) {
            Channel.CTRL -> g.writeCharacteristic(checkNotNull(ctrl), bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                .also { if (it == BluetoothStatusCodes.SUCCESS && bytes.contentEquals(FLUSH)) echo.flushSent() }
            Channel.SPK -> g.writeCharacteristic(checkNotNull(spk), bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                .also { if (it == BluetoothStatusCodes.SUCCESS) echo.remember(bytes, SystemClock.elapsedRealtime()) }
        }
    }
}
