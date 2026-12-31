package com.bctool.airpods

// 안드로이드에 기대지 않는 판단만 모았다. 단위 시험(LogicTest)이 그대로 돌린다.

/** 귀에서 빼면 멈추고 다시 끼면 이어 준다. 앱이 멈춘 음악만 다시 튼다 */
class EarPause(private val windowMs: Long = 10 * 60_000L) {
    enum class Do { NOTHING, PAUSE, PLAY }

    private var last: Int? = null
    private var pausedAt = 0L
    var pausedByUs = false
        private set

    /** worn = 지금 낀 개수. null(모름)이면 직전 값을 그대로 둔다 */
    fun onWorn(worn: Int?, playing: Boolean, now: Long): Do {
        if (worn == null) return Do.NOTHING
        val before = last
        last = worn
        if (before == null || worn == before) return Do.NOTHING
        if (worn < before) {
            if (!playing) return Do.NOTHING
            pausedByUs = true
            pausedAt = now
            return Do.PAUSE
        }
        val resume = pausedByUs && now - pausedAt <= windowMs && !playing
        pausedByUs = false
        return if (resume) Do.PLAY else Do.NOTHING
    }

    /** 사용자가 직접 틀었거나 다른 이유로 음악이 시작됨 → 우리가 멈춘 것이 아니게 된다 */
    fun onStartedByOthers() {
        pausedByUs = false
    }

    /** 연결이 끊기거나 통화가 오면 처음부터 다시 센다 */
    fun reset() {
        last = null
        pausedByUs = false
    }
}

/** 같은 누름이 두 길(전용 채널, 블루투스 버튼)로 겹쳐 오면 하나만 통과시킨다 */
class PressGate(private val windowMs: Long = 700L) {
    private var count = 0
    private var via = ""
    private var at = 0L

    fun pass(count: Int, via: String, now: Long): Boolean {
        val twin = this.count == count && this.via != via && now - at < windowMs
        // 짝을 하나 버렸으면 그다음 누름은 새 누름이다
        this.count = if (twin) 0 else count
        this.via = via
        at = now
        return !twin
    }
}

/** 연결된 블루투스 기기 하나. uuids가 비어 있으면 아직 서비스 목록을 못 읽은 것 */
data class BtDev(val address: String, val name: String, val uuids: List<String>)

object MyPods {
    const val AAP_UUID = "74ec2172-0bad-4d01-8f77-997b2be0722a"
    private const val AAP_UUID_REVERSED = "2a72e02b-7b99-778f-014d-ad0b7221ec74"   // 바이트 순서를 뒤집어 주는 폰이 있다

    fun hasAap(d: BtDev): Boolean = d.uuids.any { it.equals(AAP_UUID, true) || it.equals(AAP_UUID_REVERSED, true) }

    private fun named(d: BtDev): Boolean = d.name.lowercase().let { "airpods" in it || "beats" in it || "에어팟" in it }

    /** 사용자가 고른 주소가 있으면 그것만, 없으면 에어팟 전용 서비스나 이름으로 판정한다 */
    fun isMine(d: BtDev, chosen: String): Boolean =
        if (chosen.isNotEmpty()) d.address.equals(chosen, true) else hasAap(d) || named(d)

    /** 막 붙은 기기가 내 에어팟일 수 있는지. 처음 페어링할 때는 전용 서비스 목록이 늦게 와서, 아직 모르면 일단 살펴본다 */
    fun maybeMine(d: BtDev, chosen: String): Boolean = isMine(d, chosen) || (chosen.isEmpty() && d.uuids.isEmpty())

    /** 여러 대면 지금 소리가 나가는 쪽 > 전용 서비스가 있는 쪽 > 이름만 맞는 쪽 */
    fun pick(connected: List<BtDev>, chosen: String, soundTo: Set<String>): BtDev? =
        connected.filter { isMine(it, chosen) }
            .sortedByDescending { (if (it.address in soundTo) 2 else 0) + (if (hasAap(it)) 1 else 0) }
            .firstOrNull()
}

/** 여러 경로의 값을 하나로 합치고, 마지막 값을 글로 저장·복원한다 */
object PodsMerge {
    private fun known(p: Pods): Boolean = p.left.pct >= 0 || p.right.pct >= 0 || p.case.pct >= 0 || (p.single?.pct ?: -1) >= 0

    private fun old(c: Cell): Cell = c.copy(live = false, charging = false)

    /** 이번에 못 받은 칸은 저장해 둔 값으로 채우되 "지금 값 아님"으로 표시한다 */
    private fun fill(now: Cell, saved: Cell?): Cell = if (now.pct >= 0 || saved == null || saved.pct < 0) now else old(saved)

    fun merge(aap: Pods?, ble: Pods?, saved: Pods?): Pods {
        val live = when {
            aap != null && known(aap) -> aap.copy(src = Src.AAP)
            ble != null && known(ble) && (ble.left.live || ble.right.live || ble.case.live) -> ble.copy(src = Src.BLE)
            else -> null
        }
        if (live != null) {
            // 근처 신호는 남의 것일 수 있으므로 저장값과 섞지 않는다
            if (live.src == Src.BLE) return live
            return live.copy(left = fill(live.left, saved?.left), right = fill(live.right, saved?.right), case = fill(live.case, saved?.case))
        }
        val worn = aap?.let { Triple(it.leftIn, it.rightIn, it.worn) }
        if (saved != null && known(saved)) {
            return saved.copy(
                src = Src.SAVED, left = old(saved.left), right = old(saved.right), case = old(saved.case), single = saved.single?.let(::old),
                leftIn = worn?.first, rightIn = worn?.second, worn = worn?.third
            )
        }
        return Pods(model = aap?.model.orEmpty(), leftIn = worn?.first, rightIn = worn?.second, worn = worn?.third)
    }

    fun pack(p: Pods): String =
        listOf(p.model.replace("|", " "), cell(p.left), cell(p.right), cell(p.case), p.single?.let(::cell).orEmpty()).joinToString("|")

    fun unpack(s: String?): Pods? {
        val f = s?.split("|") ?: return null
        if (f.size != 5) return null
        return Pods(src = Src.SAVED, model = f[0], left = uncell(f[1]), right = uncell(f[2]), case = uncell(f[3]), single = if (f[4].isEmpty()) null else uncell(f[4]))
    }

    private fun cell(c: Cell) = "${c.pct},${c.atMs}"

    private fun uncell(s: String): Cell {
        val f = s.split(",")
        return Cell(pct = f.getOrNull(0)?.toIntOrNull()?.takeIf { it in 0..100 } ?: -1, atMs = f.getOrNull(1)?.toLongOrNull() ?: 0L)
    }
}

/**
 * AI가 듣는 동안 에어팟 마이크 길을 언제 닫을지 정한다.
 * 녹음 알림은 마이크가 바뀔 때 오지 않으므로(노트10에서 확인) 짧은 간격으로 상태를 넣어 준다.
 */
class ListenWatch {
    enum class End { NOT_YET, NEVER_STARTED, FINISHED, TOO_LONG }

    private var from = 0L
    private var heardFrom = 0L
    private var quietFrom = 0L
    var heard = false
        private set

    fun start(now: Long) {
        from = now
        heardFrom = 0L
        quietFrom = 0L
        heard = false
    }

    fun step(recording: Boolean, now: Long): End {
        if (now - from >= MAX_MS) return End.TOO_LONG
        if (recording) {
            if (!heard) {
                heard = true
                heardFrom = now
            }
            quietFrom = 0L
            return End.NOT_YET
        }
        if (!heard) return if (now - from >= NO_START_MS) End.NEVER_STARTED else End.NOT_YET
        if (quietFrom == 0L) quietFrom = now
        // 시작하자마자 끊긴 것은 AI가 다시 여는 중일 수 있어 더 기다린다
        val wait = if (quietFrom - heardFrom >= SHORT_MS) QUIET_MS else QUIET_AFTER_SHORT_MS
        return if (now - quietFrom >= wait) End.FINISHED else End.NOT_YET
    }

    companion object {
        const val NO_START_MS = 7_000L
        const val SHORT_MS = 1_500L
        const val QUIET_MS = 900L
        const val QUIET_AFTER_SHORT_MS = 3_000L
        const val MAX_MS = 30 * 60_000L         // AI와 음성으로 길게 대화할 수 있다
    }
}
