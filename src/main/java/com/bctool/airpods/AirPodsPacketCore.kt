package com.bctool.airpods

import kotlin.math.abs

/**
 * 근처 신호 해석. 안드로이드 API에 의존하지 않는다.
 * - Apple Continuity Proximity Pairing(0x07) 엄격 파서. 잡히는 것은 남의 에어팟일 수 있어 "추정" 값이다
 * - 주변 애플 기기 오탐을 막는 "내 에어팟" 락온 추적기(지문 학습 + RSSI + 값 연속성 + 착용 흔들림 거르기)
 * - 에어팟 버튼 횟수 → 동작 매핑
 */
object AirPodsPacketCore {

    const val TYPE_PROXIMITY_PAIRING = 0x07
    const val PROXIMITY_PAIRING_LENGTH = 0x19
    const val LOCKED_PAIRING_LENGTH = 17       // 요즘 에어팟이 쓰는 짧은 형식. 06 뒤 16바이트가 암호라 열쇠 없이는 못 읽는다
    const val PAIRING_MODE_PAIRED = 0x01
    const val PACKET_MIN_SIZE = 27

    // 버튼 동작 코드
    const val ACT_PLAY_PAUSE = "PLAY_PAUSE"
    const val ACT_NEXT_TRACK = "NEXT_TRACK"
    const val ACT_PREV_TRACK = "PREV_TRACK"
    const val ACT_VOL_UP = "VOL_UP"
    const val ACT_VOL_DOWN = "VOL_DOWN"
    const val ACT_AI_ASSIST = "AI_ASSIST"
    const val ACT_NONE = "NONE"

    val DEFAULT_CLICK_ACTIONS: Map<Int, String> = mapOf(
        1 to ACT_PLAY_PAUSE,
        2 to ACT_AI_ASSIST,
        3 to ACT_NEXT_TRACK
    )

    /** headset = 헤드폰형·목걸이형. 좌우 배터리가 따로 없다 */
    data class ModelSpec(val modelName: String, val headset: Boolean = false)

    // 오탐 차단(식별)에는 쓰지 않는다. 미등록 코드도 학습 락온으로 정상 동작한다.
    val MODEL_CATALOG: Map<Int, ModelSpec> = mapOf(
        0x0220 to ModelSpec("에어팟 1세대"),
        0x0F20 to ModelSpec("에어팟 2세대"),
        0x1320 to ModelSpec("에어팟 3세대"),
        0x1920 to ModelSpec("에어팟 4"),
        0x1B20 to ModelSpec("에어팟 4 (노이즈 캔슬링)"),
        0x3620 to ModelSpec("에어팟 5"),
        0x3020 to ModelSpec("에어팟 5 (무선 충전 케이스)"),
        0x0E20 to ModelSpec("에어팟 프로 1세대"),
        0x1420 to ModelSpec("에어팟 프로 2 (라이트닝)"),
        0x2420 to ModelSpec("에어팟 프로 2 (USB-C)"),
        0x2720 to ModelSpec("에어팟 프로 3"),
        0x0A20 to ModelSpec("에어팟 맥스", headset = true),
        0x1F20 to ModelSpec("에어팟 맥스 (USB-C)", headset = true),
        0x2D20 to ModelSpec("에어팟 맥스 2", headset = true),
        0x0320 to ModelSpec("파워비츠 3", headset = true),
        0x0520 to ModelSpec("비츠X", headset = true),
        0x0620 to ModelSpec("비츠 솔로 3", headset = true),
        0x0920 to ModelSpec("비츠 스튜디오 3", headset = true),
        0x0B20 to ModelSpec("파워비츠 프로"),
        0x0C20 to ModelSpec("비츠 솔로 프로", headset = true),
        0x0D20 to ModelSpec("파워비츠 4", headset = true),
        0x1020 to ModelSpec("비츠 플렉스", headset = true),
        0x1120 to ModelSpec("비츠 스튜디오 버즈"),
        0x1220 to ModelSpec("비츠 핏 프로"),
        0x1620 to ModelSpec("비츠 스튜디오 버즈+"),
        0x1720 to ModelSpec("비츠 스튜디오 프로", headset = true),
        0x1D20 to ModelSpec("파워비츠 프로 2"),
        0x2520 to ModelSpec("비츠 솔로 4", headset = true),
        0x2620 to ModelSpec("비츠 솔로 버즈"),
        0x3820 to ModelSpec("비츠 360", headset = true)
    )

    fun hex4(v: Int): String = String.format("0x%04X", v)

    fun modelName(modelId: Int): String =
        MODEL_CATALOG[modelId]?.modelName ?: "Apple 오디오 (${hex4(modelId)})"

    fun fingerprintOf(modelId: Int, colorCode: Int, useColor: Boolean): String =
        if (useColor) String.format("%04X:%02X", modelId, colorCode) else String.format("%04X", modelId)

    data class ProximityPacket(
        val modelId: Int,
        val colorCode: Int,
        val leftPct: Int,
        val rightPct: Int,
        val casePct: Int,
        val leftCharging: Boolean,
        val rightCharging: Boolean,
        val caseCharging: Boolean,
        val leftInEar: Boolean,
        val rightInEar: Boolean,
        val rssi: Int,
        val rawHex: String
    ) {
        fun swapped(): ProximityPacket = copy(
            leftPct = rightPct,
            rightPct = leftPct,
            leftCharging = rightCharging,
            rightCharging = leftCharging,
            leftInEar = rightInEar,
            rightInEar = leftInEar
        )

        fun sameValues(o: ProximityPacket): Boolean =
            leftPct == o.leftPct && rightPct == o.rightPct && casePct == o.casePct &&
                leftCharging == o.leftCharging && rightCharging == o.rightCharging &&
                caseCharging == o.caseCharging && leftInEar == o.leftInEar && rightInEar == o.rightInEar
    }

    private fun u(b: Byte): Int = b.toInt() and 0xFF

    // 11~14는 100%를 넘긴 값이 실제로 관측되어 100으로 본다. 15는 모름
    private fun toPct(v: Int): Int = when (v) {
        in 0..10 -> v * 10
        in 11..14 -> 100
        else -> -1
    }

    fun toHex(bytes: ByteArray, count: Int = bytes.size): String =
        bytes.take(count).joinToString("") { String.format("%02X", it.toInt() and 0xFF) }

    /**
     * 애플 데이터는 [종류][길이][내용]이 여러 개 이어 붙어 온다. 07 19 01 조각만 잘라 낸다.
     * 그 앞에서 길이가 어긋나면 경계를 믿을 수 없으므로 null. 뒤쪽이 잘린 것은 상관없다.
     */
    private fun findPairing(data: ByteArray): ByteArray? {
        var i = 0
        while (i + 2 <= data.size) {
            val len = u(data[i + 1])
            val end = i + 2 + len
            if (end > data.size) return null
            if (u(data[i]) == TYPE_PROXIMITY_PAIRING && len == PROXIMITY_PAIRING_LENGTH &&
                u(data[i + 2]) == PAIRING_MODE_PAIRED
            ) return data.copyOfRange(i, end)
            i = end
        }
        return null
    }

    /**
     * 제조사 데이터(0x004C 뒤 바이트열)에서 배터리·착용 조각을 찾아 해석한다. 없거나 이상하면 null.
     * 조각 배치: [0]=0x07 [1]=0x19 [2]=0x01 [3..4]=기종 [5]=상태 [6]=좌우 배터리
     *           [7]=충전 플래그(상위)+케이스 배터리(하위) [8]=뚜껑 [9]=색상 [10]=연결 상태 [11..26]=암호화
     * 좌우 해석은 OpenPods·CAPod 공개 구현 기준: 상태 0x20 비트가 0이면 상위 니블이 왼쪽.
     */
    fun parseProximityPairing(data: ByteArray, rssi: Int): ProximityPacket? {
        val mfg = findPairing(data) ?: return null
        // Apple 오디오 기종 코드는 하위 바이트가 0x20이다 (예: 0x0E20, 0x1420)
        if (u(mfg[4]) != 0x20) return null

        val modelId = (u(mfg[3]) shl 8) or u(mfg[4])
        val status = u(mfg[5])
        val hi = (u(mfg[6]) ushr 4) and 0x0F
        val lo = u(mfg[6]) and 0x0F
        val caseRaw = u(mfg[7]) and 0x0F
        val chargeFlags = (u(mfg[7]) ushr 4) and 0x0F
        val flipped = (status and 0x20) == 0
        val thisPodInCase = (status and 0x40) != 0
        val leftRaw = if (flipped) hi else lo
        val rightRaw = if (flipped) lo else hi
        val inEarSwap = flipped xor thisPodInCase
        val bit1 = (status and 0x02) != 0
        val bit3 = (status and 0x08) != 0

        val packet = ProximityPacket(
            modelId = modelId,
            colorCode = u(mfg[9]),
            leftPct = toPct(leftRaw),
            rightPct = toPct(rightRaw),
            casePct = toPct(caseRaw),
            leftCharging = (chargeFlags and (if (flipped) 0x02 else 0x01)) != 0,
            rightCharging = (chargeFlags and (if (flipped) 0x01 else 0x02)) != 0,
            caseCharging = (chargeFlags and 0x04) != 0,
            leftInEar = if (inEarSwap) bit3 else bit1,
            rightInEar = if (inEarSwap) bit1 else bit3,
            rssi = rssi,
            rawHex = toHex(mfg, 11)
        )
        if (MODEL_CATALOG[modelId]?.headset != true) return packet
        // 헤드폰형은 이 자리의 뜻을 확인하지 못했다. 좌우처럼 읽으면 틀린 값이 되므로 모두 비운다
        return packet.copy(
            leftPct = -1, rightPct = -1, casePct = -1,
            leftCharging = false, rightCharging = false, caseCharging = false,
            leftInEar = false, rightInEar = false
        )
    }

    /** 뚜껑: "OPEN" "CLOSED" "NOT_IN_CASE" "UNKNOWN". 07 19가 없으면 null */
    fun lidState(data: ByteArray): String? {
        val mfg = findPairing(data) ?: return null
        val status = u(mfg[5])
        return when {
            status and 0x54 == 0 -> "NOT_IN_CASE"
            // 케이스 밖 유닛이 보내는 뚜껑 값은 낡은 것일 수 있다
            status and 0x44 == 0 -> "UNKNOWN"
            u(mfg[8]) and 0x08 == 0 -> "OPEN"
            else -> "CLOSED"
        }
    }

    /** 60초 기록용 한 줄. "종류/길이"를 순서대로 적고, 07 19면 기종과 배터리를 붙인다. 내용 바이트는 남기지 않는다 */
    fun describe(mfg: ByteArray): String {
        if (mfg.isEmpty()) return "빈 데이터"
        val parts = ArrayList<String>()
        var i = 0
        while (i < mfg.size) {
            val type = String.format("%02X", u(mfg[i]))
            if (i + 1 >= mfg.size) {
                parts.add("$type(길이 없음)")
                break
            }
            val len = u(mfg[i + 1])
            val rest = mfg.size - i - 2
            if (len > rest) {
                parts.add("$type/$len(잘림: ${rest}바이트만 옴)")
                break
            }
            var part = "$type/$len"
            if (u(mfg[i]) == TYPE_PROXIMITY_PAIRING && len == PROXIMITY_PAIRING_LENGTH) {
                part += " " + describePairing(mfg.copyOfRange(i, i + 2 + len))
            } else if (u(mfg[i]) == TYPE_PROXIMITY_PAIRING && len == LOCKED_PAIRING_LENGTH) {
                part += " (암호로 잠김)"
            }
            parts.add(part)
            i += 2 + len
        }
        return parts.joinToString(" ")
    }

    private fun describePairing(one: ByteArray): String {
        if (u(one[2]) != PAIRING_MODE_PAIRED) return "(상태 신호 아님)"
        val p = parseProximityPairing(one, 0)
            ?: return "(해석 안 함: 기종 ${hex4((u(one[3]) shl 8) or u(one[4]))})"
        fun pct(v: Int) = if (v < 0) "모름" else "$v%"
        return "(${modelName(p.modelId)} 왼 ${pct(p.leftPct)} 오 ${pct(p.rightPct)} 케이스 ${pct(p.casePct)})"
    }


    data class TrackerConfig(
        val learnMinRssi: Int = -70,        // 배울 때는 가까운 것만
        val minRssi: Int = -85,             // 배운 뒤에는 귀·주머니에 가려 약해져도 받는다
        val learnHits: Int = 3,
        val learnWindowMs: Long = 6_000L,
        val jumpTolerancePct: Int = 20,
        val sysBatteryTolerancePct: Int = 20,
        val unknownHoldMs: Long = 60_000L,
        val staleMs: Long = 30_000L,
        val reacquireMs: Long = 20_000L,
        val earDebounceMs: Long = 400L,
        val swapLeftRight: Boolean = false
    )

    data class StableStatus(
        val valid: Boolean = false,
        val modelId: Int = 0,
        val modelName: String = "미감지",
        val leftPct: Int = -1,
        val rightPct: Int = -1,
        val casePct: Int = -1,
        val leftCharging: Boolean = false,
        val rightCharging: Boolean = false,
        val caseCharging: Boolean = false,
        val leftInEar: Boolean = false,
        val rightInEar: Boolean = false,
        val rssi: Int = -100,
        val lastSeenMs: Long = 0L,
        val stale: Boolean = false,
        // 배터리 값을 마지막으로 직접 받은 때. lastSeenMs보다 이르면 이전 값을 붙들고 있는 것이다
        val leftAtMs: Long = 0L,
        val rightAtMs: Long = 0L,
        val caseAtMs: Long = 0L,
        // false면 착용 여부를 아직 모른다 (leftInEar/rightInEar의 false와 구별)
        val leftEarKnown: Boolean = false,
        val rightEarKnown: Boolean = false
    )

    /**
     * 화면·알림이 쓰는 모양으로 바꾼다.
     * wallMs = 마지막 신호를 받은 벽시계 시각(System.currentTimeMillis). 붙들고 있는 값은 그만큼 앞선 시각이 된다.
     */
    fun StableStatus.toPods(wallMs: Long): Pods {
        if (!valid) return Pods()
        fun cell(pct: Int, charging: Boolean, atMs: Long): Cell {
            if (pct < 0) return Cell(charging = charging)
            val age = (lastSeenMs - atMs).coerceAtLeast(0L)
            return Cell(pct = pct, charging = charging, live = !stale && age == 0L, atMs = wallMs - age)
        }
        // 착용은 지금 순간의 일이라 낡으면 모름으로 돌린다
        val inL = if (!stale && leftEarKnown) leftInEar else null
        val inR = if (!stale && rightEarKnown) rightInEar else null
        return Pods(
            src = Src.BLE,
            model = modelName,
            left = cell(leftPct, leftCharging, leftAtMs),
            right = cell(rightPct, rightCharging, rightAtMs),
            case = cell(casePct, caseCharging, caseAtMs),
            single = if (MODEL_CATALOG[modelId]?.headset == true) Cell() else null,
            leftIn = inL,
            rightIn = inR,
            worn = if (inL != null && inR != null) listOf(inL, inR).count { it } else null
        )
    }

    /** 거절 사유 (진단 로그용) */
    enum class Verdict { ACCEPTED, HELD, LEARNING, LOCKED_NOW, WEAK_RSSI, OTHER_DEVICE, SYS_BATTERY_MISMATCH, JUMP_REJECTED }

    /** 착용 비트 하나. 같은 값이 잠깐 이어져야 바꾼다 */
    private class EarGate {
        var shown: Boolean? = null
            private set
        private var next: Boolean? = null
        private var sinceMs = 0L

        fun see(v: Boolean, nowMs: Long) {
            if (v == shown) {
                next = null
            } else if (v != next) {
                next = v
                sinceMs = nowMs
            }
        }

        fun settle(nowMs: Long, holdMs: Long) {
            val n = next ?: return
            if (nowMs - sinceMs >= holdMs) {
                shown = n
                next = null
            }
        }

        fun reset() {
            shown = null
            next = null
        }
    }

    /**
     * "내 에어팟" 추적기.
     * 1) 지문(기종+색상) 미확정이면 학습: 같은 지문이 learnWindowMs 안에 learnHits회 이상, 가장 강한 RSSI일 때 락온.
     *    폰이 아는 배터리와 좌우 모두 크게 다른 신호는 배우지 않는다
     * 2) 락온 후에는 지문이 다른 패킷을 모두 버림. 첫 신호부터 바로 반영
     * 3) 직전 확정값과 jumpTolerancePct 넘게 다르면 버림 (같은 기종 이웃 차단). reacquireMs 동안 계속 다르면 새 값 인정
     * 4) 착용 표시만 earDebounceMs 동안 같아야 바꿈 (좌우 유닛 교차 광고의 흔들림 제거)
     */
    class AirPodsTracker(var config: TrackerConfig = TrackerConfig(), initialLock: String? = null) {
        var lockedFingerprint: String? = initialLock
            private set
        var state: StableStatus = StableStatus()
            private set
        var lastVerdict: Verdict = Verdict.HELD
            private set

        private val learnHits = HashMap<String, MutableList<Pair<Long, Int>>>()
        private val leftEar = EarGate()
        private val rightEar = EarGate()
        private var rejectSinceMs = 0L

        fun setLock(fp: String?) {
            lockedFingerprint = fp
            learnHits.clear()
            clearState()
        }

        fun clearState() {
            leftEar.reset()
            rightEar.reset()
            rejectSinceMs = 0L
            state = StableStatus()
        }

        /** @return true = 화면/알림 갱신이 필요한 변화가 생김 */
        fun offer(raw: ProximityPacket, nowMs: Long, systemBatteryPct: Int?): Boolean {
            val p = if (config.swapLeftRight) raw.swapped() else raw
            val lock = lockedFingerprint
            if (p.rssi < (if (lock == null) config.learnMinRssi else config.minRssi)) {
                lastVerdict = Verdict.WEAK_RSSI
                return false
            }
            val fp = fingerprintOf(p.modelId, p.colorCode, true)
            if (lock == null) {
                // 배운 뒤에는 검사하지 않는다. 폰이 아는 값이 늦게 따라오기도 한다
                if (!passesSystemBattery(p, systemBatteryPct)) {
                    lastVerdict = Verdict.SYS_BATTERY_MISMATCH
                    return false
                }
                return learn(p, fp, nowMs)
            }
            if (fp != lock) {
                lastVerdict = Verdict.OTHER_DEVICE
                return false
            }
            val old = state.valid && (state.stale || nowMs - state.lastSeenMs > config.staleMs)
            if (state.valid && !old && !isConsistent(p)) {
                if (rejectSinceMs == 0L) rejectSinceMs = nowMs
                if (nowMs - rejectSinceMs < config.reacquireMs) {
                    lastVerdict = Verdict.JUMP_REJECTED
                    return false
                }
            }
            rejectSinceMs = 0L
            if (old) {
                leftEar.reset()
                rightEar.reset()
            }
            lastVerdict = Verdict.ACCEPTED
            return accept(p, nowMs)
        }

        /** 주기 호출: 착용 표시를 확정하고, 오래 수신이 없으면 stale 표시 */
        fun tick(nowMs: Long): Boolean {
            if (!state.valid || state.stale) return false
            val next = if (nowMs - state.lastSeenMs > config.staleMs) {
                state.copy(stale = true)
            } else {
                leftEar.settle(nowMs, config.earDebounceMs)
                rightEar.settle(nowMs, config.earDebounceMs)
                state.copy(
                    leftInEar = leftEar.shown == true,
                    rightInEar = rightEar.shown == true,
                    leftEarKnown = leftEar.shown != null,
                    rightEarKnown = rightEar.shown != null
                )
            }
            val changed = displayDiffers(state, next)
            state = next
            return changed
        }

        private fun learn(p: ProximityPacket, fp: String, nowMs: Long): Boolean {
            learnHits.getOrPut(fp) { mutableListOf() }.add(nowMs to p.rssi)
            for (list in learnHits.values) list.removeAll { nowMs - it.first > config.learnWindowMs }
            learnHits.entries.removeAll { it.value.isEmpty() }
            val hits = learnHits[fp]?.size ?: 0
            if (hits < config.learnHits) {
                lastVerdict = Verdict.LEARNING
                return false
            }
            val best = learnHits.maxByOrNull { e -> e.value.map { it.second }.average() }?.key
            if (best != fp) {
                lastVerdict = Verdict.LEARNING
                return false
            }
            lockedFingerprint = fp
            learnHits.clear()
            clearState()
            accept(p, nowMs)
            lastVerdict = Verdict.LOCKED_NOW
            return true
        }

        private fun accept(p: ProximityPacket, nowMs: Long): Boolean {
            leftEar.see(p.leftInEar, nowMs)
            rightEar.see(p.rightInEar, nowMs)
            leftEar.settle(nowMs, config.earDebounceMs)
            rightEar.settle(nowMs, config.earDebounceMs)
            val next = merge(p, nowMs)
            val changed = displayDiffers(state, next)
            state = next
            return changed
        }

        private fun merge(p: ProximityPacket, nowMs: Long): StableStatus {
            val old = state
            return StableStatus(
                valid = true,
                modelId = p.modelId,
                modelName = modelName(p.modelId),
                leftPct = holdValue(p.leftPct, old.leftPct, old.leftAtMs, nowMs),
                rightPct = holdValue(p.rightPct, old.rightPct, old.rightAtMs, nowMs),
                casePct = holdValue(p.casePct, old.casePct, old.caseAtMs, nowMs),
                leftCharging = p.leftCharging,
                rightCharging = p.rightCharging,
                caseCharging = p.caseCharging,
                leftInEar = leftEar.shown == true,
                rightInEar = rightEar.shown == true,
                rssi = p.rssi,
                lastSeenMs = nowMs,
                stale = false,
                leftAtMs = if (p.leftPct >= 0) nowMs else old.leftAtMs,
                rightAtMs = if (p.rightPct >= 0) nowMs else old.rightAtMs,
                caseAtMs = if (p.casePct >= 0) nowMs else old.caseAtMs,
                leftEarKnown = leftEar.shown != null,
                rightEarKnown = rightEar.shown != null
            )
        }

        private fun holdValue(newV: Int, oldV: Int, lastKnownMs: Long, nowMs: Long): Int = when {
            newV >= 0 -> newV
            oldV >= 0 && nowMs - lastKnownMs <= config.unknownHoldMs -> oldV
            else -> -1
        }

        private fun isConsistent(p: ProximityPacket): Boolean {
            fun ok(newV: Int, oldV: Int) = newV < 0 || oldV < 0 || abs(newV - oldV) <= config.jumpTolerancePct
            return ok(p.leftPct, state.leftPct) && ok(p.rightPct, state.rightPct) && ok(p.casePct, state.casePct)
        }

        // 아는 좌우 값이 모두 크게 다를 때만 남의 것으로 본다
        private fun passesSystemBattery(p: ProximityPacket, sys: Int?): Boolean {
            if (sys == null || sys !in 0..100) return true
            val pods = listOf(p.leftPct, p.rightPct).filter { it >= 0 }
            if (pods.isEmpty()) return true
            return pods.any { abs(it - sys) <= config.sysBatteryTolerancePct }
        }

        private fun displayDiffers(a: StableStatus, b: StableStatus): Boolean =
            a.valid != b.valid || a.stale != b.stale || a.modelId != b.modelId ||
                a.leftPct != b.leftPct || a.rightPct != b.rightPct || a.casePct != b.casePct ||
                a.leftCharging != b.leftCharging || a.rightCharging != b.rightCharging ||
                a.caseCharging != b.caseCharging || a.leftInEar != b.leftInEar || a.rightInEar != b.rightInEar ||
                a.leftEarKnown != b.leftEarKnown || a.rightEarKnown != b.rightEarKnown ||
                (a.leftAtMs < a.lastSeenMs) != (b.leftAtMs < b.lastSeenMs) ||
                (a.rightAtMs < a.lastSeenMs) != (b.rightAtMs < b.lastSeenMs) ||
                (a.caseAtMs < a.lastSeenMs) != (b.caseAtMs < b.lastSeenMs)
    }

    fun clickPrefKey(count: Int): String = when (count) {
        1 -> "single_press_action"
        2 -> "double_press_action"
        else -> "triple_press_action"
    }

    /** 통화 중에는 AI 호출을 막는다 (통화 버튼은 HFP가 따로 처리하므로 미디어 동작만 허용) */
    fun resolveAction(count: Int, prefs: Map<String, String>, callActive: Boolean): String {
        val action = prefs[clickPrefKey(count)] ?: DEFAULT_CLICK_ACTIONS[count] ?: ACT_PLAY_PAUSE
        if (callActive && action == ACT_AI_ASSIST) return ACT_NONE
        return action
    }
}
