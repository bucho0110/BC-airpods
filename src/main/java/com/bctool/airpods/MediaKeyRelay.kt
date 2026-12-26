package com.bctool.airpods

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent

/**
 * 에어팟 버튼을 받는 곳이자 음악 앱 조종기.
 *
 * 안드로이드는 이어폰 버튼을 "가장 최근에 소리를 내기 시작한 앱"에 보낸다. 그래서 버튼을 잡는 동안에는
 * 다른 앱이 재생할 때마다 무음을 새로 시작해 다시 맨 앞에 선다. (노트10과 안드로이드 17 가상 폰에서 확인)
 * 잡을 이유가 없을 때(통화, 다른 이어폰)는 받은 신호를 그대로 음악 앱에 넘겨 앱이 없을 때와 같게 한다.
 */
class MediaKeyRelay(private val ctx: Context, private val cb: Callback) {

    interface Callback {
        /** 버튼을 잡고 있을 때 온 누름 */
        fun onPress(count: Int)

        /** 음악 앱이 재생을 시작했거나 멈춤 */
        fun onPlaying(playing: Boolean)
    }

    /** OFF = 음악 앱을 조종할 수 없어 손을 뗌, PASS = 받은 신호를 그대로 넘김, HOLD = 버튼을 잡음 */
    enum class Mode { OFF, PASS, HOLD }

    enum class Order { TOGGLE, PLAY, PAUSE, NEXT, PREV }

    var mode = Mode.OFF
        private set

    /** 음악 앱이 지금 재생 중인지. 우리 무음은 세지 않는다 */
    var playing = false
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val sessions = ctx.getSystemService(MediaSessionManager::class.java)
    private val listener = ComponentName(ctx, MediaListenerService::class.java)
    private val prefs = Prefs.of(ctx)
    private val waker = PlayerWaker(ctx, handler)

    private var session: MediaSession? = null
    private var shownState = -1
    private var forceVisible = false
    private var track: AudioTrack? = null
    private val blips = HashSet<AudioTrack>()
    private var known = emptySet<AudioPlaybackConfiguration>()
    private var voiceHeard = false
    private var players = emptyList<MediaController>()
    private var lastPlayer: String? = prefs.getString(Prefs.LAST_PLAYER, null)
    private var lastKey = 0
    private var lastKeyMs = 0L
    private var retries = 0

    // ---------------- 상태 바꾸기 ----------------

    fun setMode(next: Mode) {
        if (next == mode) return
        val before = mode
        if (before == Mode.OFF && !watchPlayers()) return
        mode = next
        Hub.log("버튼", "$before → $next")
        if (before == Mode.HOLD) {
            audio.unregisterAudioPlaybackCallback(playbackCallback)
            stopSilence()
        }
        when (next) {
            Mode.HOLD -> {
                openSession()
                audio.registerAudioPlaybackCallback(playbackCallback, handler)
                grab()
            }
            Mode.PASS -> Unit       // 세션이 있으면 남겨 두고 신호만 넘긴다. 없으면 만들지 않는다
            Mode.OFF -> {
                unwatchPlayers()
                session?.release()
                session = null
                shownState = -1
            }
        }
    }

    fun close() {
        setMode(Mode.OFF)
        waker.close()
        handler.removeCallbacksAndMessages(null)
    }

    /** 버튼을 다시 가져온다. 다른 소리가 나고 있으면 무음을 새로 돌리고, 아니면 0.3초 무음을 한 번 낸다 */
    fun grab() {
        if (mode != Mode.HOLD) return
        known = emptySet()
        onConfigs(audio.activePlaybackConfigurations)
        if (known.isEmpty()) {
            silence(loop = false)?.let { t ->
                blips.add(t)
                handler.postDelayed({ if (blips.remove(t)) t.release() }, BLIP_MS + 150)
            }
            verifySoon()
        }
    }

    /** 미디어 볼륨이 0이면 최근 안드로이드는 무음도 재생으로 치지 않아 버튼을 잡지 못할 수 있다 */
    private val muted: Boolean get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0

    /** 볼륨이 0이라 다른 앱에 간 버튼을 되찾지 못하는 중 */
    val lostToMute: Boolean get() = mode == Mode.HOLD && muted && owner().let { it != null && it != ctx.packageName }

    /** 가끔 부른다. 놓친 변화가 있으면 다시 잡는다 */
    fun check() {
        if (mode != Mode.HOLD) return
        val o = owner()
        if (o != null && o != ctx.packageName && !muted) grab()
        else onConfigs(audio.activePlaybackConfigurations)
    }

    /** 지금 버튼을 받는 앱. 안드로이드 13부터만 알 수 있고 모르면 null */
    fun owner(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                sessions.mediaKeyEventSessionPackageName
            } catch (e: SecurityException) {
                null
            }
        } else {
            null
        }

    // ---------------- 무음으로 맨 앞자리 지키기 ----------------

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) = onConfigs(configs)
    }

    private val swap = Runnable {
        val old = track
        track = silence(loop = true)
        // 새 무음이 시작된 뒤에 옛것을 닫아야 자리가 비지 않는다
        if (old != null) handler.postDelayed({ old.release() }, OVERLAP_MS)
        verifySoon()
    }

    private val quiet = Runnable { stopSilence() }

    // 다른 앱의 소리는 누구 것인지 알 수 없으므로, 우리 무음에 드문 종류를 붙여 골라낸다
    private fun isOurs(c: AudioPlaybackConfiguration) =
        c.audioAttributes.usage == AudioAttributes.USAGE_GAME && c.audioAttributes.contentType == AudioAttributes.CONTENT_TYPE_MOVIE

    private fun isMedia(c: AudioPlaybackConfiguration) = when (c.audioAttributes.usage) {
        AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN -> true
        else -> false
    }

    private fun isVoice(c: AudioPlaybackConfiguration) = when (c.audioAttributes.usage) {
        AudioAttributes.USAGE_ASSISTANT, AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
        AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, AudioAttributes.USAGE_VOICE_COMMUNICATION -> true
        else -> false
    }

    private fun onConfigs(configs: List<AudioPlaybackConfiguration>) {
        if (mode != Mode.HOLD) return
        val others = configs.filter { isMedia(it) && !isOurs(it) }.toSet()
        val fresh = (others - known).isNotEmpty()
        known = others
        val voice = configs.any { isVoice(it) }
        val voiceEnded = voiceHeard && !voice
        voiceHeard = voice
        if (others.isEmpty()) {
            handler.removeCallbacks(swap)
            if (track != null) {
                handler.removeCallbacks(quiet)
                handler.postDelayed(quiet, RELEASE_DELAY_MS)
            } else if (voiceEnded) {
                // 말하기가 끝난 AI·길안내 앱이 버튼을 쥔 채일 수 있다
                handler.removeCallbacks(regrab)
                handler.postDelayed(regrab, REGRAB_DELAY_MS)
            }
            return
        }
        handler.removeCallbacks(quiet)
        if (fresh || track == null) {
            handler.removeCallbacks(swap)
            handler.postDelayed(swap, SWAP_DELAY_MS)
        }
    }

    private val regrab = Runnable { if (known.isEmpty()) grab() }

    private fun silence(loop: Boolean): AudioTrack? {
        val frames = RATE * (if (loop) 100 else BLIP_MS.toInt()) / 1000
        return try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(frames * 2)
                .build().apply {
                    // 볼륨을 0으로 하면 최근 안드로이드는 소리를 안 내는 앱으로 친다. 값이 0인 소리를 낸다
                    write(ShortArray(frames), 0, frames)
                    if (loop) setLoopPoints(0, frames, -1)
                    play()
                }
        } catch (e: Exception) {
            Hub.log("버튼", "무음을 내지 못함: ${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    private fun stopSilence() {
        handler.removeCallbacks(swap)
        handler.removeCallbacks(quiet)
        handler.removeCallbacks(regrab)
        handler.removeCallbacks(verify)
        track?.release()
        track = null
        for (t in blips) t.release()
        blips.clear()
        known = emptySet()
    }

    private val verify = Runnable {
        val o = owner()
        when {
            mode != Mode.HOLD || o == null || o == ctx.packageName -> retries = 0
            retries < 2 -> {
                retries++
                grab()
            }
            else -> {
                retries = 0
                Hub.log("버튼", "버튼이 $o 앱에 있음 (미디어 볼륨 ${if (muted) "0" else "정상"})")
                if (!forceVisible && !muted) {
                    // 숨긴 세션에는 버튼을 안 주는 폰일 수 있다
                    forceVisible = true
                    mirror()
                    grab()
                }
            }
        }
    }

    private fun verifySoon() {
        handler.removeCallbacks(verify)
        handler.postDelayed(verify, VERIFY_MS)
    }

    // ---------------- 버튼 신호 ----------------

    // 아래 0은 안드로이드 10·11에서만 쓰인다. 시스템이 눌린 키를 채워 넣어야 해서 '바꿀 수 있음'이어야 하고, 그 버전에는 0이 그 뜻이다
    @SuppressLint("UnspecifiedImmutableFlag")
    private fun openSession() {
        if (session != null) return
        val s = MediaSession(ctx, "AirPodsUniversalCtrl")
        s.setCallback(sessionCallback, handler)
        s.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "AirPods Universal Ctrl").build())
        // 우리 앱이 꺼진 뒤에도 버튼 신호가 갈 곳을 남긴다
        val receiver = ComponentName(ctx, ButtonReceiver::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            s.setMediaButtonBroadcastReceiver(receiver)
        } else {
            s.setMediaButtonReceiver(PendingIntent.getBroadcast(ctx, 0, Intent(Intent.ACTION_MEDIA_BUTTON).setComponent(receiver), 0))
        }
        session = s
        mirror()
    }

    private val sessionCallback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(intent: Intent): Boolean {
            val e = keyOf(intent) ?: return false
            onKey(e)
            return true
        }

        // 15부터는 에어팟의 재생 키가 이쪽으로 올 때가 있다
        override fun onPlay() = direct(KeyEvent.KEYCODE_MEDIA_PLAY)
        override fun onPause() = direct(KeyEvent.KEYCODE_MEDIA_PAUSE)

        // 다음·이전이 이쪽으로 오는 것은 워치나 잠금 화면에서 누른 것이다
        override fun onSkipToNext() {
            order(Order.NEXT)
        }

        override fun onSkipToPrevious() {
            order(Order.PREV)
        }
    }

    private fun direct(code: Int) {
        val t = SystemClock.uptimeMillis()
        onKey(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        onKey(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }

    fun onKey(e: KeyEvent) {
        val count = countOf(e.keyCode)
        if (mode != Mode.HOLD || count == null) {
            passOn(e)
            return
        }
        if (e.action != KeyEvent.ACTION_DOWN || e.repeatCount > 0) return
        val now = SystemClock.elapsedRealtime()
        if (e.keyCode == lastKey && now - lastKeyMs < SAME_KEY_MS) return
        lastKey = e.keyCode
        lastKeyMs = now
        cb.onPress(count)
    }

    private fun passOn(e: KeyEvent) {
        val c = target()
        if (c != null) {
            c.dispatchMediaButtonEvent(e)
        } else if (e.action == KeyEvent.ACTION_DOWN && countOf(e.keyCode) == 1 && e.keyCode != KeyEvent.KEYCODE_MEDIA_PAUSE) {
            Hub.log("음악", wake())
        }
    }

    // ---------------- 음악 앱 ----------------

    /** @return 무엇을 했는지 한 문장 */
    fun order(o: Order): String {
        val c = target() ?: return if (o == Order.TOGGLE || o == Order.PLAY) wake() else "조종할 음악 앱이 없음"
        val t = c.transportControls
        when (o) {
            Order.TOGGLE -> if (isPlaying(c)) t.pause() else t.play()
            Order.PLAY -> t.play()
            Order.PAUSE -> t.pause()
            Order.NEXT -> t.skipToNext()
            Order.PREV -> t.skipToPrevious()
        }
        return label(c.packageName)
    }

    private fun wake(): String {
        val pkg = lastPlayer ?: return "마지막에 쓴 음악 앱을 모름. 음악 앱을 한 번 열어야 함"
        return "${label(pkg)}: ${waker.play(pkg)}"
    }

    private fun isPlaying(c: MediaController) = when (c.playbackState?.state) {
        PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING,
        PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING -> true
        else -> false
    }

    /** 재생 중인 앱 > 마지막에 재생한 앱 > 재생할 수 있다고 알려 온 앱 */
    private fun target(): MediaController? {
        val now = players.filter { isPlaying(it) }
        return now.firstOrNull { it.packageName == lastPlayer } ?: now.firstOrNull()
            ?: players.firstOrNull { it.packageName == lastPlayer }
            ?: players.firstOrNull { (it.playbackState?.actions ?: 0L) and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE) != 0L }
    }

    private inner class PlayerCallback(private val c: MediaController) : MediaController.Callback() {
        private var was = isPlaying(c)

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val now = isPlaying(c)
            if (now && !was) remember(c.packageName)
            was = now
            mirror()
        }

        override fun onSessionDestroyed() = reloadPlayers()
    }

    private val callbacks = HashMap<MediaController, PlayerCallback>()
    private val playersChanged = MediaSessionManager.OnActiveSessionsChangedListener { setPlayers(it.orEmpty()) }

    private fun watchPlayers(): Boolean = try {
        sessions.addOnActiveSessionsChangedListener(playersChanged, listener, handler)
        reloadPlayers()
        true
    } catch (e: SecurityException) {
        Hub.log("버튼", "알림 접근이 아직 적용되지 않음")
        false
    }

    private fun unwatchPlayers() {
        sessions.removeOnActiveSessionsChangedListener(playersChanged)
        setPlayers(emptyList())
    }

    private fun reloadPlayers() = setPlayers(
        try {
            sessions.getActiveSessions(listener)
        } catch (e: SecurityException) {
            emptyList()
        }
    )

    private fun setPlayers(all: List<MediaController>) {
        for ((c, call) in callbacks) c.unregisterCallback(call)
        callbacks.clear()
        players = all.filter { it.packageName != ctx.packageName && it.packageName !in NOT_PLAYERS }
        for (c in players) callbacks[c] = PlayerCallback(c).also { c.registerCallback(it, handler) }
        val now = players.filter { isPlaying(it) }
        if (now.isNotEmpty() && now.none { it.packageName == lastPlayer }) remember(now.first().packageName)
        mirror()
    }

    private fun remember(pkg: String) {
        if (pkg == lastPlayer) return
        lastPlayer = pkg
        prefs.edit().putString(Prefs.LAST_PLAYER, pkg).apply()
    }

    /** 에어팟은 폰이 알려 주는 재생 상태를 보고 재생·멈춤 신호를 고른다. 실제 음악 앱의 상태를 그대로 알린다 */
    private fun mirror() {
        val now = players.any { isPlaying(it) }
        val changed = now != playing
        playing = now
        val state = if (now) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val s = session
        if (s != null && state != shownState) {
            shownState = state
            s.setPlaybackState(PlaybackState.Builder().setActions(ACTIONS).setState(state, 0L, 1f).build())
        }
        // 음악 앱이 있으면 우리 세션을 숨긴다. 워치나 잠금 화면에 곡 대신 우리 이름이 뜨지 않게 하려는 것이다.
        // 하나도 없으면 드러낸다. 폰에 재생기가 없는 것으로 보이면 에어팟이 두 번 누르기를 보내지 않을 수 있다
        val visible = forceVisible || players.isEmpty()
        if (s != null && s.isActive != visible) s.isActive = visible
        if (changed) cb.onPlaying(now)
    }

    fun label(pkg: String): String = try {
        ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg
    }

    companion object {
        private const val RATE = 44_100
        private const val BLIP_MS = 300L
        private const val SWAP_DELAY_MS = 250L      // 새 재생이 자리를 잡은 뒤라야 우리가 맨 앞이 된다
        private const val OVERLAP_MS = 60L
        private const val RELEASE_DELAY_MS = 400L
        private const val REGRAB_DELAY_MS = 1_000L
        private const val VERIFY_MS = 400L
        private const val SAME_KEY_MS = 150L
        private val NOT_PLAYERS = setOf("android", "com.android.server.telecom")
        private const val ACTIONS = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP

        fun countOf(keyCode: Int): Int? = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> 1
            KeyEvent.KEYCODE_MEDIA_NEXT -> 2
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> 3
            else -> null
        }

        fun keyOf(intent: Intent): KeyEvent? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
            }
    }
}

/** 우리 앱이 꺼졌거나 막 다시 켜졌을 때 시스템이 버튼 신호를 보내는 곳 */
class ButtonReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON) return
        val e = MediaKeyRelay.keyOf(intent) ?: return
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) Cmd.send(ctx, Cmd.KEY, e.keyCode)
    }
}
