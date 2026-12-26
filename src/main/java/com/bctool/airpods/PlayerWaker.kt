package com.bctool.airpods

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.SystemClock
import android.view.KeyEvent

/**
 * 꺼져 있는 음악 앱을 깨워 이어서 재생하게 한다.
 *
 * 우리가 버튼을 잡으면 시스템은 "마지막 음악 앱"을 잊는다. 그래서 음악 앱이 꺼진 상태에서 한 번 누르면
 * 아무 일도 안 일어나게 되는데, 이 클래스가 그 일을 대신한다. 뒤에 있는 앱은 안드로이드 12부터 재생 서비스를
 * 스스로 켤 수 없지만, 우리 앱이 그 앱의 서비스에 연결해 있는 동안에는 허용된다. 그래서 먼저 연결하고 신호를 보낸다.
 */
class PlayerWaker(private val ctx: Context, private val handler: Handler) {
    private var bound: ServiceConnection? = null
    private var browser: MediaBrowser? = null
    private val letGo = Runnable { close() }

    /** @return 무엇을 했는지 한 문장 */
    fun play(pkg: String): String {
        close()
        val pm = ctx.packageManager
        val receiver = pm.queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg), 0)
            .firstOrNull { it.activityInfo?.exported == true }?.activityInfo?.let { ComponentName(it.packageName, it.name) }
        val service = pm.queryIntentServices(Intent(BROWSER_SERVICE).setPackage(pkg), 0)
            .firstOrNull { it.serviceInfo?.exported == true }?.serviceInfo?.let { ComponentName(it.packageName, it.name) }
        val how = when {
            service != null && receiver != null -> bindThenPress(service, receiver)
            service != null -> browseThenPlay(service)
            // 연결할 서비스가 없는 앱에 신호만 보내면 12부터는 그 앱이 오류로 죽을 수 있다
            receiver != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> {
                press(receiver)
                "재생 신호를 보냄"
            }
            else -> return "꺼져 있는 음악 앱을 켤 수 없음. 음악 앱을 한 번 열어야 함"
        }
        handler.postDelayed(letGo, HOLD_MS)
        return how
    }

    private fun bindThenPress(service: ComponentName, receiver: ComponentName): String {
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) = press(receiver)
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        return try {
            if (!ctx.bindService(Intent(BROWSER_SERVICE).setComponent(service), c, Context.BIND_AUTO_CREATE)) return browseThenPlay(service)
            bound = c
            "꺼진 음악 앱을 깨움"
        } catch (e: SecurityException) {
            "음악 앱이 연결을 거절함: ${e.message}"
        }
    }

    private fun browseThenPlay(service: ComponentName): String {
        val b = MediaBrowser(ctx, service, object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                val token = browser?.sessionToken ?: return
                MediaController(ctx, token).transportControls.play()
            }

            override fun onConnectionFailed() = Hub.log("음악", "꺼진 음악 앱이 연결을 받아 주지 않음")
        }, null)
        browser = b
        b.connect()
        return "꺼진 음악 앱을 깨움"
    }

    private fun press(receiver: ComponentName) {
        val t = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            ctx.sendBroadcast(
                Intent(Intent.ACTION_MEDIA_BUTTON).setComponent(receiver).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(t, t, action, KeyEvent.KEYCODE_MEDIA_PLAY, 0))
            )
        }
    }

    fun close() {
        handler.removeCallbacks(letGo)
        bound?.let { ctx.unbindService(it) }
        bound = null
        browser?.disconnect()
        browser = null
    }

    private companion object {
        const val BROWSER_SERVICE = "android.media.browse.MediaBrowserService"
        const val HOLD_MS = 10_000L
    }
}
