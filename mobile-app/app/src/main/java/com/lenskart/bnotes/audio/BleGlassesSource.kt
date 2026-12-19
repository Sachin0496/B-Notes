package com.lenskart.bnotes.audio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * B Lens glasses over Bluetooth LE (`blens/1`, see protocol/BLENS-API.md). The phone is the GATT
 * central; the Mac advertises the B Lens service. Bluetooth is not an IP network, so this works with
 * the phone in airplane mode (Bluetooth on) and without android.permission.INTERNET.
 *
 * All Bluetooth state lives on one HandlerThread. GATT callbacks arrive on binder threads, copy their
 * values immediately and post to that thread. GATT operations go through a one-in-flight queue.
 */
@SuppressLint("MissingPermission")
class BleGlassesSource(
    context: Context,
    private val ended: (String?) -> Unit,
    private val onStatus: (String) -> Unit = {}
) : AudioSource {

    companion object {
        private const val TAG = "BleGlasses"

        const val STATUS_LOOKING = "Looking for B Lens"
        const val STATUS_CONNECTING = "Connecting to B Lens"
        const val STATUS_CONNECTED = "Glasses connected"
        const val STATUS_RECONNECTING = "Reconnecting to B Lens…"

        const val MSG_NOT_FOUND = "Can't find B Lens. Open B-Notes Glasses on your Mac and choose Bluetooth."
        const val MSG_DISCONNECTED = "B Lens disconnected. Audio received so far is saved."
        const val MSG_CONNECT_FAILED = "Couldn't connect to B Lens. Restart Bluetooth on the Mac app and try again."
        const val MSG_NO_BLE = "This phone has no Bluetooth LE. Use the phone mic instead."
        const val MSG_BT_OFF = "Turn on Bluetooth to connect to B Lens. Airplane mode is fine."
        const val MSG_PERMISSION = "Allow Nearby devices for B-Notes to connect to B Lens."
        const val MSG_LOCATION = "Turn on Location so this phone can scan for B Lens over Bluetooth."
        const val MSG_VERSION = "This B Lens speaks a different version. Update B-Notes Glasses on your Mac."
        const val MSG_NOT_BLENS = "That device is not B Lens. Open B-Notes Glasses on your Mac and choose Bluetooth."
        const val MSG_MIC = "The Mac microphone stopped. Allow microphone access for B-Notes Glasses in the Mac's System Settings."
        const val MSG_BUSY = "B Lens is connected to another phone. Disconnect it there, then try again."
        const val MSG_GAP = "B Lens audio was interrupted for more than 20 seconds. Audio received so far is saved."

        private const val SCAN_TIMEOUT_MS = 20_000L
        private const val UNFILTERED_FALLBACK_MS = 8_000L
        private const val RECONNECT_WINDOW_MS = 20_000L
        private const val CONNECT_ATTEMPT_MS = 8_000L
        private const val INITIAL_CONNECT_ATTEMPTS = 3
        private const val OP_TIMEOUT_MS = 5_000L
        private const val DISCOVER_TIMEOUT_MS = 10_000L
        private const val STARTED_TIMEOUT_MS = 4_000L
        private const val STOPPED_GRACE_MS = 2_000L
        private const val STOP_WRITE_MS = 450L
        private const val STOP_WAIT_MS = 900L
        private const val MAX_PENDING_PACKETS = 1000

        private const val ST_NOT_STARTED = -1
        private const val ST_TIMEOUT = -2
    }

    override val sampleRate: Int = BLens.SAMPLE_RATE

    private val appContext = context.applicationContext
    private val tag = SecureRandom().nextInt(255) + 1
    private val stopRequested = AtomicBoolean(false)

    @Volatile private var done = false
    @Volatile private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null

    // ---- handler-thread state ----
    private var reassembler: AudioReassembler? = null
    private var device: BluetoothDevice? = null
    private var gatt: BluetoothGatt? = null
    private var control: BluetoothGattCharacteristic? = null
    private var generation = 0
    private var linkUp = false
    private var scanCallback: ScanCallback? = null
    private var scanReconnecting = false
    private var initialAttempts = 0
    private var reconnectDeadline = 0L
    private var reconnectAttempt = 0
    private var disconnectedAt = 0L
    private var everStarted = false
    private var awaitingStarted = false
    private val pending = ArrayDeque<AudioPacket>()
    private var indexOffset = 0L
    private var stoppedTarget = -1L
    private var stopWriteWaiter: (() -> Unit)? = null

    private enum class Kind { MTU, DISCOVER, READ, DESCRIPTOR, WRITE }

    private class Op(
        val kind: Kind,
        val timeoutMs: Long,
        val run: (BluetoothGatt) -> Boolean,
        val done: (status: Int, value: ByteArray?) -> Unit
    )

    private val ops = ArrayDeque<Op>()
    private var current: Op? = null
    private val opTimeout = Runnable { completeOp(null, ST_TIMEOUT, null) }
    private val connectTimeout = Runnable { linkLost("connect timeout") }
    private val scanTimeout = Runnable { onScanTimeout() }
    private val scanFallback = Runnable { restartScanUnfiltered() }
    private val startedTimeout = Runnable {
        if (awaitingStarted) {
            Log.w(TAG, "No started event; streaming anyway")
            onStarted(null)
        }
    }
    private val stoppedGrace = Runnable { finishNormally() }

    // ------------------------------------------------------------------ AudioSource

    override fun start(onChunk: (FloatArray) -> Unit) {
        if (thread != null || stopRequested.get()) return
        reassembler = AudioReassembler(tag, BLens.CODEC_MULAW) { chunk -> if (!done) onChunk(chunk) }
        val t = HandlerThread("BNotes-BLE").apply { start() }
        thread = t
        handler = Handler(t.looper)
        post { begin() }
    }

    override fun stop() {
        if (!stopRequested.compareAndSet(false, true)) return
        val h = handler ?: return
        val latch = CountDownLatch(1)
        val posted = h.post {
            try {
                if (done) return@post
                done = true
                h.removeCallbacksAndMessages(null)
                stopScan()
                clearOps()
                val g = gatt
                val c = control
                if (g != null && c != null && linkUp && everStarted) {
                    val ok = safe(false) { writeCharacteristic(g, c, BLens.stopCommand(tag)) }
                    if (ok) {
                        stopWriteWaiter = { closeGatt(); latch.countDown() }
                        h.postDelayed({ stopWriteWaiter?.invoke(); stopWriteWaiter = null }, STOP_WRITE_MS)
                        return@post
                    }
                }
                closeGatt()
            } catch (e: Exception) {
                Log.w(TAG, "stop failed", e)
            } finally {
                if (stopWriteWaiter == null) latch.countDown()
            }
        }
        val finished = posted && try {
            latch.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            done = true
            safe(Unit) { gatt?.disconnect() }
            safe(Unit) { gatt?.close() }
        }
        thread?.quitSafely()
    }

    // ------------------------------------------------------------------ threading helpers

    private fun post(block: () -> Unit) {
        handler?.post { guarded(block) }
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (se: SecurityException) {
            Log.e(TAG, "Bluetooth permission missing", se)
            finish(MSG_PERMISSION)
        } catch (e: Exception) {
            Log.e(TAG, "B Lens link error", e)
            finish(if (everStarted) MSG_DISCONNECTED else MSG_CONNECT_FAILED)
        }
    }

    private inline fun <T> safe(fallback: T, block: () -> T): T = try {
        block()
    } catch (se: SecurityException) {
        Log.w(TAG, "SecurityException", se)
        fallback
    } catch (e: Exception) {
        Log.w(TAG, "Bluetooth call failed", e)
        fallback
    }

    private fun now() = SystemClock.elapsedRealtime()

    // ------------------------------------------------------------------ lifecycle

    private fun begin() {
        if (done) return
        val adapter = BluetoothAccess.adapter(appContext)
        if (adapter == null || !BluetoothAccess.hasBluetoothLe(appContext)) return finish(MSG_NO_BLE)
        if (BluetoothAccess.missingPermissions(appContext).isNotEmpty()) return finish(MSG_PERMISSION)
        if (!adapter.isEnabled) return finish(MSG_BT_OFF)
        if (BluetoothAccess.locationServicesNeeded(appContext)) return finish(MSG_LOCATION)
        onStatus(STATUS_LOOKING)
        startScan(SCAN_TIMEOUT_MS, reconnecting = false)
    }

    /** Ends the recording from the glasses side. Never reports after stop(). */
    private fun finish(reason: String?) {
        if (done) return
        done = true
        handler?.removeCallbacksAndMessages(null)
        stopScan()
        clearOps()
        closeGatt()
        if (!stopRequested.get()) {
            try {
                ended(reason)
            } catch (e: Exception) {
                Log.w(TAG, "ended callback failed", e)
            }
        }
        thread?.quitSafely()
    }

    private fun finishNormally() {
        reassembler?.flush()
        finish(null)
    }

    // ------------------------------------------------------------------ scanning

    private fun startScan(timeoutMs: Long, reconnecting: Boolean) {
        val adapter = BluetoothAccess.adapter(appContext)
        if (adapter == null || !adapter.isEnabled) return finish(if (everStarted) MSG_DISCONNECTED else MSG_BT_OFF)
        val scanner = adapter.bluetoothLeScanner ?: return finish(if (everStarted) MSG_DISCONNECTED else MSG_BT_OFF)
        stopScan()
        scanReconnecting = reconnecting
        val cb = newScanCallback(filtered = true)
        scanCallback = cb
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(BLens.SERVICE_UUID)).build())
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        scanner.startScan(filters, settings, cb)
        val h = handler ?: return
        h.removeCallbacks(scanTimeout)
        h.removeCallbacks(scanFallback)
        h.postDelayed(scanTimeout, timeoutMs.coerceAtLeast(1000L))
        // Some phones (seen on MIUI/HyperOS) miss 128-bit UUIDs that macOS puts in the scan
        // response. If the filtered scan finds nothing, retry unfiltered and match by UUID or name.
        if (timeoutMs > UNFILTERED_FALLBACK_MS + 2000L) h.postDelayed(scanFallback, UNFILTERED_FALLBACK_MS)
    }

    private fun restartScanUnfiltered() {
        if (done || scanCallback == null) return
        val scanner = BluetoothAccess.adapter(appContext)?.bluetoothLeScanner ?: return
        stopScan()
        val cb = newScanCallback(filtered = false)
        scanCallback = cb
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        Log.i(TAG, "Filtered scan found nothing; scanning unfiltered")
        scanner.startScan(null, settings, cb)
    }

    private fun newScanCallback(filtered: Boolean) = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (filtered || matchesBLens(result)) {
                val d = result.device
                post { onFound(this, d) }
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            val hit = results.firstOrNull { filtered || matchesBLens(it) } ?: return
            val d = hit.device
            post { onFound(this, d) }
        }

        override fun onScanFailed(errorCode: Int) {
            post {
                if (scanCallback !== this || errorCode == SCAN_FAILED_ALREADY_STARTED) return@post
                Log.w(TAG, "Scan failed $errorCode")
                scanCallback = null
                if (scanReconnecting) scheduleReconnect()
                else finish("Bluetooth scan failed (code $errorCode). Turn Bluetooth off and on, then try again.")
            }
        }
    }

    private fun matchesBLens(result: ScanResult): Boolean {
        val record = result.scanRecord ?: return false
        if (record.serviceUuids?.any { it.uuid == BLens.SERVICE_UUID } == true) return true
        return record.deviceName == BLens.ADVERTISED_NAME
    }

    private fun onFound(cb: ScanCallback, found: BluetoothDevice) {
        if (done || scanCallback !== cb) return
        stopScan()
        device = found
        onStatus(if (scanReconnecting) STATUS_RECONNECTING else STATUS_CONNECTING)
        connect(found)
    }

    private fun onScanTimeout() {
        if (done) return
        stopScan()
        if (scanReconnecting) scheduleReconnect() else finish(MSG_NOT_FOUND)
    }

    private fun stopScan() {
        handler?.removeCallbacks(scanTimeout)
        handler?.removeCallbacks(scanFallback)
        val cb = scanCallback ?: return
        scanCallback = null
        safe(Unit) { BluetoothAccess.adapter(appContext)?.bluetoothLeScanner?.stopScan(cb) }
    }

    // ------------------------------------------------------------------ connection

    private fun connect(target: BluetoothDevice) {
        if (done) return
        closeGatt()
        generation++
        linkUp = false
        val g = target.connectGatt(appContext, false, Callback(generation), BluetoothDevice.TRANSPORT_LE)
            ?: return linkLost("connectGatt returned null")
        gatt = g
        val remaining = if (reconnectDeadline > 0) reconnectDeadline - now() else CONNECT_ATTEMPT_MS
        handler?.removeCallbacks(connectTimeout)
        handler?.postDelayed(connectTimeout, remaining.coerceIn(1000L, CONNECT_ATTEMPT_MS))
    }

    private fun closeGatt() {
        handler?.removeCallbacks(connectTimeout)
        val g = gatt ?: return
        gatt = null
        control = null
        linkUp = false
        generation++
        safe(Unit) { g.disconnect() }
        safe(Unit) { g.close() }
    }

    private fun onLinkUp(g: BluetoothGatt) {
        handler?.removeCallbacks(connectTimeout)
        linkUp = true
        onStatus(if (reconnectDeadline > 0) STATUS_RECONNECTING else STATUS_CONNECTING)
        enqueue(Op(Kind.MTU, OP_TIMEOUT_MS, { it.requestMtu(517) }) { status, _ ->
            if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "MTU request status $status")
            safe(false) { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
            val adapter = BluetoothAccess.adapter(appContext)
            if (safe(false) { adapter?.isLe2MPhySupported == true }) {
                safe(Unit) {
                    g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                }
            }
        })
        enqueue(Op(Kind.DISCOVER, DISCOVER_TIMEOUT_MS, { it.discoverServices() }) { status, _ ->
            if (status != BluetoothGatt.GATT_SUCCESS) return@Op linkLost("discover status $status")
            val service = g.getService(BLens.SERVICE_UUID) ?: return@Op finish(MSG_NOT_BLENS)
            val info = service.getCharacteristic(BLens.INFO_UUID)
            val ctrl = service.getCharacteristic(BLens.CONTROL_UUID)
            val events = service.getCharacteristic(BLens.EVENTS_UUID)
            val audio = service.getCharacteristic(BLens.AUDIO_UUID)
            if (info == null || ctrl == null || events == null || audio == null) return@Op finish(MSG_VERSION)
            control = ctrl
            // Only request pairing once the advertised service has been verified.
            val deadline = now() + 45_000L
            fun awaitBond(start: Boolean) {
                if (done || gatt !== g || !linkUp) return
                val device = g.device
                val state = device.bondState
                if (state == BluetoothDevice.BOND_BONDED) {
                    onStatus(STATUS_CONNECTING)
                    setupStreams(g, info, events, audio, ctrl)
                    return
                }
                if (now() >= deadline || (!start && state == BluetoothDevice.BOND_NONE &&
                        now() > deadline - 42_000L)) {
                    finish("Pairing was cancelled or timed out. Confirm the same code on the Mac and phone.")
                    return
                }
                if (start && state == BluetoothDevice.BOND_NONE && !device.createBond()) {
                    finish("Could not start secure pairing. Check Bluetooth on the Mac and phone.")
                    return
                }
                onStatus("Confirm Bluetooth pairing on both devices")
                handler?.postDelayed({ guarded { awaitBond(false) } }, 400L)
            }
            awaitBond(true)
        })
    }

    private fun setupStreams(
        g: BluetoothGatt,
        info: BluetoothGattCharacteristic,
        events: BluetoothGattCharacteristic,
        audio: BluetoothGattCharacteristic,
        ctrl: BluetoothGattCharacteristic
    ) {
        enqueue(Op(Kind.READ, OP_TIMEOUT_MS, { it.readCharacteristic(info) }) { status, value ->
            if (status != BluetoothGatt.GATT_SUCCESS || value == null) return@Op linkLost("info read status $status")
            val parsed = BLens.parseInfo(value) ?: return@Op finish(MSG_VERSION)
            Log.i(TAG, "B Lens info: $parsed")
        })
        for (c in listOf(events, audio)) {
            enqueue(Op(Kind.DESCRIPTOR, OP_TIMEOUT_MS, { gg ->
                val cccd = c.getDescriptor(BLens.CCCD_UUID)
                cccd != null && gg.setCharacteristicNotification(c, true) &&
                    writeDescriptor(gg, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            }) { status, _ ->
                if (status != BluetoothGatt.GATT_SUCCESS) linkLost("notify ${c.uuid} status $status")
            })
        }
        enqueue(Op(Kind.WRITE, OP_TIMEOUT_MS, { gg ->
            awaitingStarted = true
            pending.clear()
            writeCharacteristic(gg, ctrl, BLens.startCommand(tag, BLens.CODEC_MULAW, resume = everStarted))
        }) { status, _ ->
            if (status != BluetoothGatt.GATT_SUCCESS) {
                awaitingStarted = false
                return@Op if (status == ST_TIMEOUT || status == ST_NOT_STARTED) linkLost("start write $status")
                else finish("B Lens refused to start (error $status). Restart B-Notes Glasses on the Mac.")
            }
            everStarted = true
            handler?.removeCallbacks(startedTimeout)
            handler?.postDelayed(startedTimeout, STARTED_TIMEOUT_MS)
        })
    }

    private fun linkLost(why: String) {
        if (done) return
        Log.w(TAG, "Link lost: $why")
        clearOps()
        closeGatt()
        awaitingStarted = false
        pending.clear()
        handler?.removeCallbacks(startedTimeout)
        if (stoppedTarget >= 0) return finishNormally()
        if (!everStarted) {
            initialAttempts++
            val target = device
            if (target != null && initialAttempts < INITIAL_CONNECT_ATTEMPTS) {
                onStatus(STATUS_CONNECTING)
                handler?.postDelayed({ guarded { connect(target) } }, 400L)
            } else {
                finish(MSG_CONNECT_FAILED)
            }
            return
        }
        if (reconnectDeadline == 0L) {
            reconnectDeadline = now() + RECONNECT_WINDOW_MS
            disconnectedAt = now()
            reconnectAttempt = 0
            onStatus(STATUS_RECONNECTING)
        }
        handler?.postDelayed({ guarded { scheduleReconnect() } }, 500L)
    }

    private fun scheduleReconnect() {
        if (done) return
        val remaining = reconnectDeadline - now()
        if (remaining <= 0L) return finish(MSG_DISCONNECTED)
        val adapter = BluetoothAccess.adapter(appContext)
        if (adapter == null || !adapter.isEnabled) return finish(MSG_DISCONNECTED)
        reconnectAttempt++
        val target = device
        // Alternate: direct connect to the known device, then a rescan (the Mac's address can rotate).
        if (target != null && reconnectAttempt % 2 == 1) connect(target)
        else startScan(remaining, reconnecting = true)
    }

    // ------------------------------------------------------------------ GATT queue

    private fun enqueue(op: Op) {
        ops.addLast(op)
        pump()
    }

    private fun pump() {
        if (done || current != null) return
        val g = gatt ?: return
        val op = ops.removeFirstOrNull() ?: return
        current = op
        val started = safe(false) { op.run(g) }
        if (!started) {
            current = null
            op.done(ST_NOT_STARTED, null)
            pump()
        } else {
            handler?.postDelayed(opTimeout, op.timeoutMs)
        }
    }

    /** Completes the in-flight op if it matches [kind] (null = any, used by the timeout). */
    private fun completeOp(kind: Kind?, status: Int, value: ByteArray?) {
        val op = current ?: return
        if (kind != null && op.kind != kind) return
        handler?.removeCallbacks(opTimeout)
        current = null
        op.done(status, value)
        pump()
    }

    private fun clearOps() {
        handler?.removeCallbacks(opTimeout)
        ops.clear()
        current = null
    }

    private fun writeCharacteristic(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = value
                g.writeCharacteristic(c)
            }
        }
    }

    private fun writeDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                d.value = value
                g.writeDescriptor(d)
            }
        }
    }

    // ------------------------------------------------------------------ data path

    private fun onNotification(uuid: java.util.UUID, value: ByteArray) {
        if (done) return
        when (uuid) {
            BLens.AUDIO_UUID -> onAudio(value)
            BLens.EVENTS_UUID -> onEvent(value)
        }
    }

    private fun onAudio(value: ByteArray) {
        val packet = try {
            BLens.parseAudioPacket(value)
        } catch (e: IOException) {
            Log.w(TAG, "Bad audio packet: ${e.message}")
            return
        }
        if (awaitingStarted) {
            if (pending.size >= MAX_PENDING_PACKETS) pending.removeFirst()
            pending.addLast(packet)
            return
        }
        deliver(packet)
    }

    private fun deliver(packet: AudioPacket) {
        val r = reassembler ?: return
        val mapped = if (indexOffset == 0L) packet
        else AudioPacket(packet.codec, packet.tag, packet.firstIndex + indexOffset, packet.samples)
        try {
            r.accept(mapped)
        } catch (e: IOException) {
            r.flush()
            return finish(MSG_GAP)
        }
        if (stoppedTarget >= 0 && r.expectedIndex >= stoppedTarget) finishNormally()
    }

    @Volatile var liveSourceVerified = false
        private set
    private var unknownSource = false

    private fun onStarted(event: BLensEvent?) {
        handler?.removeCallbacks(startedTimeout)
        if (!awaitingStarted) return
        awaitingStarted = false
        if (event?.src != "mic") unknownSource = true
        liveSourceVerified = !unknownSource
        val r = reassembler
        if (event?.resumed == false && r != null && r.expectedIndex > 0L) {
            // The Mac began a new session at index 0. Keep timestamps aligned with the room by
            // continuing after what we have, plus the outage as silence.
            val outage = if (disconnectedAt > 0L) ((now() - disconnectedAt) * BLens.SAMPLE_RATE / 1000L) else 0L
            indexOffset = r.expectedIndex + outage.coerceIn(0L, r.maxGapSamples)
        }
        reconnectDeadline = 0L
        disconnectedAt = 0L
        onStatus(if (event?.src == "sample") "$STATUS_CONNECTED · sample audio" else STATUS_CONNECTED)
        while (pending.isNotEmpty() && !done) deliver(pending.removeFirst())
    }

    private fun onEvent(value: ByteArray) {
        val event = BLens.parseEvent(value) ?: return
        if (event.tag != null && event.tag != tag) return
        when (event.type) {
            "started" -> onStarted(event)
            "stopped" -> when (event.why) {
                "mic" -> { reassembler?.flush(); finish(MSG_MIC) }
                "phone" -> if (!stopRequested.get()) finishNormally()
                else -> waitForTail(event.samples)
            }
            "error" -> {
                reassembler?.flush()
                finish(event.msg?.takeIf { it.isNotBlank() } ?: "B Lens reported a problem.")
            }
            "busy" -> finish(MSG_BUSY)
            else -> Unit // pong and future events
        }
    }

    /** After `stopped` (end/mac) let the audio still in flight arrive, then finish normally. */
    private fun waitForTail(samples: Long?) {
        val r = reassembler ?: return finishNormally()
        if (awaitingStarted) onStarted(null)
        val target = if (samples != null) samples + indexOffset else -1L
        if (target < 0L || r.expectedIndex >= target) return finishNormally()
        stoppedTarget = target
        handler?.postDelayed(stoppedGrace, STOPPED_GRACE_MS)
    }

    // ------------------------------------------------------------------ callbacks

    private inner class Callback(private val gen: Int) : BluetoothGattCallback() {

        private fun onLink(block: () -> Unit) {
            post { if (gen == generation && !done) block() }
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            onLink {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!linkUp) onLinkUp(g)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    linkLost("state=$newState status=$status")
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU $mtu status $status")
            onLink { completeOp(Kind.MTU, status, null) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            onLink { completeOp(Kind.DISCOVER, status, null) }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            val copy = value.copyOf()
            onLink { completeOp(Kind.READ, status, copy) }
        }

        @Deprecated("Used before API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val copy = c.value?.copyOf()
            onLink { completeOp(Kind.READ, status, copy) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            post {
                val waiter = stopWriteWaiter
                if (waiter != null) {
                    stopWriteWaiter = null
                    waiter()
                    return@post
                }
                if (gen == generation && !done) completeOp(Kind.WRITE, status, null)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            onLink { completeOp(Kind.DESCRIPTOR, status, null) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val copy = value.copyOf()
            val uuid = c.uuid
            onLink { onNotification(uuid, copy) }
        }

        @Deprecated("Used before API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val copy = c.value?.copyOf() ?: return
            val uuid = c.uuid
            onLink { onNotification(uuid, copy) }
        }
    }
}
