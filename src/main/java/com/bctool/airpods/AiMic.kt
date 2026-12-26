package com.bctool.airpods

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * AI가 듣는 동안만 에어팟 마이크 길을 열어 둔다. 녹음은 AI 앱이 하고, 이 앱은 소리를 듣거나 저장하지 않는다.
 *
 * 실물 에어팟 프로와 노트10에서 확인한 순서: 길을 먼저 열고(약 0.4초) AI를 부르면 처음부터 에어팟 마이크로 녹음된다.
 * 동시에 열면 앞부분이 폰 마이크로 들어가거나 AI의 녹음이 끊겼다.
 */
@SuppressLint("MissingPermission")
class AiMic(private val ctx: Context, private val cb: Callback) {

    interface Callback {
        /** 통화용으로 연결된 내 에어팟. 없으면 null */
        fun headset(): Pair<BluetoothHeadset, BluetoothDevice>?

        /** 화면에 보일 결과 한 문장 */
        fun onMic(text: String)

        /** 길을 닫음 */
        fun onClosed()
    }

    private enum class Way { NONE, ROUTE, HEADSET }

    private val handler = Handler(Looper.getMainLooper())
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val prefs = Prefs.of(ctx)
    private val watch = ListenWatch()

    private var way = Way.NONE
    private var link: Pair<BluetoothHeadset, BluetoothDevice>? = null
    private var ignore = emptySet<Int>()
    private var quietTrack: AudioTrack? = null
    private var firstMs = 0L        // 이번 부르기가 시작된 때
    private var openingMs = 0L      // 지금 길을 열기 시작한 때
    private var changing = false    // 공개된 길을 닫고 다른 방법으로 다시 여는 중
    private var followUntil = 0L
    private var heardFrom = ""
    private var aiSource = -1
    private var announced = false   // 두 곳이 같은 길을 기다려도 기록은 한 번만 남긴다

    val isOpen: Boolean get() = way != Way.NONE

    private var beforeCall = emptySet<Int>()

    /** AI를 부르기 직전에 부른다. 앞서 부른 AI가 아직 듣고 있을 수 있어, 지금 있는 녹음은 heard에서 뺀다 */
    fun mark() {
        beforeCall = sessions()
    }

    /** mark 뒤에 AI가 새로 듣기 시작했는지 */
    val heard: Boolean get() = audio.activeRecordingConfigurations.any { it.clientAudioSessionId !in beforeCall && it.clientAudioSource != HOTWORD }

    private fun sessions(): Set<Int> = audio.activeRecordingConfigurations.map { it.clientAudioSessionId }.toSet()

    /**
     * 길을 열고, 준비되거나 더 기다릴 수 없으면 ready를 부른다. 그 사이 통화가 오면 부르지 않는다.
     * answer = 길게 누르기. 5초 안에 통화용 연결로 응답해야 에어팟에 실패로 돌아가지 않는다.
     */
    fun open(answer: Boolean, ready: () -> Unit) {
        if (isOpen) {
            // 버튼을 누른 순간 이미 열기 시작했거나, 듣는 중에 또 부른 것이다. 같은 길을 쓴다
            watch.start(SystemClock.elapsedRealtime())
            waitReady(ready)
            return
        }
        handler.removeCallbacksAndMessages(null)
        firstMs = SystemClock.elapsedRealtime()
        followUntil = 0L
        heardFrom = ""
        ignore = sessions()
        watch.start(firstMs)
        val l = cb.headset()
        val wanted = prefs.getBoolean(Prefs.AI_MIC, true)
        when {
            l == null -> cb.onMic("에어팟의 통화용 연결이 없어 폰 마이크를 씀")
            audio.mode != AudioManager.MODE_NORMAL -> cb.onMic("다른 앱이 통화 중이라 마이크를 바꾸지 않음")
            !wanted -> {
                if (answer) {
                    // 마이크는 안 쓰더라도 응답은 해야 에어팟이 실패음을 내지 않는다
                    l.first.startVoiceRecognition(l.second)
                    handler.postDelayed({ l.first.stopVoiceRecognition(l.second) }, ANSWER_ONLY_MS)
                }
                cb.onMic("폰 마이크를 씀 (설정에서 끔)")
            }
            !openWay(l, answer) -> cb.onMic("에어팟 마이크를 열지 못해 폰 마이크를 씀")
            else -> {
                waitReady(ready)
                return
            }
        }
        look.run()
        ready()
    }

    private fun openWay(l: Pair<BluetoothHeadset, BluetoothDevice>, answer: Boolean): Boolean {
        link = l
        announced = false
        openingMs = SystemClock.elapsedRealtime()
        if (!answer && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // 워치도 통화용 기기로 잡힐 수 있으므로 내 에어팟의 주소를 고른다
            val mics = audio.availableCommunicationDevices.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            val mine = mics.firstOrNull { it.address.equals(l.second.address, true) } ?: mics.singleOrNull()
            if (mine != null && route(mine)) {
                way = Way.ROUTE
                // 우리 앱이 소리를 내지 않으면 최근 안드로이드는 6초 뒤 이 길을 거둬 간다.
                // 길이 열리기 전에 틀면 음악 쪽을 깨우느라 2초 넘게 늦어져 나중에 튼다
                handler.postDelayed({ if (way == Way.ROUTE && quietTrack == null) quietTrack = quietVoice() }, QUIET_START_MS)
                return true
            }
        }
        return openHeadset(l)
    }

    private fun openHeadset(l: Pair<BluetoothHeadset, BluetoothDevice>): Boolean {
        // 이 길은 앱이 죽어도 시스템이 닫아 주지 않을 수 있다. 다시 켜질 때 닫도록 표시를 남긴다
        prefs.edit().putBoolean(Prefs.MIC_LEFT_OPEN, true).apply()
        if (l.first.startVoiceRecognition(l.second)) {
            way = Way.HEADSET
            return true
        }
        prefs.edit().remove(Prefs.MIC_LEFT_OPEN).apply()
        letGo()
        return false
    }

    private fun letGo() {
        way = Way.NONE
        changing = false
        quietTrack?.release()
        quietTrack = null
        link = null
    }

    /** 이 폰에서는 공개된 길이 안 열린다. 통화용 연결을 직접 여는 길로 한 번 더 해 본다 */
    private fun changeWay(l: Pair<BluetoothHeadset, BluetoothDevice>) {
        changing = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.clearCommunicationDevice()
        // 앞의 연결이 정리되기 전에 열면 시스템이 거절한다
        handler.postDelayed({
            if (changing) {
                changing = false
                openingMs = SystemClock.elapsedRealtime()
                openHeadset(l)
            }
        }, CHANGE_MS)
    }

    @TargetApi(Build.VERSION_CODES.S)
    private fun route(mic: AudioDeviceInfo): Boolean = try {
        audio.setCommunicationDevice(mic)
    } catch (e: IllegalArgumentException) {
        Hub.log("마이크", "그 사이 연결이 끊김: ${e.message}")
        false
    }

    private fun waitReady(ready: () -> Unit) {
        val poll = object : Runnable {
            override fun run() {
                val l = link
                val waited = SystemClock.elapsedRealtime() - openingMs
                val linked = !changing && l != null && l.first.isAudioConnected(l.second)
                val late = waited >= READY_LIMIT_MS
                when {
                    l != null && isOpen && !linked && (changing || !late) -> handler.postDelayed(this, 50)
                    l != null && way == Way.ROUTE && !linked -> {
                        Hub.log("마이크", "길이 ${waited}ms 안에 안 열려 다른 방법으로 엶")
                        changeWay(l)
                        handler.postDelayed(this, 50)
                    }
                    else -> {
                        if (!announced) Hub.log("마이크", if (linked) "길 준비됨 (${waited}ms)" else "길이 안 열림. 그대로 진행")
                        announced = true
                        look.run()
                        ready()
                    }
                }
            }
        }
        poll.run()
    }

    // ---------------- 듣는 동안 지켜보기 ----------------

    // 부르기 전부터 있던 녹음과 "헤이 구글" 대기는 AI가 듣는 것이 아니다
    private fun recording(): AudioRecordingConfiguration? = audio.activeRecordingConfigurations.firstOrNull {
        it.clientAudioSessionId !in ignore && it.clientAudioSource != HOTWORD && (followUntil == 0L || it.clientAudioSource == aiSource)
    }

    private fun isPods(d: AudioDeviceInfo?) = d != null && (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || d.type == TYPE_BLE_HEADSET)

    /** 마이크가 도중에 바뀌는 것은 시스템이 알려 주지 않는다. 짧은 간격으로 직접 본다 */
    private val look: Runnable = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            val now = SystemClock.elapsedRealtime()
            val rec = recording()
            if (followUntil > 0L) {
                follow(rec, now)
                return
            }
            if (rec != null) note(rec)
            if (isOpen && audio.mode != AudioManager.MODE_NORMAL) {
                finish("AI가 통화 방식으로 바꿔 마이크를 맡김", again = false)
                return
            }
            when (watch.step(rec != null, now)) {
                ListenWatch.End.NOT_YET -> handler.postDelayed(this, LOOK_MS)
                ListenWatch.End.NEVER_STARTED -> {
                    cb.onMic("AI가 듣기를 시작하지 않음")
                    finish("듣기 없음", again = false)
                }
                ListenWatch.End.FINISHED -> finish("듣기 끝", again = true)
                ListenWatch.End.TOO_LONG -> finish("30분이 지나 닫음", again = false)
            }
        }
    }

    private fun note(rec: AudioRecordingConfiguration) {
        aiSource = rec.clientAudioSource
        val text = if (isPods(rec.audioDevice)) "에어팟 마이크로 들음" else "폰 마이크로 들음"
        if (text == heardFrom) return
        cb.onMic(if (heardFrom.isEmpty()) text else "$text (처음엔 $heardFrom)")
        heardFrom = text
    }

    private fun finish(why: String, again: Boolean) {
        val had = isOpen
        shut(why)
        // AI가 대답한 뒤 이어서 물을 수 있다. 잠시 더 지켜보다가 다시 듣기 시작하면 길도 다시 연다
        if (had && again && SystemClock.elapsedRealtime() - firstMs < ListenWatch.MAX_MS) {
            followUntil = SystemClock.elapsedRealtime() + FOLLOW_MS
            handler.postDelayed(look, LOOK_MS)
        }
    }

    private fun follow(rec: AudioRecordingConfiguration?, now: Long) {
        val l = cb.headset()
        when {
            now >= followUntil || l == null || audio.mode != AudioManager.MODE_NORMAL -> followUntil = 0L
            rec == null || isPods(rec.audioDevice) -> handler.postDelayed(look, LOOK_MS)
            else -> {
                followUntil = 0L
                watch.start(now)
                if (openWay(l, answer = false)) {
                    Hub.log("마이크", "AI가 이어서 듣기 시작함. 길을 다시 엶")
                    handler.postDelayed(look, LOOK_MS)
                }
            }
        }
    }

    /** 통화가 오거나, 연결이 끊기거나, 서비스가 끝날 때 */
    fun stop(why: String) {
        followUntil = 0L
        shut(why)
        handler.removeCallbacksAndMessages(null)
    }

    private fun shut(why: String) {
        if (!isOpen) return
        val was = way
        way = Way.NONE
        changing = false
        // 순서가 바뀌면 시스템이 길을 다시 연다
        if (was == Way.ROUTE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.clearCommunicationDevice()
        if (was == Way.HEADSET) {
            link?.let { it.first.stopVoiceRecognition(it.second) }
            prefs.edit().remove(Prefs.MIC_LEFT_OPEN).apply()
        }
        letGo()
        Hub.log("마이크", "길을 닫음: $why")
        cb.onClosed()
    }

    /** 앱이 길을 연 채 죽었다면 닫는다. 통화용 연결이 잡힌 뒤에 부른다 */
    fun recover() {
        if (isOpen || !prefs.getBoolean(Prefs.MIC_LEFT_OPEN, false)) return
        val l = cb.headset() ?: return
        prefs.edit().remove(Prefs.MIC_LEFT_OPEN).apply()
        Hub.log("마이크", "지난번에 열린 채 남은 길을 닫음: ${l.first.stopVoiceRecognition(l.second)}")
    }

    private fun quietVoice(): AudioTrack? = try {
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build())
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(3_200 * 2)
            .build().apply {
                write(ShortArray(3_200), 0, 3_200)
                setLoopPoints(0, 3_200, -1)
                play()
            }
    } catch (e: Exception) {
        Hub.log("마이크", "길 유지용 무음을 내지 못함: ${e.message}")
        null
    }

    private companion object {
        const val READY_LIMIT_MS = 1_500L     // 음악이 나오던 중이면 0.7초 넘게 걸리기도 한다
        const val CHANGE_MS = 300L
        const val QUIET_START_MS = 600L
        const val LOOK_MS = 200L
        const val ANSWER_ONLY_MS = 300L
        const val FOLLOW_MS = 25_000L
        const val HOTWORD = 1999                // "헤이 구글" 대기용 녹음
        const val TYPE_BLE_HEADSET = 26         // AudioDeviceInfo.TYPE_BLE_HEADSET (31부터)
    }
}
