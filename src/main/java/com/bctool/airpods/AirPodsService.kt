package com.bctool.airpods

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import com.bctool.airpods.AirPodsPacketCore.toPods

/**
 * 에어팟이 연결된 동안 켜져 있는 서비스. 부품들을 이어 주기만 한다.
 * 연결이 없으면 알림을 지우고 스스로 꺼진다. 다시 연결되면 RestartReceiver가 켠다.
 * 어느 에어팟인지(PodsFinder) → 배터리·착용(AapClient, 안 되면 BleWatch) → 버튼(MediaKeyRelay) → AI(AssistRouterActivity, AiMic)
 * 상태는 Hub 한곳에 모으고 화면과 알림은 그것만 읽는다.
 */
class AirPodsService : Service() {

    companion object {
        private const val CHANNEL = "airpods_universal_ctrl_channel"
        private const val PROBLEM_CHANNEL = "airpods_problem"
        private const val NOTE_ID = 1001
        private const val PROBLEM_ID = 1002
        private const val DOUBLE_CLAIM = 0x02
        private const val CAPTURE_SEC = 60
        private const val TICK_MS = 10_000L
        private const val TICK_WATCHED_MS = 500L
        private const val KEY_WAIT_TRIES = 15           // 0.1초씩
        private const val AFTER_CALL_MS = 1_000L
        private const val SCAN_PATIENCE_MS = 5 * 60_000L
        private const val PROBE_MS = 3_000L             // 연결 상태를 읽을 때까지 기다리는 한도
        private const val LINGER_MS = 20_000L           // 연결이 끊긴 뒤 알림 없이 남아 있는 시간. 곧 다시 붙는 일이 많다

        @Volatile
        var instance: AirPodsService? = null
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var audio: AudioManager
    private lateinit var relay: MediaKeyRelay
    private lateinit var finder: PodsFinder
    private lateinit var ble: BleWatch
    private lateinit var aap: AapClient
    lateinit var mic: AiMic
        private set

    private var started = false
    private val tracker = AirPodsPacketCore.AirPodsTracker()
    private val ear = EarPause()
    private val gate = PressGate()
    private var pods: PodsFinder.Found? = null
    private var saved: Pods? = null
    private var shot = AapSnapshot()
    private var bleWallMs = 0L
    private var scanUntil = 0L
    private var calling = false
    private var ourPlayMs = 0L
    private var lastNote = ""
    private var noteMs = 0L

    /** 알림. NONE = 없음, PROBE = 켜지자마자 의무로 단 것(12부터는 10초 안에 떼면 보이지 않음), SHOWN = 에어팟이 연결돼 보이는 것 */
    private enum class Note { NONE, PROBE, SHOWN }

    private var noteState = Note.NONE
    private var probeUntil = 0L
    private var leaving = false
    private var lastStartId = 0
    private var frontError = ""

    /** 블루투스 상태를 읽을 준비까지 끝남 */
    val ready: Boolean get() = started && finder.ready

    // ---------------- 켜고 끄기 ----------------

    override fun onCreate() {
        super.onCreate()
        Prefs.prepare(this)
        prefs = Prefs.of(this)
        audio = getSystemService(AudioManager::class.java)
        makeChannels()
        started = true
        instance = this
        relay = MediaKeyRelay(this, relayCallback)
        mic = AiMic(this, micCallback)
        finder = PodsFinder(this) { why -> onLink(why) }
        ble = BleWatch(this) { mfg, rssi -> onSignal(mfg, rssi) }
        aap = AapClient(this, handler, aapCallback)
        applySwap()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        registerReceiver(screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) modeListener = AudioManager.OnModeChangedListener { onAudioMode() }
            .also { audio.addOnModeChangedListener(mainExecutor, it) }
        finder.start()
        Hub.update { it.copy(running = true) }
        refresh("서비스 시작")
        tick.run()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!started) return START_NOT_STICKY
        lastStartId = startId
        // 알림을 달기로 하고 켠 것이면 연결을 확인하기 전이라도 먼저 달아야 한다. 안 달면 시스템이 앱을 죽인다
        if (intent?.getBooleanExtra(Cmd.FRONT, false) == true && noteState == Note.NONE) {
            if (!goFront(Note.PROBE)) {
                stopSelf()
                return START_NOT_STICKY
            }
            probeUntil = SystemClock.elapsedRealtime() + PROBE_MS
            handler.postDelayed({ if (noteState == Note.PROBE) refresh("연결 확인 끝") }, PROBE_MS)
        }
        val value = intent?.getIntExtra(Cmd.EXTRA, 0) ?: 0
        when (intent?.action) {
            Cmd.ANC -> aap.setAnc(value)
            Cmd.CAPTURE -> capture()
            Cmd.GRAB -> {
                refresh("버튼 다시 잡기")
                relay.grab()
            }
            Cmd.RELEARN -> relearn()
            Cmd.AAP_RETRY -> aap.retryNow()
            Cmd.KEY -> if (ready) pressFromSystem(value) else {
                stayAwake(3_000)
                pressWhenReady(value, KEY_WAIT_TRIES)
            }
            else -> refresh("다시 확인")
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (started) {
            started = false
            prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
            unregisterReceiver(screen)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (modeListener as? AudioManager.OnModeChangedListener)?.let { audio.removeOnModeChangedListener(it) }
            }
            mic.stop("서비스 종료")
            relay.close()
            aap.stop()
            ble.stop()
            finder.stop()
            Hub.update { it.copy(running = false, button = "", anc = Anc(), aapReady = false) }
            PodsWidget.onState(this)
        }
        if (instance === this) instance = null
        super.onDestroy()
    }

    private var modeListener: Any? = null       // OnModeChangedListener는 31부터 있어 형을 적지 않는다

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            Prefs.SWAP -> {
                applySwap()
                refresh("좌우 바꾸기")
            }
            Prefs.EAR -> {
                ear.reset()
                earMoved(shot.worn)     // 에어팟은 바뀔 때만 알려 주므로 지금 낀 개수를 기준으로 넣어 둔다
            }
            Prefs.RELAY, Prefs.AAP, Prefs.CLAIM, Prefs.TARGET -> refresh("설정 변경")
        }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = listen()
    }

    private val tick = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            onAudioMode()
            if (tracker.tick(SystemClock.elapsedRealtime())) publish()
            // 자주 도는 동안에도 무거운 확인은 10초에 한 번만 한다
            val now = SystemClock.elapsedRealtime()
            if (now - lastCheckMs >= TICK_MS) {
                lastCheckMs = now
                refresh("정기 확인")
                relay.check()
            }
            handler.postDelayed(this, if (Hub.watched && tracker.state.valid) TICK_WATCHED_MS else TICK_MS)
        }
    }
    private var lastCheckMs = 0L

    // ---------------- 전체 다시 맞추기 ----------------

    fun inCall(): Boolean = audio.mode != AudioManager.MODE_NORMAL

    /** 알림 접근이 켜지거나 꺼졌을 때도 부른다 */
    fun refresh(why: String) {
        if (!started) return
        val now = try {
            finder.find()
        } catch (e: SecurityException) {
            null
        }
        val before = pods
        pods = now
        if (now?.device?.address != before?.device?.address) onPodsChanged(now, why)
        val (mode, text) = buttonPlan()
        relay.setMode(mode)
        if (now != null && prefs.getBoolean(Prefs.AAP, true)) {
            aap.start(now.device, if (now.music) 1_200 else 3_000)
            aap.setClaim(if (mode == MediaKeyRelay.Mode.HOLD && prefs.getBoolean(Prefs.CLAIM, false)) DOUBLE_CLAIM else 0)
        } else {
            aap.stop()
        }
        Hub.update { it.copy(button = text) }
        listen()
        publish()
    }

    private fun onLink(why: String) {
        ble.onBluetooth(finder.bluetoothOn)
        refresh(why)
        mic.recover()
    }

    private fun onPodsChanged(now: PodsFinder.Found?, why: String) {
        ear.reset()
        mic.stop("연결이 바뀜")
        Hub.log("연결", if (now == null) "에어팟 연결 없음 ($why)" else "에어팟 연결됨 ${Hub.mask(now.device.address)} 소리=${now.sound} ($why)")
        val address = now?.device?.address
        tracker.setLock(address?.let { prefs.getString(lockKey(it), null) })
        saved = address?.let { PodsMerge.unpack(prefs.getString(savedKey(it), null)) }
        bleWallMs = 0L
        scanUntil = SystemClock.elapsedRealtime() + SCAN_PATIENCE_MS
    }

    private fun buttonPlan(): Pair<MediaKeyRelay.Mode, String> {
        val p = pods
        val pass = MediaKeyRelay.Mode.PASS
        return when {
            !Access.listener(this) -> MediaKeyRelay.Mode.OFF to "쉬는 중: 알림 접근이 꺼져 있어 음악 앱이 직접 받음"
            !prefs.getBoolean(Prefs.RELAY, true) -> pass to "꺼 둠: 음악 앱이 직접 받음"
            p == null -> pass to "에어팟이 연결되면 받음"
            calling -> pass to "쉬는 중: 통화 중"
            // 마이크 길이 열린 동안에는 소리 나가는 곳이 잠깐 달라 보인다
            !p.sound && !(mic.isOpen && relay.mode == MediaKeyRelay.Mode.HOLD) -> pass to "쉬는 중: 소리가 에어팟으로 나가지 않음"
            relay.lostToMute -> MediaKeyRelay.Mode.HOLD to "미디어 볼륨이 0이라 음악 앱이 직접 받음. 볼륨을 올리면 다시 받음"
            else -> MediaKeyRelay.Mode.HOLD to "받고 있음"
        }
    }

    private fun onAudioMode() {
        val now = inCall()
        if (now == calling) return
        if (now) {
            calling = true
            mic.stop("통화")
            ear.reset()
            refresh("통화 시작")
        } else {
            // 끊자마자 잡으면 전화 앱이 소리를 돌려놓는 중이라 도로 빼앗긴다
            handler.postDelayed({
                if (calling && !inCall()) {
                    calling = false
                    earMoved(shot.worn)
                    refresh("통화 끝")
                }
            }, AFTER_CALL_MS)
        }
    }

    // ---------------- 버튼과 AI ----------------

    private val relayCallback = object : MediaKeyRelay.Callback {
        override fun onPress(count: Int) = press(count, "버튼")

        override fun onPlaying(playing: Boolean) {
            // 우리가 튼 것이 아니면 사용자가 직접 튼 것이다. 귀 감지가 더 끼어들지 않는다
            if (playing && SystemClock.elapsedRealtime() - ourPlayMs > 2_000) ear.onStartedByOthers()
        }
    }

    private fun pressFromSystem(code: Int) {
        val t = SystemClock.uptimeMillis()
        relay.onKey(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        relay.onKey(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }

    /** 꺼져 있던 앱이 버튼 신호로 막 살아났다. 에어팟을 찾을 때까지 잠깐 기다려야 정한 동작을 할 수 있다 */
    private fun pressWhenReady(code: Int, tries: Int) {
        if (!ready && finder.bluetoothOn && tries > 0) {
            handler.postDelayed({ pressWhenReady(code, tries - 1) }, 100)
            return
        }
        refresh("버튼 신호로 켜짐")
        pressFromSystem(code)
    }

    /** 화면이 꺼진 폰이 다시 잠들기 전에 일을 끝낸다 */
    private fun stayAwake(ms: Long) {
        getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AirPodsCtl:press")?.acquire(ms)
    }

    private fun press(count: Int, via: String) {
        if (count !in 1..3 || !gate.pass(count, via, SystemClock.elapsedRealtime())) return
        stayAwake(10_000)
        val name = arrayOf("한 번", "두 번", "세 번")[count - 1]
        val chosen = listOf(Prefs.PRESS1, Prefs.PRESS2, Prefs.PRESS3).associateWith { prefs.getString(it, null).orEmpty() }.filterValues { it.isNotEmpty() }
        val did = when (AirPodsPacketCore.resolveAction(count, chosen, inCall())) {
            AirPodsPacketCore.ACT_PLAY_PAUSE -> "재생·멈춤 (${relay.order(MediaKeyRelay.Order.TOGGLE)})"
            AirPodsPacketCore.ACT_NEXT_TRACK -> "다음 곡 (${relay.order(MediaKeyRelay.Order.NEXT)})"
            AirPodsPacketCore.ACT_PREV_TRACK -> "이전 곡 (${relay.order(MediaKeyRelay.Order.PREV)})"
            AirPodsPacketCore.ACT_VOL_UP -> volume(AudioManager.ADJUST_RAISE, "소리 키우기")
            AirPodsPacketCore.ACT_VOL_DOWN -> volume(AudioManager.ADJUST_LOWER, "소리 줄이기")
            AirPodsPacketCore.ACT_AI_ASSIST -> {
                callAi("$name 누르기")
                "AI 부르기"
            }
            else -> "하는 일 없음"
        }
        Hub.log("누름", "$name → $did [$via]")
        Hub.update { it.copy(lastPress = "${Hub.clock()} $name → $did") }
    }

    private fun volume(direction: Int, name: String): String {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        return name
    }

    private fun callAi(source: String) {
        val asked = SystemClock.elapsedRealtime()
        // 화면이 뜨는 동안 마이크 길을 같이 연다. 잠긴 폰은 푸는 데 얼마나 걸릴지 몰라 푼 뒤에 연다
        if (getSystemService(KeyguardManager::class.java)?.isDeviceLocked != true) mic.open(answer = false) {}
        try {
            // 접근성이 켜져 있으면 그쪽에서 띄운다. 둘 중 하나만 켜져 있어도 화면이 꺼진 채로 띄울 수 있다
            AssistRouterActivity.start(StemKeyAccessibilityService.instanceRef ?: this, source)
        } catch (e: Exception) {
            Hub.log("AI", "화면을 띄우지 못함: ${e.javaClass.simpleName} ${e.message}")
        }
        // 막혀도 오류가 나지 않으므로 화면이 실제로 열렸는지 본다
        handler.postDelayed({
            if (AssistRouterActivity.openedAt < asked) {
                mic.stop("AI 화면을 띄우지 못함")
                Hub.update { it.copy(lastAi = "${Hub.clock()} $source → 화면을 띄울 수 없음") }
                notifyProblem("AI 화면을 띄울 수 없음. 앱에서 '다른 앱 위에 표시'를 켜 주세요")
            }
        }, 2_000)
    }

    private val micCallback = object : AiMic.Callback {
        override fun headset(): Pair<BluetoothHeadset, BluetoothDevice>? {
            val h = finder.headset ?: return null
            val d = pods?.device ?: return null
            return try {
                if (h.connectedDevices.any { it.address == d.address }) h to d else null
            } catch (e: SecurityException) {
                null
            }
        }

        override fun onMic(text: String) {
            Hub.log("마이크", text)
            Hub.update { it.copy(lastMic = "${Hub.clock()} $text") }
        }

        // AI가 말하느라 버튼을 가져갔을 수 있다
        override fun onClosed() {
            handler.postDelayed({ if (started) { refresh("마이크 닫음"); relay.check() } }, 1_000)
        }
    }

    // ---------------- 배터리·착용 ----------------

    private val aapCallback = object : AapClient.Callback {
        override fun onAap(s: AapSnapshot) {
            if (!started) return
            val wasReady = shot.link == AapLink.READY
            shot = s
            val isReady = s.link == AapLink.READY
            if (isReady) earMoved(s.worn) else ear.reset()
            if (wasReady != isReady) refresh("전용 채널") else publish()
        }

        override fun onAapPress(count: Int) = press(count, "전용 채널")
        override fun linked(d: BluetoothDevice) = finder.linked(d.address)
    }

    private fun earMoved(worn: Int?) {
        if (!prefs.getBoolean(Prefs.EAR, true) || calling) return
        val todo = ear.onWorn(worn, relay.playing, SystemClock.elapsedRealtime())
        // 소리가 차나 폰 스피커로 나가는 중이면 그 음악은 건드리지 않는다. 마이크 길이 열린 동안에는 잠깐 달라 보인다
        if (todo != EarPause.Do.NOTHING && pods?.sound != true && !mic.isOpen) {
            ear.onStartedByOthers()
            return
        }
        when (todo) {
            EarPause.Do.PAUSE -> Hub.log("귀 감지", "빼서 멈춤 (${relay.order(MediaKeyRelay.Order.PAUSE)})")
            EarPause.Do.PLAY -> {
                ourPlayMs = SystemClock.elapsedRealtime()
                Hub.log("귀 감지", "다시 껴서 재생 (${relay.order(MediaKeyRelay.Order.PLAY)})")
            }
            EarPause.Do.NOTHING -> Unit
        }
    }

    private fun listen() {
        // 이 에어팟이 신호를 내보내지 않으면 계속 들어도 배터리만 쓴다. 화면을 열면 다시 듣는다
        val hopeful = pods != null && SystemClock.elapsedRealtime() < scanUntil
        val on = shot.link != AapLink.READY && (hopeful || Hub.watched)
        ble.set(on, getSystemService(PowerManager::class.java)?.isInteractive ?: true)
    }

    private fun onSignal(mfg: ByteArray, rssi: Int) {
        val p = AirPodsPacketCore.parseProximityPairing(mfg, rssi) ?: return
        val before = tracker.lockedFingerprint
        val changed = tracker.offer(p, SystemClock.elapsedRealtime(), finder.systemBattery)
        when (tracker.lastVerdict) {
            AirPodsPacketCore.Verdict.ACCEPTED, AirPodsPacketCore.Verdict.LOCKED_NOW -> {
                bleWallMs = System.currentTimeMillis()
                scanUntil = SystemClock.elapsedRealtime() + SCAN_PATIENCE_MS
            }
            else -> Unit
        }
        val lock = tracker.lockedFingerprint
        if (lock != null && lock != before) {
            Hub.log("근처 신호", "가까운 에어팟을 기억함: ${AirPodsPacketCore.modelName(p.modelId)} ${rssi}dBm")
            pods?.let { prefs.edit().putString(lockKey(it.device.address), lock).apply() }
            tick.run()
        }
        if (changed) publish()
    }

    private fun relearn() {
        pods?.let { prefs.edit().remove(lockKey(it.device.address)).apply() }
        tracker.setLock(null)
        Hub.log("근처 신호", "기억한 에어팟을 지우고 다시 찾음")
        publish()
    }

    private fun applySwap() {
        tracker.config = AirPodsPacketCore.TrackerConfig(swapLeftRight = prefs.getBoolean(Prefs.SWAP, false))
        tracker.clearState()
    }

    private fun capture() {
        if (ble.isRecording) return
        Hub.captureText = ""
        Hub.log("기록", "${CAPTURE_SEC}초 기록 시작")
        ble.startRecord(CAPTURE_SEC, { left -> Hub.update { it.copy(capture = left) } }) { text ->
            Hub.captureText = text
            Hub.log("기록", "기록 끝")
            Hub.update { it.copy(capture = 0) }
        }
    }

    fun channelDiag(): String = aap.diag()

    private fun lockKey(address: String) = "lock_fp_$address"
    private fun savedKey(address: String) = Prefs.SAVED_PODS + address

    // ---------------- 알리기 ----------------

    private fun publish() {
        if (!started) return
        val f = pods
        val direct = if (shot.link == AapLink.READY) {
            Pods(Src.AAP, shot.model, shot.left, shot.right, shot.case, shot.single, shot.leftIn, shot.rightIn, shot.worn)
        } else {
            null
        }
        val p = PodsMerge.merge(direct, tracker.state.toPods(bleWallMs), saved)
        if (f != null && p.src == Src.AAP) {
            val packed = PodsMerge.pack(p)
            if (packed != PodsMerge.pack(saved ?: Pods())) {
                saved = p
                prefs.edit().putString(savedKey(f.device.address), packed).apply()
            }
        }
        Hub.update {
            it.copy(
                device = f?.name, deviceNote = deviceNote(f), pods = p, podsNote = podsNote(f, p),
                anc = shot.anc, aapReady = shot.link == AapLink.READY, aapNote = shot.note, claimable = shot.claimable
            )
        }
        settle()
        PodsWidget.onState(this)
    }

    // ---------------- 알림을 달고 떼기 ----------------

    /** 에어팟이 있으면 알림을 보이고, 없으면 알림을 뗀 뒤 할 일이 없을 때 꺼진다 */
    private fun settle() {
        val here = pods != null
        when {
            here && noteState != Note.SHOWN -> goFront(Note.SHOWN)
            here -> showNote()
            noteState == Note.SHOWN -> leaveFront()
            noteState == Note.PROBE && (finder.ready || !finder.bluetoothOn || SystemClock.elapsedRealtime() >= probeUntil) -> leaveFront()
        }
        val idle = !here && noteState == Note.NONE && !Hub.watched && !ble.isRecording && !mic.isOpen
        if (idle && !leaving) handler.postDelayed(leave, LINGER_MS)
        if (!idle && leaving) handler.removeCallbacks(leave)
        leaving = idle
    }

    /** 그 사이 새로 켜 달라는 요청이 왔으면 시스템이 끄지 않는다 */
    private val leave = Runnable {
        leaving = false
        if (pods == null && !Hub.watched && stopSelfResult(lastStartId)) Hub.log("서비스", "에어팟이 없어 쉼")
    }

    private fun goFront(next: Note): Boolean = try {
        lastNote = if (next == Note.SHOWN) noteText().toString() else ""
        startForeground(NOTE_ID, note(next == Note.SHOWN), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        noteState = next
        frontError = ""
        true
    } catch (e: Exception) {
        // 근처 기기 권한이 없거나, 뒤에서 켜는 것이 막힌 때다. 권한을 켜고 앱을 열거나 에어팟이 다시 붙으면 또 해 본다
        val why = "알림을 달지 못함: ${e.javaClass.simpleName} ${e.message}"
        if (why != frontError) Hub.log("서비스", why)
        frontError = why
        false
    }

    private fun leaveFront() {
        handler.removeCallbacks(showNoteNow)
        noteState = Note.NONE
        lastNote = ""
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun deviceNote(f: PodsFinder.Found?): String = when {
        f != null -> ""
        !finder.bluetoothOn -> "블루투스가 꺼져 있음"
        else -> {
            val others = try {
                finder.otherNames()
            } catch (e: SecurityException) {
                ""
            }
            if (others.isEmpty()) "에어팟이 연결되지 않음" else "연결된 기기($others)는 에어팟이 아닌 것으로 보임. 에어팟이 맞으면 고급에서 직접 고르세요"
        }
    }

    private fun podsNote(f: PodsFinder.Found?, p: Pods): String {
        val phone = finder.systemBattery?.let { " 폰이 아는 대표 배터리는 $it%." }.orEmpty()
        // 기다려도 값이 오지 않는 까닭이 있으면 그것을 말한다
        val why = when {
            Build.VERSION.SDK_INT < 37 -> ""
            !prefs.getBoolean(Prefs.AAP, true) -> "전용 채널을 꺼 두어 새 배터리 값을 받지 않음."
            shot.link == AapLink.BUSY || shot.link == AapLink.REFUSED || shot.link == AapLink.UNSUPPORTED -> "${shot.note}."
            else -> ""
        }
        return when (p.src) {
            Src.AAP -> ""
            Src.BLE -> "가까이 있는 다른 에어팟의 값일 수도 있음.$phone"
            Src.SAVED -> why.ifEmpty { "지금은 새 값을 받지 못함." } + phone
            Src.NONE -> when {
                f == null -> ""
                Build.VERSION.SDK_INT < 37 -> "받은 배터리 신호가 없음. 요즘 에어팟은 안드로이드 17 이상에서만 배터리를 알려 줄 수 있음.$phone"
                else -> why.ifEmpty { "배터리를 기다리는 중." } + phone
            }
        }
    }

    private fun makeChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "에어팟 상태", NotificationManager.IMPORTANCE_LOW).apply {
            description = "배터리와 버튼 상태를 보여 줍니다."
            setShowBadge(false)
        })
        nm.createNotificationChannel(NotificationChannel(PROBLEM_CHANNEL, "문제 알림", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "AI를 부르지 못했을 때 이유를 알려 줍니다."
        })
    }

    private fun open(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun noteText(): Pair<String, String> {
        val u = Hub.ui
        val p = u.pods
        val single = p.single
        val cells = if (single != null) listOf("배터리" to single) else listOf("왼쪽" to p.left, "오른쪽" to p.right, "케이스" to p.case)
        if (cells.all { it.second.pct < 0 }) return (u.device ?: "에어팟") to "버튼: ${u.button}"
        val mark = if (p.src == Src.BLE) " · 근처 신호(추정)" else ""
        return ((u.device ?: p.model.ifEmpty { "에어팟" }) + mark) to UiText.batteryLine(cells, System.currentTimeMillis())
    }

    private fun note(shown: Boolean): Notification {
        val (title, text) = if (shown) noteText() else "에어팟" to "연결을 확인하는 중"
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title).setContentText(text)
            .setContentIntent(open()).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setForegroundServiceBehavior(if (shown) Notification.FOREGROUND_SERVICE_IMMEDIATE else Notification.FOREGROUND_SERVICE_DEFERRED)
                }
            }
            .build()
    }

    private val showNoteNow = Runnable {
        noteMs = SystemClock.elapsedRealtime()
        getSystemService(NotificationManager::class.java).notify(NOTE_ID, note(true))
    }

    // 값이 잇달아 바뀌어도 알림은 1초에 한 번만 고친다
    private fun showNote() {
        val key = noteText().toString()
        if (key == lastNote) return
        lastNote = key
        handler.removeCallbacks(showNoteNow)
        val wait = 1_000 - (SystemClock.elapsedRealtime() - noteMs)
        if (wait <= 0) showNoteNow.run() else handler.postDelayed(showNoteNow, wait)
    }

    fun notifyProblem(text: String) {
        Hub.log("알림", text)
        getSystemService(NotificationManager::class.java).notify(
            PROBLEM_ID,
            Notification.Builder(this, PROBLEM_CHANNEL).setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("AirPods Universal Ctrl").setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open()).setAutoCancel(true).setTimeoutAfter(10 * 60_000L).build()
        )
    }
}
