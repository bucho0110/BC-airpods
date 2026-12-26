package com.bctool.airpods

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 폰을 다시 켜거나, 앱을 업데이트하거나, 블루투스 기기가 붙으면 서비스를 살린다. 앱을 열지 않아도 된다 */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Cmd.send(ctx)
            BluetoothDevice.ACTION_ACL_CONNECTED -> if (AirPodsService.instance == null) Cmd.send(ctx)
        }
    }
}
