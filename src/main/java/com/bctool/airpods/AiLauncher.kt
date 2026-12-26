package com.bctool.airpods

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * AI를 부르는 방법들. 한 번에 한 방법만 실행하고, 화면을 가져갔는지는 AssistRouterActivity가 지켜본다.
 *
 * 노트10에서 확인한 것(2026-12-25, 구글 앱 17.84):
 * - 검색 Live 링크와 VOICE_ASSIST는 다른 앱이 불러도 마이크를 켠 채 바로 열린다.
 * - 구글 음성 호출(VOICE_SEARCH_HANDS_FREE, VOICE_COMMAND)은 구글 앱이 시스템이 아닌 앱의 호출을 거절한다.
 *   그래서 쓰지 않는다. 에어팟을 길게 누르면 폰이 직접 부르므로 그때는 구글 비서가 바로 듣는다(가상 폰에서 확인).
 */
object AiLauncher {
    const val AUTO = "AUTO"
    const val LIVE = "GOOGLE_LIVE"
    const val VOICE_ASSIST = "VOICE_ASSIST"
    const val GEMINI = "SAMSUNG_GEMINI"
    const val APP = "APP"

    const val GOOGLE_APP = "com.google.android.googlequicksearchbox"
    const val GEMINI_APP = "com.google.android.apps.bard"

    /** 앞의 값이 저장되는 값, 뒤가 화면에 보일 이름 */
    private val LABELS: List<Pair<String, String>> = listOf(
        AUTO to "자동 (권장)",
        LIVE to "구글 AI와 음성 대화 (검색 Live)",
        VOICE_ASSIST to "구글 음성 검색",
        GEMINI to "Gemini 바로 부르기",
        APP to "고른 앱 열기 (Gemini, ChatGPT 등)"
    )

    fun nameOf(step: String): String = LABELS.firstOrNull { it.first == step }?.second ?: step

    /** 이 폰에서 고를 수 있는 것만. Gemini를 직접 여는 입구는 최신 갤럭시에만 열려 있다 */
    fun choices(ctx: Context): List<Pair<String, String>> = LABELS.filter { it.first != GEMINI || available(ctx, GEMINI, "") }

    /** 옛 판에서 저장된, 지금은 없는 방법이면 자동으로 본다 */
    fun valid(method: String?): String = if (LABELS.any { it.first == method }) method!! else AUTO

    /** 시도할 순서. 고른 방법이 먼저이고, 안 되면 나머지로 넘어간다 */
    fun order(method: String): List<String> {
        val auto = listOf(LIVE, VOICE_ASSIST, APP)
        return if (method == AUTO) auto else listOf(method) + auto.filter { it != method }
    }

    private fun intentOf(ctx: Context, step: String, appPackage: String): Intent? = when (step) {
        LIVE -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/searchliveapp")).setPackage(GOOGLE_APP)
        VOICE_ASSIST -> Intent("android.intent.action.VOICE_ASSIST").setPackage(GOOGLE_APP)
        GEMINI -> Intent("com.samsung.action.AI_ASSIST").setPackage(GOOGLE_APP)
        else -> ctx.packageManager.getLaunchIntentForPackage(appPackage.ifBlank { GEMINI_APP })
    }

    /** 이 폰에서 쓸 수 있는 방법인지. 선택창이 뜨거나 우리 앱으로 되돌아오는 것은 쓰지 않는다 */
    fun available(ctx: Context, step: String, appPackage: String): Boolean {
        val i = intentOf(ctx, step, appPackage) ?: return false
        val target = ctx.packageManager.resolveActivity(i, 0)?.activityInfo?.packageName ?: return false
        return target != ctx.packageName && target != "android"
    }

    /** @return 실행 명령이 나갔으면 null, 아니면 이유 */
    fun launch(ctx: Context, step: String, appPackage: String): String? {
        val i = intentOf(ctx, step, appPackage) ?: return "앱이 설치돼 있지 않음"
        return try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            null
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message}"
        }
    }
}
