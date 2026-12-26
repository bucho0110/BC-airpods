package com.bctool.airpods

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** 위젯의 배경 색과 투명도를 고르는 칸. 앱 화면과 위젯 설정 창이 같이 쓴다. 값은 하나라서 놓인 위젯이 모두 같이 바뀐다 */
class WidgetLook(private val ctx: Context, private val kit: UiKit, parent: LinearLayout, private val onChange: () -> Unit = {}) {
    private val shades = listOf(Tone.DARK to "다크", Tone.WHITE to "화이트").map { (tone, name) -> Triple(tone, name, kit.button(null, name) { pick(tone) }) }
    private val label: TextView
    private val bar = SeekBar(ctx)
    private var drawnAt = 0L

    init {
        kit.text(parent, "배경", 14f, Palette.TEXT).setPadding(0, kit.dp(10), 0, kit.dp(4))
        val row = kit.row()
        shades.forEachIndexed { i, (_, _, b) -> row.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = kit.dp(8) }) }
        parent.addView(row, kit.full())
        label = kit.text(parent, size = 14f, color = Palette.TEXT).apply { setPadding(0, kit.dp(12), 0, 0) }
        bar.max = 100
        bar.minimumHeight = kit.dp(48)
        bar.contentDescription = "위젯 투명도"
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                Prefs.of(ctx).edit().putInt(Prefs.WIDGET_CLEAR, value).apply()
                name(value)
                onChange()
                // 놓인 위젯이 손을 따라 바뀌게 하되, 홈 화면에 너무 자주 보내지는 않는다
                val now = SystemClock.uptimeMillis()
                if (now - drawnAt < 100) return
                drawnAt = now
                PodsWidget.redraw(ctx)
            }

            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) = PodsWidget.redraw(ctx)
        })
        parent.addView(bar, kit.full())
        sync()
    }

    /** 다른 화면에서 바꾼 값을 따라간다 */
    fun sync() {
        paint(PodsWidget.tone(ctx))
        bar.progress = PodsWidget.clear(ctx)
        name(bar.progress)
    }

    private fun pick(tone: Tone) {
        Prefs.of(ctx).edit().putBoolean(Prefs.WIDGET_WHITE, tone == Tone.WHITE).apply()
        paint(tone)
        onChange()
        PodsWidget.redraw(ctx)
    }

    private fun paint(now: Tone) = shades.forEach { (tone, name, b) ->
        kit.setFilled(b, tone == now)
        b.contentDescription = "$name 배경" + if (tone == now) ", 고름" else ""
    }

    private fun name(value: Int) {
        label.text = "투명도 $value%"
    }
}

/**
 * 놓은 위젯을 길게 눌러 '설정'을 누르면 아래에서 올라오는 창. 삼성 위젯도 이 자리에서 배경과 투명도를 바꾼다.
 * 홈 화면이 뒤에 그대로 보여서 막대를 움직이면 진짜 위젯이 바로 바뀐다
 */
class WidgetSettings : Activity() {
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        // 위젯을 놓을 때도 이 창을 여는 홈 화면이 있다. 그냥 닫아도 놓이도록 먼저 됐다고 답하고, 첫 그림도 여기서 올린다
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        PodsWidget.redraw(this)

        val kit = UiKit(this)
        val card = kit.column().apply {
            setPadding(kit.dp(20), kit.dp(18), kit.dp(20), kit.dp(18))
            background = kit.rounded(Palette.CARD, 24)
        }
        kit.title(card, "에어팟 위젯 설정")
        WidgetLook(this, kit, card)
        kit.button(card, "완료", filled = true) { finish() }
        setContentView(FrameLayout(this).apply {
            setPadding(kit.dp(12), 0, kit.dp(12), kit.dp(12))
            addView(card)
        })
        window.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)      // 뒤가 어두워지면 얼마나 비치는지 가늠할 수 없다
        }
    }
}
