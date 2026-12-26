package com.bctool.airpods

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.os.SystemClock
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** 전용 채널의 소켓과 스레드. 판단은 모두 AapSession이 메인 스레드에서 한다 */
@SuppressLint("MissingPermission")              // 권한이 없으면 예외를 잡아 상태 문장으로 바꾼다
class AapClient(ctx: Context, private val main: Handler, private val cb: Callback) {

    interface Callback {
        fun onAap(s: AapSnapshot)
        fun onAapPress(count: Int)

        /** 이 기기의 음악이나 통화용 연결이 지금 살아 있는지 */
        fun linked(d: BluetoothDevice): Boolean
    }

    companion object {
        private val SERVICE = ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")
        private const val TYPE_L2CAP = 3
        private const val CONNECT_LIMIT = 5000L
        private const val LAST_WRITE = 200L     // 되돌리기를 보내는 데 쓰는 최대 시간
        private const val LAST_DRAIN = 100L     // 바로 닫으면 스택에 남은 마지막 명령이 버려질 수 있다
        private val ADDRESS = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
    }

    private class Conn(val gen: Int) {
        val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "aap-write").apply { isDaemon = true } }

        @Volatile
        var socket: BluetoothSocket? = null

        @Volatile
        var ended = false
    }

    private val app = ctx.applicationContext
    private val adapter: BluetoothAdapter? = app.getSystemService(BluetoothManager::class.java)?.adapter
    private val session = AapSession(Io())

    private var dev: BluetoothDevice? = null
    private var conn: Conn? = null

    @Volatile
    private var exempt: String = "아직 부르지 않음"

    @Volatile
    private var way = 0                         // 이번에 먼저 써 볼 방법. 연결에 실패하면 다음 방법으로 넘긴다
    private val attempts = ArrayDeque<String>()

    val snapshot: AapSnapshot get() = session.snapshot

    fun start(dev: BluetoothDevice, delayMs: Long) = onMain {
        if (session.device != dev.address) {
            // 기기가 바뀔 때 옛 연결을 먼저 정리해야 새 기기 정보와 섞이지 않는다
            session.stop()
            this.dev = dev
            session.start(dev.address, delayMs)
        }
    }

    fun stop() = onMain { session.stop() }
    fun setClaim(mask: Int) = onMain { session.setClaim(mask) }
    fun setAnc(mode: Int) = onMain { session.setAnc(mode) }
    fun retryNow() = onMain { session.retryNow() }

    fun diag(): String = buildString {
        appendLine(session.diag())
        appendLine("숨은 기능 허용: $exempt")
        append("소켓 시도(위가 최신):")
        synchronized(attempts) { if (attempts.isEmpty()) append(" 없음") else attempts.forEach { append("\n  $it") } }
    }

    private fun onMain(r: () -> Unit) {
        if (main.looper.isCurrentThread) r() else main.post(r)
    }

    private fun note(what: String) {
        synchronized(attempts) {
            attempts.addFirst("${Hub.clock()} $what")
            while (attempts.size > 12) attempts.removeLast()
        }
    }

    /** 오류 원문. 주소가 섞여 있으면 가린다 */
    private fun words(t: Throwable): String {
        val e = if (t is InvocationTargetException) t.targetException ?: t else t
        return "${e.javaClass.simpleName}: ${e.message}".replace(ADDRESS) { Hub.mask(it.value) }
    }

    // ---- 여는 방법 ----

    private fun ways(d: BluetoothDevice): List<Pair<String, () -> BluetoothSocket>> {
        val i = Int::class.javaPrimitiveType!!
        val b = Boolean::class.javaPrimitiveType!!
        val dc = BluetoothDevice::class.java
        val u = ParcelUuid::class.java
        val sc = BluetoothSocket::class.java
        return listOf(
            "createInsecureL2capSocket" to { dc.getMethod("createInsecureL2capSocket", i).invoke(d, AapCodec.PSM) as BluetoothSocket },
            "생성자(17)" to {
                sc.getDeclaredConstructor(BluetoothAdapter::class.java, dc, i, b, b, i, u).apply { isAccessible = true }
                    .newInstance(adapter, d, TYPE_L2CAP, true, true, AapCodec.PSM, SERVICE)
            },
            "생성자(16)" to {
                sc.getDeclaredConstructor(dc, i, b, b, i, u).apply { isAccessible = true }
                    .newInstance(d, TYPE_L2CAP, true, true, AapCodec.PSM, SERVICE)
            }
        )
    }

    private fun exemptOnce() {
        if (exempt == "성공") return
        exempt = try {
            if (HiddenApiBypass.addHiddenApiExemptions("Landroid/bluetooth/")) "성공" else "거절됨"
        } catch (t: Throwable) {                // 라이브러리가 새 안드로이드와 안 맞으면 Error로도 온다
            words(t)
        }
        if (exempt != "성공") Hub.log("전용 채널", "숨은 기능 허용 실패: $exempt")
    }

    /** 연결부터 읽기까지 한 스레드가 맡는다 */
    private fun run(c: Conn, d: BluetoothDevice) {
        exemptOnce()
        val all = ways(d)
        var socket: BluetoothSocket? = null
        var name = ""
        val errors = ArrayList<Throwable>()
        for (k in all.indices) {
            val n = (way + k) % all.size
            name = all[n].first
            try {
                socket = all[n].second()
                way = n
                break
            } catch (e: Exception) {
                errors.add(e)
                note("$name: 만들기 실패 ${words(e)}")
            }
        }
        if (socket == null) {
            // 여는 기능이 아예 없을 때만 포기할 근거가 된다. 블루투스가 꺼진 것 같은 오류는 다시 해 볼 만하다
            val hopeless = errors.all { it is NoSuchMethodException || it is IllegalAccessException }
            val why = errors.firstOrNull { it !is NoSuchMethodException } ?: errors.first()
            return tell { session.failed(c.gen, "소켓을 만들 수 없음 (${words(why)})", hopeless) }
        }
        c.socket = socket
        if (c.ended) return quiet(socket)

        try {
            adapter?.cancelDiscovery()          // 주변 검색이 돌면 연결이 느려진다
        } catch (e: SecurityException) {
            note("주변 검색을 멈추지 못함 ${words(e)}")
        }
        val t0 = SystemClock.elapsedRealtime()
        val guard = thread(isDaemon = true, name = "aap-guard") {
            try {
                Thread.sleep(CONNECT_LIMIT)
                quiet(socket)
            } catch (_: InterruptedException) {
                // 제때 연결되어 감시가 끝난 것이다
            }
        }
        try {
            socket.connect()
        } catch (e: Exception) {
            val ms = SystemClock.elapsedRealtime() - t0
            if (!c.ended) note("$name: 연결 실패 ${ms}ms ${words(e)}")
            quiet(socket)
            if (e !is SecurityException) way = (way + 1) % all.size
            val say = when {
                e is SecurityException -> "'근처 기기' 권한이 없어 열 수 없음"
                ms >= CONNECT_LIMIT -> "5초 동안 응답이 없음"
                else -> "연결하지 못함"
            }
            return tell { session.failed(c.gen, say, false) }
        } finally {
            guard.interrupt()
        }
        note("$name: 연결됨 ${SystemClock.elapsedRealtime() - t0}ms")
        tell { session.opened(c.gen) }

        val buf = ByteArray(2048)
        val end = try {
            while (true) {
                val n = socket.inputStream.read(buf)
                if (n < 0) break
                if (n == 0) continue
                val packet = buf.copyOf(n)
                tell { session.received(c.gen, packet) }
            }
            "끝 표시를 받음"
        } catch (e: Exception) {                // 읽는 중에 닫히면 IOException이 아닌 것도 온다
            words(e)
        }
        quiet(socket)
        if (!c.ended) {
            note("읽기 끝: $end")
            tell { session.closed(c.gen, "전용 채널이 끊김") }
        }
    }

    private fun tell(r: () -> Unit) {
        main.post(r)
    }

    private fun quiet(s: BluetoothSocket) {
        try {
            s.close()
        } catch (e: Exception) {
            note("닫기 오류 ${words(e)}")
        }
    }

    // ---- 상태 기계가 부탁하는 일 ----

    private inner class Io : AapIo {
        override val sdk = Build.VERSION.SDK_INT
        override val release: String = Build.VERSION.RELEASE
        override fun now() = SystemClock.elapsedRealtime()
        override fun wall() = System.currentTimeMillis()

        override fun after(ms: Long, r: () -> Unit) {
            main.postDelayed(r, ms)
        }

        override fun linked() = dev?.let { cb.linked(it) } ?: false

        override fun hasService(): Boolean = try {
            dev?.uuids?.any { it == SERVICE } == true
        } catch (e: SecurityException) {
            note("서비스 목록을 읽지 못함 ${words(e)}")
            false
        }

        override fun askServices() {
            try {
                if (dev?.fetchUuidsWithSdp() != true) note("서비스 목록 조회를 시작하지 못함")
            } catch (e: SecurityException) {
                note("서비스 목록 조회 거절 ${words(e)}")
            }
        }

        override fun open(gen: Int) {
            val d = dev ?: return
            val c = Conn(gen)
            conn = c
            thread(isDaemon = true, name = "aap-read") {
                try {
                    run(c, d)
                } catch (e: Exception) {        // 여기서 새면 앱 전체가 죽는다
                    note("예상하지 못한 오류 ${words(e)}")
                    tell { session.closed(gen, "전용 채널에서 예상하지 못한 오류가 남") }
                }
            }
        }

        override fun write(gen: Int, b: ByteArray) {
            val c = conn?.takeIf { it.gen == gen && !it.ended } ?: return
            c.writer.execute {
                try {
                    c.socket?.outputStream?.write(b)
                } catch (e: Exception) {
                    if (!c.ended) {
                        note("쓰기 실패 ${words(e)}")
                        tell { session.closed(gen, "전용 채널에 쓰지 못함") }
                    }
                }
            }
        }

        override fun close(gen: Int, last: ByteArray?) {
            val c = conn?.takeIf { it.gen == gen } ?: return
            conn = null
            c.ended = true
            // 닫기가 오래 걸려도 화면이 멈추지 않게 따로 돌린다
            thread(isDaemon = true, name = "aap-close") {
                val s = c.socket
                if (s != null && last != null) try {
                    c.writer.submit { s.outputStream.write(last) }.get(LAST_WRITE, TimeUnit.MILLISECONDS)
                    Thread.sleep(LAST_DRAIN)
                } catch (e: ExecutionException) {
                    note("누름 되돌리기 실패 ${words(e.cause ?: e)}")
                } catch (e: TimeoutException) {
                    note("누름 되돌리기가 제때 나가지 않음")
                }
                if (s != null) quiet(s)
                c.writer.shutdownNow()
            }
        }

        override fun changed(s: AapSnapshot) = cb.onAap(s)
        override fun pressed(count: Int) = cb.onAapPress(count)
        override fun log(msg: String) = Hub.log("전용 채널", msg)
    }
}
