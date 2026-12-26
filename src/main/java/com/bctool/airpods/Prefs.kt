package com.bctool.airpods

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/** 저장하는 값의 이름과 기본값 */
object Prefs {
    const val FILE = "airpods_universal_prefs"      // v0.2.0과 같은 파일을 이어 쓴다
    const val PRESS1 = "single_press_action"
    const val PRESS2 = "double_press_action"
    const val PRESS3 = "triple_press_action"
    const val AI_METHOD = "ai_method"
    const val AI_PACKAGE = "custom_ai_package"
    const val AI_MIC = "ai_airpods_mic"             // AI가 에어팟 마이크로 듣게 한다
    const val RELAY = "relay_enabled"               // 버튼 기능 전체
    const val EAR = "auto_pause_in_ear"
    const val AAP = "aap_enabled"                   // 전용 채널
    const val CLAIM = "aap_claim"                   // 두 번 누르기를 전용 채널로 직접 받기
    const val TARGET = "target_bt_address"          // 사용자가 고른 내 에어팟. 비어 있으면 자동
    const val SWAP = "swap_left_right"
    const val LAST_PLAYER = "last_player_package"
    const val MIC_LEFT_OPEN = "mic_left_open"       // 마이크 길을 연 채 앱이 죽었는지 확인하는 표시
    const val WIDGET_CLEAR = "widget_clear"         // 위젯 투명도(%). 0이면 불투명
    const val WIDGET_CLEAR_DEFAULT = 55
    const val WIDGET_WHITE = "widget_white"         // 위젯 배경. 켜면 화이트, 끄면 다크
    const val WIDGET_LAST = "widget_last"           // 위젯에 마지막으로 보인 값
    const val SAVED_PODS = "last_pods_"             // 뒤에 기기 주소가 붙는다. 기기마다 마지막으로 받은 배터리
    private const val SCHEMA = "schema"

    fun of(ctx: Context): SharedPreferences = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 처음 실행이거나 v0.2.0에서 올라왔으면 값을 채우고 뜻이 바뀐 것을 옮긴다. 여러 번 불러도 된다 */
    fun prepare(ctx: Context) {
        val p = of(ctx)
        if (p.getInt(SCHEMA, 0) >= 3) return
        val e = p.edit()
        for ((key, def) in listOf(
            PRESS1 to AirPodsPacketCore.ACT_PLAY_PAUSE,
            PRESS2 to AirPodsPacketCore.ACT_AI_ASSIST,
            PRESS3 to AirPodsPacketCore.ACT_NEXT_TRACK
        )) {
            val old = p.getString(key, null)
            when {
                old == null -> e.putString(key, def)
                old.startsWith("AI_") -> e.putString(key, AirPodsPacketCore.ACT_AI_ASSIST)
                old == "CYCLE_ANC" -> e.putString(key, AirPodsPacketCore.ACT_NONE)
            }
        }
        // v0.2.0에서 직접 고른 "앱 열기"만 남기고, 나머지는 지금의 자동으로 바꾼다
        if (p.getString(AI_METHOD, null) != AiLauncher.APP) e.putString(AI_METHOD, AiLauncher.AUTO)
        if (!p.contains(AI_PACKAGE)) e.putString(AI_PACKAGE, AiLauncher.GEMINI_APP)
        for (old in listOf("ai_open_bt_mic", "ai_mic_hold_sec", "longpress_ai_enabled", "min_rssi", "use_sys_battery_check", "fingerprint_use_color", "require_bt_connected", "override_anc_support")) e.remove(old)
        e.putInt(SCHEMA, 3).apply()
    }
}

/** 필요한 권한과 설정이 켜져 있는지 */
object Access {
    private fun has(ctx: Context, perm: String) = ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    /** 근처 기기(안드로이드 12 이상) 또는 위치(10·11) */
    fun bluetooth(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            has(ctx, Manifest.permission.BLUETOOTH_CONNECT) && has(ctx, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            has(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
        }

    /** 알림을 보여 줄 수 있는지 */
    fun notifications(ctx: Context): Boolean =
        ctx.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() ?: false

    /** 알림 접근: 실제 음악 앱을 조작하는 데 필요하다 */
    fun listener(ctx: Context): Boolean =
        ctx.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(ComponentName(ctx, MediaListenerService::class.java)) ?: false

    /** 다른 앱 위에 표시: 화면이 꺼져 있을 때 AI를 띄우는 데 필요하다 */
    fun overlay(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    /** 접근성(선택): 위에 표시를 켜지 않았을 때의 대신 쓰는 길 */
    fun accessibility(): Boolean = StemKeyAccessibilityService.isConnected

    /** 배터리 최적화 예외(선택) */
    fun battery(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false
}

/** 에어팟 길게 누르기 → 이 앱. 기본은 꺼짐이며, 켜기 전에는 시스템 선택창에 이 앱이 나오지 않는다 */
object LongPress {
    private fun alias(ctx: Context) = ComponentName(ctx.packageName, "com.bctool.airpods.LongPressEntry")

    fun isOn(ctx: Context): Boolean =
        ctx.packageManager.getComponentEnabledSetting(alias(ctx)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun set(ctx: Context, on: Boolean) {
        ctx.packageManager.setComponentEnabledSetting(
            alias(ctx),
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
    }
}
