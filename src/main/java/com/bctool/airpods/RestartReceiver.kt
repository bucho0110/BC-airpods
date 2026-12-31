package com.bctool.airpods

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 에어팟이 붙으면 서비스를 켠다. 앱을 열지 않아도 된다.
 * 연결 방송은 꺼져 있는 앱에도 오고, 안드로이드 12부터는 그때 잠깐 뒤에서 서비스를 켤 수 있다.
 */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!Access.bluetooth(ctx)) return
        when (intent.action) {
            // 폰을 다시 켰거나 앱을 업데이트했을 때 이미 연결돼 있으면 연결 방송이 다시 오지 않는다
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> if (PodsFinder.anyHeadset(ctx)) Cmd.send(ctx)
            BluetoothDevice.ACTION_ACL_CONNECTED -> if (AirPodsService.instance == null && maybePods(ctx, intent)) Cmd.send(ctx)
            // 서비스가 알림 없이 남아 있는 중이어도 보낸다. 이 방송을 받은 때라야 알림을 달 수 있다
            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED, BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED ->
                if (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED && maybePods(ctx, intent)) Cmd.send(ctx)
        }
    }

    private fun maybePods(ctx: Context, intent: Intent): Boolean = try {
        PodsFinder.deviceOf(intent)?.let { MyPods.maybeMine(PodsFinder.info(it), Prefs.of(ctx).getString(Prefs.TARGET, "").orEmpty()) } ?: false
    } catch (e: SecurityException) {
        false
    }
}
