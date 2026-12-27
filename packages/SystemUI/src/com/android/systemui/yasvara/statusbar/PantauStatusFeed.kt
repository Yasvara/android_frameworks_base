/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.statusbar

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Binder
import android.os.DeadObjectException
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.IServiceManager
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.Service
import android.os.ServiceManager
import android.os.SystemClock
import android.util.Log
import com.android.internal.os.BinderInternal
import java.io.FileInputStream
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import yasvara.pantau.IPantau

/**
 * Status-bar traffic and watt numbers from `pantaud`'s sealed snapshot.
 *
 * One background thread maps the memfd once and posts to the main thread only when a displayed
 * number changes. [setChromeConsumers] is a separate mask from Pentas' [IPantau.setConsumers],
 * and it is cleared when no chip is showing so the daemon's 1 Hz timer can disarm.
 *
 * Offsets match `PantauLayout` / `pantau_abi` version 2 (`rx_bps` and `power_mw` are the units
 * the chips already render: bytes/sec and milliwatts).
 */
internal object PantauStatusFeed {
    data class Sample(
        val rxBps: Long = 0L,
        val txBps: Long = 0L,
        val powerMw: Int = 0,
        val netFresh: Boolean = false,
        val powerFresh: Boolean = false,
    )

    private const val TAG = "PantauStatus"
    private const val SERVICE = "yasvara.pantau"
    private const val INTERVAL_MS = 1000L
    private const val POWER_FALLBACK_INTERVAL_MS = 3_000L
    private const val WAKE_TIMEOUT_MS = 800L
    private const val WAKE_BACKOFF_MS = 5_000L
    private val BATTERY_FILTER = IntentFilter(Intent.ACTION_BATTERY_CHANGED)

    private const val MAGIC = 0x31544E50
    private const val VERSION = 2
    private const val SNAP_SIZE = 2688
    private const val HDR_SEQ = 12
    private const val HDR_VALID_MASK = 24
    private const val OFF_PWR_MW = 388
    private const val OFF_NET_RX_BPS = 420
    private const val OFF_NET_TX_BPS = 424

    /** Mirrors `pantau::schema::mask`. */
    private const val MASK_POWER = 1L shl 4
    private const val MASK_NET = 1L shl 6

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(Sample) -> Unit>()
    private val clientsLock = Any()
    private val netClients = IdentityHashMap<Any, Boolean>()
    private val powerClients = IdentityHashMap<Any, Boolean>()

    @Volatile private var wantNet = false
    @Volatile private var wantPower = false

    private var bg: Handler? = null
    private var app: Context? = null
    private var service: IPantau? = null
    private var mappedBinder: IBinder? = null
    private var mappedPfd: ParcelFileDescriptor? = null
    private var mapped: MappedByteBuffer? = null
    private var appliedMask = -1L
    private var nextWakeMs = 0L
    private var chromeUnsupported = false
    private var lastSample: Sample? = null
    private var fbRx = -1L
    private var fbTx = -1L
    private var fbTimeMs = 0L
    private var lastPowerFallbackMs = 0L

    private val tick =
        object : Runnable {
            override fun run() {
                val mask = currentMask()
                if (mask == 0L) return
                try {
                    val sample =
                        if (!chromeUnsupported && ensureConnected() && applyMask(mask)) {
                            readMapped()?.let(::merge) ?: fallback(mask)
                        } else {
                            fallback(mask)
                        }
                    publish(sample)
                } catch (t: Throwable) {
                    Log.w(TAG, "pantau tick failed", t)
                }
                if (currentMask() != 0L) handler().postDelayed(this, INTERVAL_MS)
            }
        }

    fun addListener(listener: (Sample) -> Unit) {
        listeners.add(listener)
        lastSample?.let { sample -> main.post { listener(sample) } }
    }

    fun removeListener(listener: (Sample) -> Unit) {
        listeners.remove(listener)
    }

    fun setNetClient(client: Any, context: Context, active: Boolean) {
        app = context.applicationContext
        val changed =
            synchronized(clientsLock) {
                val changed =
                    if (active) netClients.put(client, true) == null else netClients.remove(client) != null
                wantNet = netClients.isNotEmpty()
                changed
            }
        if (changed) scheduleSync()
    }

    fun setPowerClient(client: Any, context: Context, active: Boolean) {
        app = context.applicationContext
        val changed =
            synchronized(clientsLock) {
                val changed =
                    if (active) {
                        powerClients.put(client, true) == null
                    } else {
                        powerClients.remove(client) != null
                    }
                wantPower = powerClients.isNotEmpty()
                changed
            }
        if (changed) scheduleSync()
    }

    private fun currentMask(): Long {
        var mask = 0L
        if (wantNet) mask = mask or MASK_NET
        if (wantPower) mask = mask or MASK_POWER
        return mask
    }

    private fun scheduleSync() {
        val bg = handler()
        bg.post {
            bg.removeCallbacks(tick)
            if (currentMask() == 0L) {
                if (service != null && !chromeUnsupported) {
                    runCatching { service?.setChromeConsumers(0L) }
                }
                appliedMask = 0L
            } else {
                bg.post(tick)
            }
        }
    }

    private fun handler(): Handler {
        bg?.let { return it }
        return synchronized(this) {
            bg
                ?: Handler(
                        HandlerThread("PantauStatus").apply { start() }.looper,
                    )
                    .also { bg = it }
        }
    }

    private fun publish(sample: Sample) {
        if (sample == lastSample) return
        lastSample = sample
        main.post {
            for (listener in listeners) listener(sample)
        }
    }

    private fun merge(raw: Sample): Sample {
        val prev = lastSample ?: return raw
        return Sample(
            rxBps = if (raw.netFresh) raw.rxBps else prev.rxBps,
            txBps = if (raw.netFresh) raw.txBps else prev.txBps,
            powerMw = if (raw.powerFresh) raw.powerMw else prev.powerMw,
            netFresh = raw.netFresh || prev.netFresh,
            powerFresh = raw.powerFresh || prev.powerFresh,
        )
    }

    private fun ensureConnected(): Boolean {
        val cur = service
        val curBinder = cur?.asBinder()
        if (curBinder != null && curBinder.isBinderAlive && mapped != null && curBinder === mappedBinder) {
            return true
        }
        closeMapping()
        val now = SystemClock.uptimeMillis()
        if (now < nextWakeMs) return false
        val raw =
            ServiceManager.checkService(SERVICE)
                ?: wakeBounded(WAKE_TIMEOUT_MS)
                ?: run {
                    nextWakeMs = SystemClock.uptimeMillis() + WAKE_BACKOFF_MS
                    return false
                }
        var pfd: ParcelFileDescriptor? = null
        return try {
            val binder = Binder.allowBlocking(raw)
            val iface = IPantau.Stub.asInterface(binder)
            val fd = iface.snapshotFd() ?: return false
            pfd = fd
            val buf =
                FileInputStream(fd.fileDescriptor)
                    .channel
                    .map(FileChannel.MapMode.READ_ONLY, 0L, SNAP_SIZE.toLong())
            buf.order(ByteOrder.LITTLE_ENDIAN)
            val version = buf.getShort(4).toInt() and 0xffff
            if (buf.getInt(0) != MAGIC || version != VERSION || buf.getInt(8) != SNAP_SIZE) {
                Log.w(TAG, "pantau snapshot ABI mismatch (version=$version)")
                runCatching { fd.close() }
                chromeUnsupported = true
                return false
            }
            service = iface
            mappedBinder = binder
            mappedPfd = fd
            mapped = buf
            appliedMask = -1L
            nextWakeMs = 0L
            true
        } catch (t: Throwable) {
            Log.w(TAG, "pantau connect failed", t)
            runCatching { pfd?.close() }
            closeMapping()
            nextWakeMs = SystemClock.uptimeMillis() + WAKE_BACKOFF_MS
            false
        }
    }

    private fun applyMask(mask: Long): Boolean {
        if (mask == appliedMask && service?.asBinder()?.isBinderAlive == true) return true
        val svc = service ?: return false
        return try {
            svc.setChromeConsumers(mask)
            appliedMask = mask
            true
        } catch (e: DeadObjectException) {
            closeMapping()
            false
        } catch (e: RemoteException) {
            val msg = e.message.orEmpty()
            if (msg.contains("Unknown transaction", ignoreCase = true) ||
                msg.contains("transaction code", ignoreCase = true)
            ) {
                Log.w(TAG, "pantaud has no chrome mask; status chips sample locally")
                chromeUnsupported = true
            }
            closeMapping()
            false
        }
    }

    private fun readMapped(): Sample? {
        val buf = mapped ?: return null
        repeat(6) {
            val s1 = buf.getInt(HDR_SEQ)
            if (s1 and 1 != 0) return@repeat
            val mask = buf.getLong(HDR_VALID_MASK)
            val powerMw = buf.getInt(OFF_PWR_MW)
            val rx = buf.getInt(OFF_NET_RX_BPS).toLong() and 0xffffffffL
            val tx = buf.getInt(OFF_NET_TX_BPS).toLong() and 0xffffffffL
            val s2 = buf.getInt(HDR_SEQ)
            if (s1 == s2 && s1 and 1 == 0) {
                return Sample(
                    rxBps = rx,
                    txBps = tx,
                    powerMw = powerMw.coerceAtLeast(0),
                    netFresh = mask and MASK_NET != 0L,
                    powerFresh = mask and MASK_POWER != 0L,
                )
            }
        }
        return null
    }

    private fun fallback(mask: Long): Sample {
        val ctx = app ?: return lastSample ?: Sample()
        val now = SystemClock.elapsedRealtime()
        var rxBps = lastSample?.rxBps ?: 0L
        var txBps = lastSample?.txBps ?: 0L
        var netFresh = false
        if (mask and MASK_NET != 0L) {
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            val dt = (now - fbTimeMs).coerceAtLeast(1L)
            if (fbRx >= 0L && rx >= fbRx && fbTx >= 0L && tx >= fbTx && fbTimeMs != 0L) {
                rxBps = ((rx - fbRx) * 1000L) / dt
                txBps = ((tx - fbTx) * 1000L) / dt
            }
            fbRx = rx
            fbTx = tx
            fbTimeMs = now
            netFresh = true
        }
        var powerMw = lastSample?.powerMw ?: 0
        var powerFresh = lastSample?.powerFresh ?: false
        if (mask and MASK_POWER != 0L) {
            if (lastPowerFallbackMs == 0L || now - lastPowerFallbackMs >= POWER_FALLBACK_INTERVAL_MS) {
                lastPowerFallbackMs = now
                val sticky =
                    runCatching {
                        ctx.registerReceiver(null, BATTERY_FILTER)
                    }.getOrNull()
                val mv = sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
                val ua =
                    ctx.getSystemService(BatteryManager::class.java)
                        ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                        ?: 0
                if (mv > 0) {
                    powerMw = ((abs(ua.toLong()) * mv) / 1_000_000L).toInt().coerceAtLeast(0)
                    powerFresh = true
                } else {
                    powerFresh = false
                }
            }
        } else {
            powerFresh = false
        }
        return Sample(rxBps, txBps, powerMw, netFresh, powerFresh)
    }

    private fun closeMapping() {
        mapped = null
        mappedBinder = null
        service = null
        appliedMask = -1L
        runCatching { mappedPfd?.close() }
        mappedPfd = null
    }

    private fun wakeBounded(timeoutMs: Long): IBinder? {
        var binder = triggerLazyStart()
        if (binder != null) return binder
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(30L)
            binder = ServiceManager.checkService(SERVICE)
            if (binder != null) return binder
        }
        return null
    }

    private fun triggerLazyStart(): IBinder? =
        runCatching {
                val sm =
                    IServiceManager.Stub.asInterface(
                        Binder.allowBlocking(BinderInternal.getContextObject()),
                    ) ?: return@runCatching null
                val svc = sm.getService2(SERVICE) ?: return@runCatching null
                if (svc.tag != Service.serviceWithMetadata) return@runCatching null
                svc.serviceWithMetadata?.service?.let { Binder.allowBlocking(it) }
            }
            .getOrNull()
}
