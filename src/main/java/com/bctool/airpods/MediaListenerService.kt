package com.bctool.airpods

import android.service.notification.NotificationListenerService

/**
 * 알림 접근 권한을 받기 위한 빈 서비스. 이 권한이 있어야 실제 음악 앱을 조종할 수 있다. 알림 내용은 읽지 않는다.
 * 시스템이 늘 연결해 두므로, 앱이 죽었다가 살아날 때 본 서비스도 함께 살린다.
 */
class MediaListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        val running = AirPodsService.instance
        if (running != null) running.refresh("알림 접근 켜짐") else if (PodsFinder.anyHeadset(this)) Cmd.send(this)
    }

    override fun onListenerDisconnected() {
        AirPodsService.instance?.refresh("알림 접근 꺼짐")
        super.onListenerDisconnected()
    }
}
