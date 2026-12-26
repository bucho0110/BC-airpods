package com.bctool.airpods

import java.util.concurrent.ConcurrentSkipListMap

/** 꺼짐 / 기다림 / 여는 중 / 됨 / 다시 시도 예정 / 이 폰에서 안 됨 / 다른 앱이 씀 / 에어팟이 거절 */
enum class AapLink { OFF, WAIT, CONNECTING, READY, RETRY, UNSUPPORTED, BUSY, REFUSED }

data class AapSnapshot(
    val link: AapLink = AapLink.OFF,
    val note: String = "",                      // 화면에 그대로 나갈 한국어 한 문장
    val left: Cell = Cell(),
    val right: Cell = Cell(),
    val case: Cell = Cell(),
    val single: Cell? = null,
    val leftIn: Boolean? = null,
    val rightIn: Boolean? = null,
    val worn: Int? = null,
    val anc: Anc = Anc(),
    val model: String = "",                     // 사람이 읽는 기종 이름. 모르면 빈 글
    val claimable: Boolean = false,
    val claimed: Int = 0
)

/** 상태 기계가 바깥에 부탁하는 일. 시험에서는 가짜로 바꿔 시간을 마음대로 돌린다 */
interface AapIo {
    val sdk: Int
    val release: String
    fun now(): Long                             // 흐른 시간(ms). 시계를 고쳐도 변하지 않는 값
    fun wall(): Long                            // 화면에 보일 시각
    fun after(ms: Long, r: () -> Unit)
    fun linked(): Boolean                       // 음악이나 통화용 연결이 지금 살아 있는지
    fun hasService(): Boolean
    fun askServices()
    fun open(gen: Int)                          // 결과는 opened 또는 failed로 돌아온다
    fun write(gen: Int, b: ByteArray)           // 실패하면 closed로 돌아온다
    fun close(gen: Int, last: ByteArray?)       // last가 있으면 보낸 뒤 닫는다
    fun changed(s: AapSnapshot)
    fun pressed(count: Int)
    fun log(msg: String)
}

/** 전용 채널의 상태 기계. 모든 함수를 한 스레드에서만 부른다 */
class AapSession(private val io: AapIo) {
    companion object {
        const val MIN_SDK = 37
        const val ALL_CLAIMS = 0x0F
        val LADDER = longArrayOf(1500, 2000, 4000, 8000, 15000)     // 첫 간격은 소리 연결도 함께 끊겼는지 알 수 있을 만큼 둔다
        const val LADDER_END = 60_000L
        const val LINK_POLL = 1000L
        const val SDP_WAIT = 6000L
        const val SDP_POLL = 300L
        const val OPEN_LIMIT = 7000L            // 소켓 쪽 5초 감시자가 듣지 않을 때의 마지막 줄
        const val ANSWER_LIMIT = 10_000L
        const val STABLE = 20_000L              // 이만큼 버틴 연결이 끊기면 재시도 간격을 처음부터 센다
        const val TAKEN_WAIT = 1500L
        const val TAKEN_WINDOW = 60_000L
        const val CLOSE_GAP = 500L              // 에어팟은 채널을 하나만 받으므로 옛 채널이 닫힐 틈을 준다
        const val ANC_WAIT = 2000L
        const val FATAL_MAX = 3
    }

    @Volatile
    var snapshot = AapSnapshot()
        private set

    /** 지금 맡은 기기. 없으면 null */
    var device: String? = null
        private set

    private var link = AapLink.OFF
    private var note = ""

    /** 연결마다, 끊을 때마다 오른다. 번호가 지난 사건과 예약은 버린다 */
    private var gen = 0
    private var tries = 0
    private var fatals = 0
    private var takenAt: Long? = null
    private var closedAt: Long? = null

    // 기기가 같으면 연결이 바뀌어도 남는 것
    private var lastDevice: String? = null
    private var left = Cell()
    private var right = Cell()
    private var case = Cell()
    private var single: Cell? = null
    private var number = ""
    private var firmware = ""
    private var model: AapModel? = null
    private var wantClaim = 0

    // 이번 연결 동안만 맞는 것
    private var busySocket = false
    private var greeted = false
    private var accepted = false
    private var readyAt: Long? = null
    private var gotBattery = false
    private var ear: AapMsg.Ear? = null
    private var primaryLeft: Boolean? = null
    private var primaryFresh = false            // 마지막 착용 알림 뒤에 주 유닛 알림을 받았는지
    private var claimWritten: Int? = null
    private var ancMode: Int? = null
    private var offAllowed = false
    private var ancWant: Int? = null
    private var ancSerial = 0
    private var ancNote = ""

    // 진단
    private val counts = ConcurrentSkipListMap<String, Int>()
    private val settings = ConcurrentSkipListMap<Int, String>()
    private val logged = HashMap<AapLink, String>()

    // ---- 바깥에서 부르는 것 ----

    fun start(key: String, delayMs: Long) {
        if (device == key) return
        if (device != null) stop()
        if (lastDevice != key) {
            lastDevice = key
            left = Cell(); right = Cell(); case = Cell(); single = null
            number = ""; firmware = ""; model = null
            counts.clear(); settings.clear()
        }
        device = key
        begin(delayMs, "소리 연결이 자리 잡기를 기다리는 중")
        publish()
    }

    fun stop() {
        if (device == null) return
        shut(true)
        device = null
        move(AapLink.OFF, "")
        publish()
    }

    fun retryNow() {
        if (device == null || link == AapLink.WAIT || link == AapLink.CONNECTING) return
        shut(true)
        begin(CLOSE_GAP, "전용 채널을 다시 여는 중")
        publish()
    }

    fun setClaim(mask: Int) {
        wantClaim = mask and ALL_CLAIMS
        pushClaim()
        publish()
    }

    fun setAnc(mode: Int) {
        val e = ear
        when {
            link != AapLink.READY -> ancNote = "전용 채널이 연결되지 않아 바꿀 수 없음"
            mode !in allowed() -> ancNote = "이 에어팟에서 바꿀 수 없는 모드"
            e != null && e.primary == AapCodec.IN_CASE && e.secondary == AapCodec.IN_CASE -> ancNote = "두 쪽 모두 케이스 안에 있어 바꿀 수 없음"
            ancWant == mode -> return
            ancWant == null && ancMode == mode -> ancNote = ""
            else -> {
                ancWant = mode
                ancNote = ""
                val s = ++ancSerial
                sendAnc(mode)
                later(ANC_WAIT) {
                    if (s != ancSerial) return@later
                    sendAnc(mode)
                    later(ANC_WAIT) { if (s == ancSerial) giveUpAnc(mode) }
                }
            }
        }
        publish()
    }

    // ---- 소켓에서 오는 사건 ----

    fun opened(g: Int) {
        if (stale(g)) return
        greet()
        later(200) { greet() }
        later(3000) { if (!gotBattery) write(AapCodec.NOTIFY) }
        later(5000) { if (!gotBattery) greet() }
        later(ANSWER_LIMIT) { if (link != AapLink.READY) retry("채널은 열렸지만 에어팟이 답하지 않음") }
        publish()
    }

    /** hopeless: 다시 해도 이 폰에서는 안 될 근거가 분명한 오류 */
    fun failed(g: Int, why: String, hopeless: Boolean) {
        if (stale(g)) return
        retry(why, hopeless)
        publish()
    }

    fun closed(g: Int, why: String) {
        if (stale(g)) return
        retry(why)
        publish()
    }

    fun received(g: Int, b: ByteArray) {
        if (stale(g)) return
        when (val m = AapCodec.parse(b)) {
            is AapMsg.Bad -> count("버림(${m.why})")
            is AapMsg.OtherPacket -> count("다른 묶음 ${m.type}")
            is AapMsg.Opened -> {
                count("열기 응답(상태 ${m.status})")
                if (m.service == AapCodec.SERVICE) when {
                    m.status == 0 -> accepted = true
                    // 여는 묶음을 여러 번 보내므로, 이미 열린 뒤의 거절은 중복 요청에 대한 것이다
                    accepted || link == AapLink.READY -> io.log("열린 뒤에 온 거절 응답은 무시 (상태 ${m.status})")
                    else -> {
                        shut(false)
                        move(AapLink.REFUSED, "에어팟이 전용 채널을 거절함 (상태 ${m.status})")
                    }
                }
            }
            is AapMsg.Closed -> {
                count("끊음 알림(서비스 ${m.service})")
                if (m.service == AapCodec.SERVICE) taken()
            }
            else -> {
                count("%02X".format((b[4].toInt() and 0xFF) or ((b[5].toInt() and 0xFF) shl 8)))
                if (link != AapLink.READY) ready()
                handle(m)
            }
        }
        publish()
    }

    // ---- 연결 ----

    private fun begin(delayMs: Long, why: String) {
        tries = 0; fatals = 0; takenAt = null
        logged.clear()
        if (io.sdk < MIN_SDK) {
            move(AapLink.UNSUPPORTED, "이 폰(안드로이드 ${io.release})에서는 전용 채널을 열 수 없음. 안드로이드 17 이상이 필요함")
            return
        }
        move(AapLink.WAIT, why)
        val gap = closedAt?.let { it + CLOSE_GAP - io.now() } ?: 0L
        later(maxOf(delayMs, gap, 0L)) { check() }
    }

    private fun check() {
        if (!io.linked()) {
            // 끊긴 뒤에 열려고 하면 그 시도가 블루투스 연결을 도로 깨워, 에어팟이 다른 기기로 넘어가는 것을 방해한다
            move(AapLink.WAIT, "소리 연결이 끊겨 기다리는 중")
            return later(LINK_POLL) { check() }
        }
        if (io.hasService()) return connect()
        move(AapLink.WAIT, "에어팟의 서비스 목록을 확인하는 중")
        io.askServices()
        waitService(io.now() + SDP_WAIT)
    }

    private fun waitService(until: Long): Unit = later(SDP_POLL) {
        when {
            io.hasService() -> check()
            io.now() >= until -> retry("에어팟의 서비스 목록에서 전용 채널을 찾지 못함")
            else -> waitService(until)
        }
    }

    private fun connect() {
        move(AapLink.CONNECTING, "전용 채널을 여는 중")
        busySocket = true
        val g = ++gen
        io.open(g)
        later(OPEN_LIMIT) { if (link == AapLink.CONNECTING && !greeted) retry("연결 시도가 끝나지 않음") }
    }

    private fun greet() {
        greeted = true
        write(AapCodec.HANDSHAKE)
        write(AapCodec.FEATURES)
        write(AapCodec.NOTIFY)
    }

    private fun ready() {
        readyAt = io.now()
        fatals = 0
        logged.clear()
        move(AapLink.READY, "전용 채널 연결됨")
        pushClaim()
    }

    private fun retry(why: String, hopeless: Boolean = false) {
        fatals = if (hopeless) fatals + 1 else 0
        shut(false)
        if (fatals >= FATAL_MAX) return move(AapLink.UNSUPPORTED, "이 폰에서 전용 채널을 열지 못함: $why")
        val wait = LADDER.getOrElse(tries) { LADDER_END }
        tries++
        move(AapLink.RETRY, "$why. ${if (wait < 1000) "곧" else "${wait / 1000}초 뒤"} 다시 시도")
        later(wait) { check() }
    }

    private fun taken() {
        val now = io.now()
        val again = takenAt?.let { now - it < TAKEN_WINDOW } ?: false
        shut(false)
        if (again) return move(AapLink.BUSY, "다른 에어팟 앱이 채널을 쓰는 중")
        takenAt = now
        move(AapLink.RETRY, "다른 에어팟 앱이 채널을 가져감. 한 번 되찾아 봄")
        later(TAKEN_WAIT) { check() }
    }

    /** 소켓을 닫고 이번 연결의 값을 비운다. restore면 가져온 누름을 에어팟에 돌려준 뒤 닫는다 */
    private fun shut(restore: Boolean) {
        val giveBack = restore && link == AapLink.READY && (claimWritten ?: 0) != 0
        if (busySocket) {
            io.close(gen, if (giveBack) AapCodec.control(AapCodec.ID_CLAIM, 0) else null)
            closedAt = io.now()
        }
        if (readyAt?.let { io.now() - it >= STABLE } == true) tries = 0
        gen++
        busySocket = false; accepted = false; greeted = false; readyAt = null; gotBattery = false
        ear = null; primaryLeft = null; primaryFresh = false
        claimWritten = null
        ancNote = if (ancWant != null) "채널이 끊겨 소음 모드를 바꾸지 못함" else ""
        ancMode = null; offAllowed = false; ancWant = null; ancSerial++
        left = old(left); right = old(right); case = old(case); single = single?.let { old(it) }
    }

    private fun stale(g: Int): Boolean {
        if (g == gen && busySocket) return false
        count("늦게 온 옛 사건")
        return true
    }

    private fun later(ms: Long, r: () -> Unit) {
        val g = gen
        io.after(ms) {
            if (g == gen && device != null) {
                r()
                publish()
            }
        }
    }

    private fun write(b: ByteArray) {
        if (AapCodec.sendable(b)) io.write(gen, b) else io.log("허용하지 않은 명령이라 보내지 않음")
    }

    // ---- 받은 값 ----

    private fun handle(m: AapMsg) {
        when (m) {
            is AapMsg.Battery -> for (p in m.parts) {
                gotBattery = true
                when (p.part) {
                    AapCodec.PART_LEFT -> left = merge(left, p)
                    AapCodec.PART_RIGHT -> right = merge(right, p)
                    AapCodec.PART_CASE -> case = merge(case, p)
                    AapCodec.PART_SINGLE -> single = merge(single ?: Cell(), p)
                }
            }
            is AapMsg.Ear -> {
                // 주·부가 서로 바뀌면 착용 값이 먼저 뒤집혀 오고 주 유닛 알림이 뒤따른다. 그 사이에는 좌우를 말하지 않는다
                val was = ear
                if (was != null && !primaryFresh && was.primary != was.secondary && was.primary == m.secondary && was.secondary == m.primary) primaryLeft = null
                ear = m
                primaryFresh = false
            }
            is AapMsg.Primary -> {
                primaryLeft = m.left
                primaryFresh = true
            }
            is AapMsg.Info -> {
                if (m.model != number) io.log("기종 번호 ${m.model}, 펌웨어 ${m.firmware.ifEmpty { "모름" }}")
                number = m.model
                firmware = m.firmware
                model = AapCodec.model(m.model)
                pushClaim()
            }
            is AapMsg.Control -> {
                settings[m.id] = if (m.second == 0) "${m.value}" else "${m.value}/${m.second}"
                when (m.id) {
                    AapCodec.ID_ANC -> if (m.value in AapCodec.ANC_OFF..AapCodec.ANC_ADAPTIVE) {
                        ancMode = m.value
                        if (ancWant == m.value) {
                            ancWant = null
                            ancSerial++
                        }
                    }
                    AapCodec.ID_ALLOW_OFF -> offAllowed = m.value == 1
                }
            }
            is AapMsg.Press -> {
                val mine = (claimWritten ?: 0) shr (m.count - 1) and 1 == 1
                io.log("누름 ${if (m.count == 4) "길게" else "${m.count}회"} (${if (m.left) "왼쪽" else "오른쪽"})${if (mine) "" else " - 가져온 종류가 아니라 무시"}")
                if (mine) io.pressed(m.count)
            }
            else -> Unit                        // 쓰지 않는 메시지. 개수만 센다
        }
    }

    private fun merge(was: Cell, p: BatteryPart): Cell = when {
        // 끊긴 부위에 붙어 온 숫자는 지금 값이 아니다. "모름"에 붙은 0도 진짜 0%로 볼 수 없다
        p.state == AapCodec.DISCONNECTED || (p.state == 0 && p.pct == 0) -> old(was)
        else -> Cell(p.pct, p.charging, true, io.wall())
    }

    private fun old(c: Cell) = if (c.pct < 0) Cell() else c.copy(live = false, charging = false)

    // ---- 누름 가져오기 ----

    /** 되돌아오는 보고를 기다리지 않는다. 에어팟이 이 값은 알려 주지 않는 것으로 보인다 */
    private fun pushClaim() {
        if (link != AapLink.READY || model?.claimable != true || claimWritten == wantClaim) return
        write(AapCodec.control(AapCodec.ID_CLAIM, wantClaim))
        claimWritten = wantClaim
    }

    // ---- 소음 모드 ----

    private fun allowed(): List<Int> {
        if (link != AapLink.READY) return emptyList()
        val m = model ?: AapCodec.model("")     // 기종을 아직 모르면 모르는 기종과 똑같이 다룬다
        if (m.anc.isEmpty() || (!m.ancSure && ancMode == null)) return emptyList()
        return if (offAllowed) m.anc + AapCodec.ANC_OFF else m.anc
    }

    private fun sendAnc(mode: Int) {
        // 허용 표시가 없으면 '끔'은 거절된다
        if (mode == AapCodec.ANC_OFF) write(AapCodec.control(AapCodec.ID_ALLOW_OFF, 1))
        write(AapCodec.control(AapCodec.ID_ANC, mode))
    }

    private fun giveUpAnc(mode: Int) {
        ancWant = null
        ancSerial++
        // 연달아 바꾸다 제자리로 돌아온 경우에는 에어팟이 따로 알리지 않을 수 있다
        ancNote = if (ancMode == mode) "" else "에어팟이 응답하지 않아 원래 모드로 되돌림"
        if (ancNote.isNotEmpty()) io.log("소음 모드 $mode: $ancNote")
    }

    // ---- 알리기 ----

    private fun move(to: AapLink, why: String) {
        link = to
        note = why
        // 1분마다 되풀이되는 같은 실패가 기록을 다 차지하지 않게 한다
        if (logged.put(to, why) != why) io.log("$to $why")
    }

    private fun publish() {
        val e = ear
        val m = model
        val headset = m?.headset == true || single != null
        val s = AapSnapshot(
            link, note, left, right, case,
            single ?: if (headset) Cell() else null,
            leftIn = if (e == null || headset) null else primaryLeft?.let { (if (it) e.primary else e.secondary) == AapCodec.IN_EAR },
            rightIn = if (e == null || headset) null else primaryLeft?.let { (if (it) e.secondary else e.primary) == AapCodec.IN_EAR },
            worn = e?.let {
                val n = listOf(it.primary, it.secondary).count { v -> v == AapCodec.IN_EAR }
                if (headset) minOf(n, 1) else n
            },
            anc = Anc(allowed(), ancWant ?: ancMode, ancWant != null, ancNote),
            model = m?.name ?: "",
            claimable = m?.claimable == true,
            claimed = claimWritten ?: 0
        )
        val was = snapshot
        snapshot = s
        if (timeless(s) != timeless(was)) io.changed(s)
    }

    /** 같은 값이 다시 온 것뿐이면 바뀐 것으로 치지 않는다 */
    private fun timeless(s: AapSnapshot): AapSnapshot {
        fun f(c: Cell) = c.copy(atMs = 0)
        return s.copy(left = f(s.left), right = f(s.right), case = f(s.case), single = s.single?.let { f(it) })
    }

    private fun count(what: String) {
        val key = if (counts.size < 60 || counts.containsKey(what)) what else "그 밖"    // 쓰레기 값이 이어져도 표가 커지지 않게
        counts[key] = (counts[key] ?: 0) + 1
    }

    fun diag(): String = buildString {
        appendLine("상태 $link / $note")
        appendLine("연결 번호 $gen, 재시도 $tries, 막힘 오류 $fatals, 기종 번호 ${number.ifEmpty { "모름" }}, 펌웨어 ${firmware.ifEmpty { "모름" }}")
        appendLine("누름 가져오기: 원함 $wantClaim, 보냄 ${claimWritten ?: "안 보냄"} / 소음 모드 ${ancMode ?: "모름"}, 끔 허용 $offAllowed")
        appendLine("에어팟 설정값(번호=값): " + settings.entries.joinToString(", ") { "%02X=%s".format(it.key, it.value) }.ifEmpty { "없음" })
        append("받은 것: " + if (counts.isEmpty()) "없음" else counts.entries.joinToString(", ") { "${it.key}=${it.value}" })
    }
}
