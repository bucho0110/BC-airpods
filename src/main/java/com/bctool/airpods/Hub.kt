package com.bctool.airpods

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 값을 어디서 얻었는지. 앞에 있을수록 믿을 만하다 */
enum class Src(val label: String) {
    AAP("에어팟에서 직접 받음"),
    BLE("근처 신호(추정)"),
    SAVED("마지막으로 받은 값"),
    NONE("받은 값 없음")
}

/** 왼쪽·오른쪽·케이스 가운데 하나. pct가 음수면 모름, live=false면 지금 값이 아니라 마지막 값 */
data class Cell(
    val pct: Int = -1,
    val charging: Boolean = false,
    val live: Boolean = false,
    val atMs: Long = 0L                 // System.currentTimeMillis()
)

/** 화면·알림·귀 감지가 함께 쓰는 에어팟 상태. null은 "모름"이다 */
data class Pods(
    val src: Src = Src.NONE,
    val model: String = "",
    val left: Cell = Cell(),
    val right: Cell = Cell(),
    val case: Cell = Cell(),
    val single: Cell? = null,           // 헤드폰형(맥스)일 때만
    val leftIn: Boolean? = null,
    val rightIn: Boolean? = null,
    val worn: Int? = null               // 낀 개수. 좌우를 아직 몰라도 알 수 있다
)

/** 소음 모드. 값은 에어팟이 쓰는 번호 그대로: 1 끔, 2 소음 차단, 3 주변음, 4 적응형 */
data class Anc(
    val allowed: List<Int> = emptyList(),   // 비어 있으면 바꿀 수 없음
    val mode: Int? = null,
    val busy: Boolean = false,
    val note: String = ""
)

/** 화면이 보여 줄 것 전부 */
data class UiState(
    val running: Boolean = false,
    val device: String? = null,         // 연결된 내 에어팟 이름
    val deviceNote: String = "",        // 연결이 없거나 에어팟이 아닌 기기만 있을 때의 설명
    val pods: Pods = Pods(),
    val podsNote: String = "",          // 배터리 값에 붙일 설명
    val anc: Anc = Anc(),
    val aapReady: Boolean = false,
    val aapNote: String = "",           // 전용 채널 상태 한 문장
    val claimable: Boolean = false,     // 누름 가져오기를 쓸 수 있는 기종인지
    val button: String = "",            // 버튼을 잡고 있는지, 아니면 왜 아닌지
    val lastPress: String = "-",
    val lastAi: String = "-",
    val lastMic: String = "-",
    val capture: Int = 0                // 60초 기록이 남은 초. 0이면 기록 중이 아님
)

/** 서비스가 쓰고 화면이 읽는 하나뿐인 상태판. update와 listen은 메인 스레드에서 부른다 */
object Hub {
    private const val LOG_MAX = 220
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<(UiState) -> Unit>()
    private val lines = ArrayDeque<String>()

    @Volatile
    var ui: UiState = UiState()
        private set

    /** 60초 기록의 결과. 없으면 빈 글 */
    @Volatile
    var captureText: String = ""

    fun update(f: (UiState) -> UiState) {
        val next = f(ui)
        if (next == ui) return
        ui = next
        for (l in listeners.toList()) l(next)
    }

    fun listen(l: (UiState) -> Unit) {
        listeners.add(l)
        l(ui)
    }

    fun unlisten(l: (UiState) -> Unit) {
        listeners.remove(l)
    }

    /** 화면이 열려 있는지 */
    val watched: Boolean get() = listeners.isNotEmpty()

    fun clock(): String = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())

    /** 진단 화면에 남길 한 줄. 주소·일련번호·키와 기기 이름은 넣지 않는다. 어느 스레드에서 불러도 된다 */
    fun log(tag: String, msg: String) {
        Log.i("AirPodsCtl", "$tag: $msg")
        synchronized(lines) {
            lines.addFirst("${clock()} $tag: $msg")
            while (lines.size > LOG_MAX) lines.removeLast()
        }
    }

    fun logText(max: Int = LOG_MAX): String = synchronized(lines) { lines.take(max).joinToString("\n") }

    fun post(delayMs: Long = 0L, r: Runnable) {
        main.postDelayed(r, delayMs)
    }

    /** 주소는 끝 두 자리만 남긴다 */
    fun mask(address: String?): String = if (address == null) "?" else "…" + address.takeLast(5)

    /** "진단 복사"로 내보낼 글 전체. 기기 이름에는 사람 이름이 들어가는 일이 많아 뺀다 */
    fun diag(ctx: Context): String {
        val u = ui
        val p = Prefs.of(ctx)
        fun c(x: Cell) = (if (x.pct < 0) "모름" else "${x.pct}%") + (if (x.charging) " 충전" else "") + (if (x.live) "" else " (지금 값 아님)")
        return buildString {
            appendLine("AirPods Universal Ctrl - BC v${version(ctx)} / ${Build.MODEL} / 안드로이드 ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("설정: 근처기기=${Access.bluetooth(ctx)} 알림표시=${Access.notifications(ctx)} 알림접근=${Access.listener(ctx)} 위에표시=${Access.overlay(ctx)} 접근성=${Access.accessibility()} 배터리예외=${Access.battery(ctx)} 길게누르기=${LongPress.isOn(ctx)}")
            appendLine("선택: 1회=${p.getString(Prefs.PRESS1, "")} 2회=${p.getString(Prefs.PRESS2, "")} 3회=${p.getString(Prefs.PRESS3, "")} AI=${p.getString(Prefs.AI_METHOD, "")} 에어팟마이크=${p.getBoolean(Prefs.AI_MIC, true)} 귀감지=${p.getBoolean(Prefs.EAR, true)} 전용채널=${p.getBoolean(Prefs.AAP, true)} 누름가져오기=${p.getBoolean(Prefs.CLAIM, false)}")
            appendLine("서비스=${u.running} 기기=${if (u.device == null) "없음" else "연결됨"} ${u.deviceNote.replace(Regex("""\(.*\)"""), "(이름 가림)")}")
            appendLine("배터리: ${u.pods.src.label} ${u.pods.model} 왼쪽 ${c(u.pods.left)} / 오른쪽 ${c(u.pods.right)} / 케이스 ${c(u.pods.case)} / 착용 왼쪽=${u.pods.leftIn} 오른쪽=${u.pods.rightIn} 개수=${u.pods.worn}")
            appendLine("전용 채널: ${u.aapNote} / 소음 모드 ${u.anc.mode} 가능 ${u.anc.allowed}")
            appendLine("버튼: ${u.button} / 최근 누름 ${u.lastPress}")
            appendLine("AI: ${u.lastAi} / 마이크: ${u.lastMic}")
            appendLine(PodsWidget.diag(ctx))
            AirPodsService.instance?.let { appendLine("---- 전용 채널 ----\n${it.channelDiag()}") }
            if (captureText.isNotEmpty()) appendLine("---- 60초 기록 ----\n$captureText")
            appendLine("---- 최근 기록 (위가 최신) ----")
            append(logText())
        }
    }

    fun version(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}

/** 화면 → 서비스 명령 */
object Cmd {
    const val ANC = "com.bctool.airpods.ANC"                // value = 1..4
    const val CAPTURE = "com.bctool.airpods.CAPTURE"        // 60초 기록 시작
    const val GRAB = "com.bctool.airpods.GRAB"              // 버튼 다시 잡기
    const val RELEARN = "com.bctool.airpods.RELEARN"        // 근처 신호 다시 학습
    const val AAP_RETRY = "com.bctool.airpods.AAP_RETRY"    // 전용 채널 다시 연결
    const val KEY = "com.bctool.airpods.KEY"                // 시스템이 보낸 버튼 신호. value = 키 번호
    const val EXTRA = "value"
    const val FRONT = "front"                               // 알림을 바로 달아야 하는 방식으로 켬

    /** 근처 기기 권한이 없으면 false. 서비스가 없으면 켜면서 전달한다 */
    fun send(ctx: Context, action: String? = null, value: Int = 0): Boolean {
        if (!Access.bluetooth(ctx)) return false
        val i = Intent(ctx, AirPodsService::class.java).setAction(action).putExtra(EXTRA, value)
        if (ctx is Activity) {
            // 화면이 떠 있는 동안에는 알림 없이 켤 수 있다
            try {
                ctx.startService(i)
                return true
            } catch (e: IllegalStateException) {
                Hub.log("서비스", "화면이 아직 앞에 있지 않아 알림을 달고 켬")
            }
        }
        return try {
            ctx.startForegroundService(i.putExtra(FRONT, true))
            true
        } catch (e: Exception) {
            Hub.log("서비스", "시작하지 못함: ${e.javaClass.simpleName} ${e.message}")
            false
        }
    }
}
