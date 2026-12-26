package com.bctool.airpods

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** 에어팟이 둘레에 뿌리는 공개 신호를 듣는다. 전용 채널이 안 될 때의 예비 경로이며, "60초 기록"도 여기서 한다 */
@SuppressLint("MissingPermission")
class BleWatch(private val ctx: Context, private val onSignal: (ByteArray, Int) -> Unit) {

    private enum class Kind { OFF, SLOW, NORMAL, RECORD }

    private val handler = Handler(Looper.getMainLooper())
    private var want = Kind.OFF
    private var running = Kind.OFF
    private var wide = false                    // 좁은 필터가 신호를 놓치는 폰이면 애플 신호를 모두 받아 고른다
    private val starts = ArrayDeque<Long>()
    private var failures = 0
    private var record: Record? = null

    private class Record(val done: (String) -> Unit) {
        var total = 0
        var pairing = 0
        var locked = 0                          // 배터리를 암호로 잠가 보낸 수
        var buried = 0                          // 07 19가 맨 앞이 아니었던 수
        val kinds = HashMap<String, Int>()
        val strong = HashMap<String, Int>()
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val mfg = result.scanRecord?.getManufacturerSpecificData(APPLE) ?: return
            failures = 0
            record?.let { note(it, mfg, result.rssi) }
            onSignal(mfg, result.rssi)
        }

        override fun onScanFailed(code: Int) {
            running = Kind.OFF
            val wait = RETRY_SEC[minOf(failures, RETRY_SEC.lastIndex)]
            failures++
            Hub.log("근처 신호", "듣기 실패(코드 $code). ${wait}초 뒤 다시 함")
            handler.removeCallbacks(apply)
            handler.postDelayed(apply, wait * 1000L)
        }
    }

    /** on = 들을 이유가 있음. 화면이 꺼져 있으면 느리게 듣는다 */
    fun set(on: Boolean, screenOn: Boolean) {
        val next = if (!on) Kind.OFF else if (screenOn) Kind.NORMAL else Kind.SLOW
        if (next == want) return
        want = next
        apply.run()
    }

    fun stop() {
        want = Kind.OFF
        record = null
        halt()
        handler.removeCallbacksAndMessages(null)
    }

    val isRecording: Boolean get() = record != null

    fun startRecord(seconds: Int, onSecond: (Int) -> Unit, done: (String) -> Unit) {
        if (record != null) return
        record = Record(done)
        apply.run()
        var left = seconds
        val clock = object : Runnable {
            override fun run() {
                if (left > 0) {
                    onSecond(left)
                    left--
                    handler.postDelayed(this, 1000)
                } else {
                    endRecord(seconds)
                }
            }
        }
        clock.run()
    }

    private fun endRecord(seconds: Int) {
        val r = record ?: return
        record = null
        if (r.buried > 0) wide = true
        apply.run()
        r.done(buildString {
            appendLine("${seconds}초 동안 애플 기기 신호 ${r.total}개, 그중 배터리 신호(07/25) ${r.pairing}개, 암호로 잠긴 배터리 신호(07/17) ${r.locked}개")
            if (r.pairing == 0 && r.locked > 0) appendLine("에어팟이 배터리를 암호로 잠가 보냄 → 전용 채널(안드로이드 17 이상)이 열려야 볼 수 있음")
            if (r.total == 0) appendLine("신호가 하나도 없음: 근처 기기 권한과 블루투스를 확인해야 함")
            if (r.buried > 0) appendLine("배터리 신호가 다른 신호 뒤에 붙어 옴 → 앞으로 넓게 들음")
            appendLine("종류(많은 순): " + r.kinds.entries.sortedByDescending { it.value }.take(12).joinToString { "${it.key} ${it.value}개" })
            append("가까운 순: " + r.strong.entries.sortedByDescending { it.value }.take(6).joinToString { "${it.value}dBm ${it.key}" })
        })
    }

    private fun note(r: Record, mfg: ByteArray, rssi: Int) {
        r.total++
        val d = AirPodsPacketCore.describe(mfg)
        // 배터리 신호는 값까지 적히므로 종류를 셀 때는 뗀다
        val kind = d.replace(Regex(" \\([^)]*\\)"), "")
        r.kinds[kind] = (r.kinds[kind] ?: 0) + 1
        if (kind.contains("07/${AirPodsPacketCore.LOCKED_PAIRING_LENGTH}")) r.locked++
        if (kind.contains("07/25")) {
            r.pairing++
            if (!kind.startsWith("07/25")) r.buried++
        }
        if (rssi < 0 && rssi > (r.strong[d] ?: -127)) r.strong[d] = rssi
    }

    private val apply: Runnable = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            val next = if (record != null) Kind.RECORD else want
            if (next == running) return
            halt()
            if (next == Kind.OFF) return
            val s = scanner() ?: return
            // 30초에 다섯 번 넘게 시작하면 안드로이드가 결과를 조용히 막는다
            val now = SystemClock.elapsedRealtime()
            while (starts.isNotEmpty() && now - starts.first() > 30_000) starts.removeFirst()
            if (starts.size >= 4) {
                handler.postDelayed(this, 30_500 - (now - starts.first()))
                return
            }
            starts.addLast(now)
            begin(s, next)
        }
    }

    private fun begin(s: BluetoothLeScanner, kind: Kind) {
        val filter = ScanFilter.Builder()
        if (kind == Kind.RECORD || wide) {
            filter.setManufacturerData(APPLE, ByteArray(0))
        } else {
            filter.setManufacturerData(APPLE, byteArrayOf(0x07, 0x19), byteArrayOf(-1, -1))
        }
        val mode = when (kind) {
            Kind.RECORD -> ScanSettings.SCAN_MODE_LOW_LATENCY
            Kind.NORMAL -> ScanSettings.SCAN_MODE_BALANCED
            else -> ScanSettings.SCAN_MODE_LOW_POWER
        }
        try {
            s.startScan(listOf(filter.build()), ScanSettings.Builder().setScanMode(mode).setReportDelay(0L).build(), callback)
            running = kind
            // 14부터는 오래 켜 둔 듣기를 뒷순위로 미룬다. 그 전에 새로 시작한다
            if (Build.VERSION.SDK_INT >= 34 && kind != Kind.RECORD) handler.postDelayed(renew, RENEW_MS)
        } catch (e: Exception) {
            Hub.log("근처 신호", "듣기를 시작하지 못함: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private val renew = Runnable {
        halt()
        apply.run()
    }

    private fun halt() {
        handler.removeCallbacks(renew)
        if (running == Kind.OFF) return
        running = Kind.OFF
        try {
            scanner()?.stopScan(callback)
        } catch (e: Exception) {
            Hub.log("근처 신호", "듣기를 멈추지 못함: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 블루투스가 꺼졌다 켜지면 듣기는 저절로 사라져 있다 */
    fun onBluetooth(on: Boolean) {
        if (!on) running = Kind.OFF else apply.run()
    }

    private fun scanner(): BluetoothLeScanner? =
        ctx.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner

    private companion object {
        const val APPLE = 0x004C
        const val RENEW_MS = 4 * 60_000L
        val RETRY_SEC = intArrayOf(5, 10, 20, 40, 60)
    }
}
