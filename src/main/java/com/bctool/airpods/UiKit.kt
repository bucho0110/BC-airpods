package com.bctool.airpods

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.text.LineBreakConfig
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// 화면에 쓸 글을 만드는 규칙. 안드로이드에 기대지 않아야 PC에서 시험할 수 있다.
object UiText {
    val ACTIONS: List<Pair<String, String>> = listOf(
        "PLAY_PAUSE" to "재생·멈춤",
        "AI_ASSIST" to "AI 부르기",
        "NEXT_TRACK" to "다음 곡",
        "PREV_TRACK" to "이전 곡",
        "VOL_UP" to "소리 키우기",
        "VOL_DOWN" to "소리 줄이기",
        "NONE" to "안 함"
    )

    fun pct(c: Cell): String = if (c.pct < 0) "모름" else "${c.pct}%"

    /** 날짜가 다르면 날짜까지 적는다. 며칠 지난 값을 방금 값으로 읽지 않게 하려는 것이다 */
    fun timeLabel(atMs: Long, nowMs: Long): String {
        if (atMs <= 0L) return "마지막 값"
        val a = Calendar.getInstance().apply { timeInMillis = atMs }
        val n = Calendar.getInstance().apply { timeInMillis = nowMs }
        val sameDay = a.get(Calendar.YEAR) == n.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == n.get(Calendar.DAY_OF_YEAR)
        return SimpleDateFormat(if (sameDay) "HH:mm" else "M/d HH:mm", Locale.KOREA).format(Date(atMs)) + " 값"
    }

    /** 숫자 밑에 붙는 말. 지금 값이면 충전 여부만, 지난 값이면 언제 값인지 */
    fun cellNote(c: Cell, nowMs: Long): String = when {
        c.pct < 0 -> if (c.charging && c.live) "⚡ 충전 중" else ""
        c.live -> if (c.charging) "⚡ 충전 중" else ""
        else -> timeLabel(c.atMs, nowMs) + if (c.charging) " ⚡" else ""
    }

    /** 알림 한 줄. 지금 값과 지난 값이 섞이면 지난 칸에만, 모두 지난 값이면 끝에 한 번만 언제 값인지 적는다 */
    fun batteryLine(cells: List<Pair<String, Cell>>, nowMs: Long): String {
        val mixed = cells.any { it.second.live }
        val line = cells.joinToString(" · ") { (name, c) ->
            val whenIs = if (mixed && !c.live && c.pct >= 0) " (${timeLabel(c.atMs, nowMs)})" else ""
            "$name ${pct(c)}" + (if (c.charging) "⚡" else "") + whenIs
        }
        return if (mixed) line else "$line (${timeLabel(cells.maxOf { it.second.atMs }, nowMs)})"
    }

    fun wear(inEar: Boolean?): String = when (inEar) {
        true -> "끼고 있음"
        false -> "빠져 있음"
        null -> "착용 모름"
    }

    /** 좌우를 모르는데 낀 개수만 알 때의 한 줄. 그 밖에는 빈 글 */
    fun wornSummary(p: Pods): String {
        if (p.single != null || p.leftIn != null || p.rightIn != null) return ""
        val n = p.worn ?: return ""
        return "착용: " + (if (n <= 0) "빠져 있음" else "${n}개 끼고 있음") + " (왼쪽·오른쪽은 아직 모름)"
    }

    /** 헤드폰형은 착용이 하나뿐이다 */
    fun singleWear(p: Pods): String = when {
        p.leftIn == true || p.rightIn == true || (p.worn ?: 0) > 0 -> "끼고 있음"
        p.leftIn == false || p.rightIn == false || p.worn == 0 -> "빠져 있음"
        else -> "착용 모름"
    }

    fun hasBattery(p: Pods): Boolean = listOfNotNull(p.left, p.right, p.case, p.single).any { it.pct >= 0 }

    fun ancName(mode: Int?): String = when (mode) {
        1 -> "끔"
        2 -> "소음 차단"
        3 -> "주변음"
        4 -> "적응형"
        else -> "모름"
    }

    /**
     * 권한 창이 아예 안 떴는지 본다. 두 번 거절하면 안드로이드는 창 없이 곧바로 거절을 돌려주는데,
     * 사람이 창을 보고 누르기에는 너무 짧은 시간이면 창이 안 뜬 것이다.
     */
    fun dialogSkipped(denied: Boolean, canAskAgain: Boolean, elapsedMs: Long): Boolean =
        denied && !canAskAgain && elapsedMs < 700
}

object Palette {
    val BG = Color.parseColor("#0F141C")
    val CARD = Color.parseColor("#1E293B")
    val FIELD = Color.parseColor("#0F172A")
    val LINE = Color.parseColor("#64748B")
    val TEXT = Color.parseColor("#F8FAFC")
    val SUB = Color.parseColor("#CBD5E1")
    val DIM = Color.parseColor("#94A3B8")
    val ACCENT = Color.parseColor("#2563EB")
    val PLAIN = Color.parseColor("#334155")
    val OFF = Color.parseColor("#273449")
    val OK = Color.parseColor("#4ADE80")
    val WARN = Color.parseColor("#FCD34D")
    val WARN_BG = Color.parseColor("#422006")
    val WARN_LINE = Color.parseColor("#F59E0B")
}

/** 코드로 화면을 만들 때 쓰는 부품 */
class UiKit(private val ctx: Context) {

    fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    fun rounded(color: Int, radius: Int, stroke: Int? = null, strokeDp: Int = 1) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(strokeDp), stroke)
    }

    fun column(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    fun row(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }

    fun full(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(top); bottomMargin = dp(bottom) }

    fun card(parent: LinearLayout): LinearLayout = column().apply {
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = rounded(Palette.CARD, 14)
        parent.addView(this, full(bottom = 12))
    }

    fun text(parent: LinearLayout?, value: String = "", size: Float = 14f, color: Int = Palette.SUB, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = value
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            // 낱말 가운데에서 줄이 바뀌면 읽기 어렵다. 폰 언어가 영어여도 글은 한국어라 언어를 못박는다
            textLocale = Locale.KOREAN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                lineBreakWordStyle = LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE
            }
            setPadding(0, dp(2), 0, dp(2))
            parent?.addView(this, full())
        }

    fun title(parent: LinearLayout, value: String): TextView =
        text(parent, value, 17f, Palette.TEXT, bold = true).apply { setPadding(0, 0, 0, dp(6)) }

    /** filled=true는 눈에 띄는 주 버튼 */
    fun button(parent: LinearLayout?, label: String, filled: Boolean = false, onClick: () -> Unit): Button =
        Button(ctx).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            stateListAnimator = null
            minHeight = dp(48)
            minimumHeight = dp(48)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setTextColor(
                ColorStateList(
                    arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                    intArrayOf(Palette.DIM, Color.WHITE)
                )
            )
            setFilled(this, filled)
            setOnClickListener { onClick() }
            parent?.addView(this, full(top = 8))
        }

    fun setFilled(b: Button, filled: Boolean) {
        val states = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), rounded(if (filled) Palette.PLAIN else Palette.OFF, 8))
            addState(
                intArrayOf(),
                if (filled) rounded(Palette.ACCENT, 8, Color.WHITE, 2) else rounded(Palette.PLAIN, 8, Palette.LINE)
            )
        }
        val pad = intArrayOf(b.paddingLeft, b.paddingTop, b.paddingRight, b.paddingBottom)
        b.background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), states, null)
        b.setPadding(pad[0], pad[1], pad[2], pad[3])
    }

    fun toggle(parent: LinearLayout, label: String, onChange: (Boolean) -> Unit): Switch = Switch(ctx).apply {
        text = label
        setTextColor(Palette.TEXT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        minHeight = dp(48)
        switchPadding = dp(12)
        val checked = intArrayOf(android.R.attr.state_checked)
        thumbTintList = ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(Color.parseColor("#93C5FD"), Color.parseColor("#E2E8F0")))
        trackTintList = ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(Color.parseColor("#3B82F6"), Color.parseColor("#94A3B8")))
        setOnCheckedChangeListener { _, on -> onChange(on) }
        parent.addView(this, full(top = 4))
    }
}

/**
 * 하나를 고르는 상자. 앞의 값이 저장되는 값, 뒤가 보이는 글이다.
 * 코드로 맞출 때는 onPick이 불리지 않는다(저장값이 도로 덮이지 않게).
 */
class Picker(private val ctx: Context, private val kit: UiKit, parent: LinearLayout, onPick: (String) -> Unit) {
    private var items: List<Pair<String, String>> = emptyList()
    private var shown = -1

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position].second
        override fun getItemId(position: Int) = position.toLong()

        // 기본 모양은 한 줄로 잘라 버려서 직접 만든다
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val box = convertView as? LinearLayout ?: kit.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = kit.dp(48)
                setPadding(kit.dp(12), kit.dp(6), kit.dp(12), kit.dp(6))
                addView(line(), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(line().apply { text = "▼"; setPadding(kit.dp(8), 0, 0, 0) })
            }
            (box.getChildAt(0) as TextView).text = items[position].second
            return box
        }

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView as? TextView ?: line().apply {
                gravity = Gravity.CENTER_VERTICAL
                minHeight = kit.dp(48)
                setPadding(kit.dp(14), kit.dp(10), kit.dp(14), kit.dp(10))
            }
            v.text = (if (position == view.selectedItemPosition) "✓ " else "") + items[position].second
            return v
        }
    }

    val view: Spinner = Spinner(ctx).apply {
        background = kit.rounded(Palette.FIELD, 8, Palette.LINE)
        setPadding(0, 0, 0, 0)
        minimumHeight = kit.dp(48)
        setPopupBackgroundDrawable(ColorDrawable(Palette.PLAIN))
    }

    init {
        view.adapter = adapter
        view.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, position: Int, id: Long) {
                if (position == shown || position !in items.indices) return
                shown = position
                onPick(items[position].first)
            }

            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        parent.addView(view, kit.full(top = 4, bottom = 4))
    }

    private fun line() = TextView(ctx).apply {
        setTextColor(Palette.TEXT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    }

    fun set(newItems: List<Pair<String, String>>, key: String) {
        if (newItems != items) {
            items = newItems
            adapter.notifyDataSetChanged()
        }
        val i = items.indexOfFirst { it.first == key }.coerceAtLeast(0)
        if (i != shown || view.selectedItemPosition != i) {
            shown = i
            view.setSelection(i, false)
        }
    }
}
