package com.bctool.airpods

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * 키를 가로채지 않는다. (블루투스 AVRCP 버튼은 onKeyEvent로 오지 않음이 실기에서 확인됨)
 * 역할은 하나: 시스템이 바인딩한 접근성 서비스를 가진 앱은 백그라운드에서도 화면을 띄울 수 있으므로
 * 화면 꺼짐·잠금 상태에서 AssistRouterActivity를 띄우는 실행 컨텍스트로 쓴다.
 */
class StemKeyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instanceRef: StemKeyAccessibilityService? = null
            private set

        val isConnected: Boolean
            get() = instanceRef != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 이벤트를 쓰지 않는다
    }

    override fun onInterrupt() {
        // 처리할 진행 작업이 없다
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instanceRef === this) instanceRef = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instanceRef === this) instanceRef = null
        super.onDestroy()
    }
}
