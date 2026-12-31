package com.bctool.airpods

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView

/**
 * AI를 여는 얇은 화면. 두 번 누르기 등은 서비스가, 길게 누르기는 안드로이드가 이 화면을 띄운다.
 * 이 화면이 앞에 있어야 화면이 꺼진 상태에서도 AI를 열 수 있다.
 *
 * 순서: 잠겨 있으면 잠금 해제를 요청한다 → 에어팟 마이크 길을 연다 → AI를 부른다 →
 * AI가 듣기 시작하거나 화면을 가져가면 닫는다. 안 가져가면 다음 방법으로 넘어간다.
 */
class AssistRouterActivity : Activity() {

    companion object {
        private const val LONG = "길게 누르기"
        private const val TEST = "시험"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_METHOD = "method"
        private const val TAKEN_MS = 4_000L         // 꺼져 있던 앱이 뜨는 데 노트10에서 2초 가까이 걸렸다
        private const val STAY_MS = 700L            // 잠깐 거쳐 가는 화면에 속지 않게 이만큼 가려져 있어야 인정한다
        private const val ASK_UNLOCK_MS = 700L      // 화면이 켜지고 이 화면이 보인 뒤라야 요청이 취소되지 않는다
        private const val GIVE_UP_MS = 15_000L      // 주머니 속에서 눌린 것이면 닫는다
        private const val MIC_WAIT_MS = 3_000L
        private const val SERVICE_WAIT_TRIES = 10

        /** 서비스가 띄웠는데 화면이 열리지 않은 것을 알아내는 데 쓴다 */
        @Volatile
        var openedAt = 0L
            private set

        /** AI를 지금 한 번 불러 본다. method가 null이면 저장된 방법 */
        fun test(ctx: Context, method: String?) = start(ctx, TEST, method)

        fun start(ctx: Context, source: String, method: String? = null) {
            ctx.startActivity(
                Intent(ctx, AssistRouterActivity::class.java)
                    .putExtra(EXTRA_SOURCE, source).putExtra(EXTRA_METHOD, method)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            )
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var text: TextView
    private lateinit var keyguard: KeyguardManager
    private lateinit var power: PowerManager

    private var source = TEST
    private var fromHeadset = false
    private var starting = false    // 꺼져 있던 서비스를 방금 켰음
    private var appPackage = ""
    private var steps = emptyList<String>()
    private var index = 0
    private var serial = 0          // 몇 번째 부르기인지. 앞서 부른 것이 늦게 끝나도 끼어들지 못하게 한다
    private var front = false
    private var hadFocus = false
    private var coveredAt = 0L
    private var tone: ToneGenerator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        keyguard = getSystemService(KeyguardManager::class.java)
        power = getSystemService(PowerManager::class.java)
        text = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, p / 2)
            background = GradientDrawable().apply { setColor(0xE6202124.toInt()); cornerRadius = p.toFloat() }
        }
        setContentView(FrameLayout(this).apply {
            addView(text, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        })
        begin(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        begin(intent)
    }

    private fun begin(i: Intent) {
        openedAt = SystemClock.elapsedRealtime()
        handler.removeCallbacksAndMessages(null)
        serial++
        index = 0
        fromHeadset = i.action == Intent.ACTION_VOICE_COMMAND
        source = if (fromHeadset) LONG else i.getStringExtra(EXTRA_SOURCE) ?: TEST
        val prefs = Prefs.of(this)
        appPackage = prefs.getString(Prefs.AI_PACKAGE, null) ?: AiLauncher.GEMINI_APP
        val method = AiLauncher.valid(i.getStringExtra(EXTRA_METHOD) ?: prefs.getString(Prefs.AI_METHOD, null))
        steps = AiLauncher.order(method).filter { AiLauncher.available(this, it, appPackage) }
        if (steps.isEmpty()) {
            fail("열 수 있는 AI 앱이 없음")
            return
        }
        // 이어폰이 없으면 서비스가 할 일이 없다. 켜지 않고 폰 마이크로 바로 부른다
        starting = AirPodsService.instance == null && PodsFinder.anyHeadset(this) && Cmd.send(this)
        // 길게 누르기는 잠금이 풀리기를 기다리는 동안에도 에어팟에 응답해야 실패로 끝나지 않는다
        if (fromHeadset) AirPodsService.instance?.mic?.open(answer = true) {}
        if (keyguard.isKeyguardLocked) askUnlock() else openMic(SERVICE_WAIT_TRIES)
    }

    // ---------------- 잠금 ----------------

    private fun askUnlock() {
        text.text = "잠금을 풀면 AI가 열립니다"
        // 비밀번호가 없거나 믿는 장소면 바로 풀리므로 소리를 내지 않는다
        if (keyguard.isDeviceLocked) cue()
        handler.postDelayed({
            // 그 사이 얼굴이나 지문으로 풀렸으면 요청할 것이 없다. 요청하면 시스템이 오류로 답한다
            if (!keyguard.isKeyguardLocked) unlocked()
            else keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = unlocked()
                override fun onDismissCancelled() = fail("잠금을 풀지 않아 열지 못함")
                override fun onDismissError() = if (keyguard.isKeyguardLocked) fail("잠금 해제를 요청하지 못함") else unlocked()
            })
        }, ASK_UNLOCK_MS)
        handler.postDelayed({ fail("잠금이 풀리지 않아 열지 못함") }, GIVE_UP_MS)
    }

    private fun unlocked() {
        handler.removeCallbacksAndMessages(null)
        openMic(SERVICE_WAIT_TRIES)
    }

    /** 폰이 주머니에 있어도 알 수 있게 에어팟으로 짧게 울린다 */
    private fun cue() {
        try {
            tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70).also { it.startTone(ToneGenerator.TONE_PROP_BEEP2, 300) }
        } catch (e: RuntimeException) {
            Hub.log("AI", "안내음을 내지 못함: ${e.message}")
        }
    }

    // ---------------- 부르기 ----------------

    /** 앱이 막 살아난 참이면 서비스가 블루투스를 붙잡을 때까지 잠깐 기다린다 */
    private fun openMic(tries: Int) {
        text.text = "AI를 부르는 중"
        val service = AirPodsService.instance
        if ((if (service == null) starting else !service.ready) && tries > 0 && Access.bluetooth(this)) {
            handler.postDelayed({ openMic(tries - 1) }, 100)
            return
        }
        if (service == null) {
            Hub.update { it.copy(lastMic = "${Hub.clock()} 에어팟이 연결되지 않아 폰 마이크를 씀") }
            launch()
            return
        }
        var once = false
        val mine = serial
        val go = Runnable {
            if (!once && !isFinishing && mine == serial) {
                once = true
                if (service.inCall()) finish() else launch()
            }
        }
        handler.postDelayed(go, MIC_WAIT_MS)
        service.mic.open(answer = fromHeadset) { go.run() }
    }

    private fun launch() {
        val step = steps.getOrNull(index) ?: run {
            fail("AI가 화면에 뜨지 않음")
            return
        }
        AirPodsService.instance?.mic?.mark()
        val error = AiLauncher.launch(this, step, appPackage)
        if (error != null) {
            Hub.log("AI", "${AiLauncher.nameOf(step)} 실행 실패: $error")
            index++
            launch()
            return
        }
        coveredAt = 0L
        watch(step, SystemClock.elapsedRealtime() + TAKEN_MS)
    }

    /** AI가 듣기 시작했거나 화면을 가져갔는지 짧은 간격으로 본다 */
    private fun watch(step: String, until: Long) {
        val now = SystemClock.elapsedRealtime()
        // 꺼진 화면을 켜는 것은 이 화면이다. 켜지기 전에 닫으면 AI가 꺼진 화면 뒤에 숨는다
        val lit = power.isInteractive
        val hidden = lit && (!front || (hadFocus && !hasWindowFocus()))
        coveredAt = if (!hidden) 0L else if (coveredAt == 0L) now else coveredAt
        val heard = AirPodsService.instance?.mic?.heard == true
        when {
            (heard && (lit || now >= until)) || (hidden && now - coveredAt >= STAY_MS) -> {
                report("$source → 열림 (${AiLauncher.nameOf(step)})")
                finish()
            }
            now < until || hidden -> handler.postDelayed({ watch(step, until) }, 100)
            else -> {
                Hub.log("AI", "${AiLauncher.nameOf(step)}: 화면에 아무것도 뜨지 않음")
                index++
                launch()
            }
        }
    }

    private fun fail(why: String) {
        if (isFinishing) return
        report("$source → $why")
        AirPodsService.instance?.run {
            mic.stop("AI를 부르지 못함")
            notifyProblem("AI를 부르지 못함: $why")
        }
        finish()
    }

    private fun report(s: String) {
        Hub.log("AI", s)
        Hub.update { it.copy(lastAi = "${Hub.clock()} $s") }
    }

    // ---------------- 화면 상태 ----------------

    override fun onResume() {
        super.onResume()
        front = true
    }

    override fun onPause() {
        front = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hadFocus = true
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // 울리는 중에 닫으면 소리가 잘린다
        tone?.let { t -> Handler(Looper.getMainLooper()).postDelayed({ t.release() }, 500) }
        super.onDestroy()
    }
}
