package com.bctool.airpods

/** 에어팟이 보낸 묶음 하나를 풀어낸 결과 */
sealed class AapMsg {
    /** 채널 열기 응답. status가 0이 아니면 거절 */
    data class Opened(val service: Int, val status: Int, val major: Int, val minor: Int, val features: Long) : AapMsg()

    /** 채널 끊음 알림 */
    data class Closed(val service: Int, val status: Int) : AapMsg()
    data class Battery(val parts: List<BatteryPart>) : AapMsg()

    /** 왼쪽·오른쪽이 아니라 주·부 유닛 순서다. 값은 AapCodec.IN_EAR 등 */
    data class Ear(val primary: Int, val secondary: Int) : AapMsg()
    data class Primary(val left: Boolean) : AapMsg()
    data class Control(val id: Int, val value: Int) : AapMsg() {
        /** 값이 둘인 설정의 뒤 값. 길게 누르기는 (오른쪽, 왼쪽)으로 온다. 진단에만 쓴다 */
        var second = 0
    }

    /** count: 1·2·3회, 4 = 길게 */
    data class Press(val count: Int, val left: Boolean) : AapMsg()

    /** 일련번호는 일부러 담지 않는다 */
    data class Info(val name: String, val model: String, val firmware: String) : AapMsg()

    /** 형식은 맞지만 쓰지 않는 메시지 */
    data class Other(val opcode: Int) : AapMsg()

    /** 메시지가 아닌 다른 종류의 묶음 */
    data class OtherPacket(val type: Int) : AapMsg()

    /** 길이가 모자라거나 값이 표에 없어 버린다 */
    data class Bad(val why: String) : AapMsg()
}

data class BatteryPart(val part: Int, val pct: Int, val state: Int) {
    val charging: Boolean get() = state == AapCodec.CHARGING || state == AapCodec.CHARGING_OPTIMIZED
}

/** 기종별로 되는 것. ancSure=false면 에어팟이 소음 모드 값을 실제로 알려 준 뒤에만 믿는다 */
data class AapModel(
    val name: String,
    val anc: List<Int> = emptyList(),
    val ancSure: Boolean = true,
    val claimable: Boolean = false,
    val headset: Boolean = false
)

/** 바이트 ↔ 뜻. 안드로이드에 기대지 않는다 */
object AapCodec {
    const val PSM = 0x1001
    const val SERVICE = 4

    const val OP_BATTERY = 0x04
    const val OP_EAR = 0x06
    const val OP_PRIMARY = 0x08
    const val OP_CONTROL = 0x09
    const val OP_NOTIFY = 0x0F
    const val OP_PRESS = 0x19
    const val OP_INFO = 0x1D
    const val OP_FEATURES = 0x4D

    const val ID_ANC = 0x0D
    const val ID_ALLOW_OFF = 0x34
    const val ID_CLAIM = 0x39

    const val PART_SINGLE = 1
    const val PART_RIGHT = 2
    const val PART_LEFT = 4
    const val PART_CASE = 8

    const val CHARGING = 1
    const val DISCONNECTED = 4
    const val CHARGING_OPTIMIZED = 5

    const val IN_EAR = 0
    const val OUT = 1
    const val IN_CASE = 2
    const val LOST = 3

    const val ANC_OFF = 1
    const val ANC_ON = 2
    const val ANC_TRANSPARENT = 3
    const val ANC_ADAPTIVE = 4

    // ---- 보내기 ----

    val HANDSHAKE: ByteArray get() = byteArrayOf(0, 0, 4, 0, 1, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    val FEATURES: ByteArray get() = message(OP_FEATURES, 0xD7, 0, 0, 0, 0, 0, 0, 0)
    val NOTIFY: ByteArray get() = message(OP_NOTIFY, 0xFF, 0xFF, 0xFF, 0xFF)

    fun message(opcode: Int, vararg body: Int): ByteArray {
        val out = ByteArray(6 + body.size)
        out[0] = 4
        out[2] = 4
        out[4] = opcode.toByte()
        out[5] = (opcode shr 8).toByte()
        for (i in body.indices) out[6 + i] = body[i].toByte()
        return out
    }

    fun control(id: Int, value: Int): ByteArray = message(OP_CONTROL, id, value, 0, 0, 0)

    /** 이 앱이 보내도 되는 것만 참. 설정을 망칠 수 있는 명령이 실수로 나가지 않게 보내기 직전에 확인한다 */
    fun sendable(b: ByteArray): Boolean = when {
        b.contentEquals(HANDSHAKE) || b.contentEquals(FEATURES) || b.contentEquals(NOTIFY) -> true
        b.size != 11 || !b.copyOf(6).contentEquals(message(OP_CONTROL)) -> false
        else -> u8(b, 6) == ID_ANC || u8(b, 6) == ID_ALLOW_OFF || u8(b, 6) == ID_CLAIM
    }

    // ---- 받기 ----

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)

    /** 읽기 한 번에 온 묶음 하나를 푼다. 무엇이 와도 예외를 내지 않는다 */
    fun parse(b: ByteArray): AapMsg {
        if (b.size < 2) return AapMsg.Bad("2바이트 미만")
        return when (val type = u16(b, 0)) {
            1 -> if (b.size < 18) AapMsg.Bad("열기 응답이 짧음") else {
                var features = 0L
                for (i in 7 downTo 0) features = (features shl 8) or u8(b, 10 + i).toLong()
                AapMsg.Opened(u16(b, 2), u16(b, 4), u16(b, 6), u16(b, 8), features)
            }
            2 -> if (b.size < 4) AapMsg.Bad("끊음 알림이 짧음") else AapMsg.Closed(u16(b, 2), if (b.size >= 6) u16(b, 4) else 0)
            4 -> if (b.size < 6) AapMsg.Bad("메시지가 짧음") else body(u16(b, 4), b)
            else -> AapMsg.OtherPacket(type)
        }
    }

    private fun body(op: Int, b: ByteArray): AapMsg {
        val n = b.size - 6
        return when (op) {
            OP_BATTERY -> if (n < 1) AapMsg.Bad("배터리가 짧음") else battery(b)
            OP_EAR -> if (n < 2) AapMsg.Bad("착용이 짧음") else AapMsg.Ear(minOf(u8(b, 6), LOST), minOf(u8(b, 7), LOST))
            OP_PRIMARY -> when {
                n < 4 -> AapMsg.Bad("주 유닛이 짧음")
                u8(b, 6) == 1 || u8(b, 6) == 2 -> AapMsg.Primary(u8(b, 6) == 1)
                else -> AapMsg.Bad("모르는 주 유닛")
            }
            OP_CONTROL -> if (n < 2) AapMsg.Bad("설정이 짧음") else AapMsg.Control(u8(b, 6), u8(b, 7)).apply { if (n >= 3) second = u8(b, 8) }
            OP_PRESS -> when {
                n < 2 -> AapMsg.Bad("누름이 짧음")
                u8(b, 6) !in 5..8 || u8(b, 7) !in 1..2 -> AapMsg.Bad("모르는 누름")
                else -> AapMsg.Press(u8(b, 6) - 4, u8(b, 7) == 1)
            }
            OP_INFO -> info(b)
            else -> AapMsg.Other(op)
        }
    }

    private fun battery(b: ByteArray): AapMsg {
        val parts = ArrayList<BatteryPart>()
        var i = 7
        repeat(u8(b, 6)) {
            if (i + 5 > b.size) return@repeat           // 잘린 묶음은 버린다
            val p = BatteryPart(u8(b, i), u8(b, i + 2), u8(b, i + 3))
            // 127·255 같은 값은 "모름" 표시로 온다
            if (p.pct <= 100 && (p.part == PART_SINGLE || p.part == PART_RIGHT || p.part == PART_LEFT || p.part == PART_CASE)) parts.add(p)
            i += 5
        }
        return AapMsg.Battery(parts)
    }

    /** 앞 5바이트의 뜻은 판마다 달라 건너뛰고, 0으로 끊은 글 가운데 필요한 것만 꺼낸다 */
    private fun info(b: ByteArray): AapMsg {
        if (b.size <= 11) return AapMsg.Bad("기기 정보가 짧음")
        val words = ArrayList<String>()
        var from = 11
        for (i in 11 until b.size) {
            if (b[i] != 0.toByte()) continue
            words.add(String(b, from, i - from, Charsets.UTF_8))
            from = i + 1
            if (words.size == 5) break
        }
        // 화면과 로그에 나갈 값이라 이상한 글자가 섞이면 받지 않는다
        val model = words.getOrElse(1) { "" }
        if (!model.matches(Regex("[A-Za-z0-9-]{1,16}"))) return AapMsg.Bad("기종 번호를 읽지 못함")
        val firmware = words.getOrElse(4) { "" }.takeIf { it.matches(Regex("[A-Za-z0-9.]{1,40}")) } ?: ""
        return AapMsg.Info(words[0], model, firmware)
    }

    // ---- 기종 표 ----

    private val BASIC_ANC = listOf(ANC_ON, ANC_TRANSPARENT)
    private val FULL_ANC = listOf(ANC_ON, ANC_TRANSPARENT, ANC_ADAPTIVE)

    private val MODELS: Map<String, AapModel> = HashMap<String, AapModel>().apply {
        fun add(m: AapModel, vararg numbers: String) = numbers.forEach { put(it, m) }
        add(AapModel("에어팟 1세대"), "A1523", "A1722")
        add(AapModel("에어팟 2세대"), "A2031", "A2032")
        add(AapModel("에어팟 3세대"), "A2564", "A2565")
        add(AapModel("에어팟 4"), "A3050", "A3053", "A3054")
        add(AapModel("에어팟 4 (노이즈 캔슬링)", FULL_ANC, claimable = true), "A3055", "A3056", "A3057")
        // 5세대의 누름 가져오기는 공개 앱마다 판단이 달라 막아 둔다
        add(AapModel("에어팟 5", FULL_ANC), "A3531", "A3532", "A3533")
        add(AapModel("에어팟 5 (무선 충전 케이스)", FULL_ANC), "A3439", "A3440", "A3441")
        add(AapModel("에어팟 프로 1세대", BASIC_ANC), "A2083", "A2084")
        add(AapModel("에어팟 프로 2 (라이트닝)", FULL_ANC, claimable = true), "A2698", "A2699", "A2931")
        add(AapModel("에어팟 프로 2 (USB-C)", FULL_ANC, claimable = true), "A3047", "A3048", "A3049")
        add(AapModel("에어팟 프로 3", FULL_ANC, claimable = true), "A3063", "A3064", "A3065")
        add(AapModel("에어팟 맥스", BASIC_ANC, headset = true), "A2096")
        add(AapModel("에어팟 맥스 (USB-C)", BASIC_ANC, headset = true), "A3184")
        add(AapModel("에어팟 맥스 2", FULL_ANC, headset = true), "A3454")
        // 비츠는 이 채널로 소음 모드를 바꾼 기록을 찾지 못했다
        val beats = AapModel("", BASIC_ANC, ancSure = false)
        add(beats.copy(name = "비츠 솔로 프로", headset = true), "A1881")
        add(beats.copy(name = "비츠 스튜디오 프로", headset = true), "A2924")
        add(beats.copy(name = "비츠 360", headset = true), "A3577")
        add(beats.copy(name = "비츠 스튜디오 버즈"), "A2512", "A2513", "A2514")
        add(beats.copy(name = "비츠 스튜디오 버즈+"), "A2871", "A2872", "A2952")
        add(beats.copy(name = "비츠 핏 프로"), "A2576", "A2577", "A2578")
        add(beats.copy(name = "파워비츠 프로 2"), "A3157", "A3158", "A3159")
        add(AapModel("비츠 스튜디오 3", headset = true), "A1914")
        add(AapModel("비츠 솔로 3", headset = true), "A1796")
        add(AapModel("비츠 솔로 4", headset = true), "A3140")
        add(AapModel("비츠 솔로 버즈"), "A3150", "A3151", "A3153")
        add(AapModel("비츠 플렉스"), "A2295")
        add(AapModel("비츠X"), "A1763")
        add(AapModel("파워비츠 3"), "A1747")
        add(AapModel("파워비츠 4"), "A2015")
        add(AapModel("파워비츠 프로"), "A2047", "A2048", "A2453", "A2454")
    }

    fun model(number: String): AapModel = MODELS[number] ?: AapModel("에어팟 ($number)", BASIC_ANC, ancSure = false)
}
