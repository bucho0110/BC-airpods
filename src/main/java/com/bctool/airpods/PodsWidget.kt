package com.bctool.airpods

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import kotlin.math.min

/** 위젯 한 칸. mark가 L, R이면 이어폰 한쪽, CASE면 케이스, HEAD면 헤드폰형 그림을 그린다 */
data class WidgetCell(val mark: String, val name: String, val cell: Cell)

/** 위젯에 무엇을 어떤 모양으로 보일지. 안드로이드에 기대지 않아 단위 시험이 그대로 돌린다 */
object WidgetPlan {
    const val FADED = 0xCC      // 지난 값의 진하기
    const val HALO = 0xB3       // 그림 둘레에 까는 반대 색 한 겹의 진하기

    /** 유리가 옅을수록 배경화면이 비쳐 그림이 묻힌다. 그림 둘레에 반대 색을 몇 겹 깔지 정한다 */
    fun halos(clear: Int): Int = when {
        clear < 40 -> 0
        clear < 60 -> 1
        else -> 3
    }

    /** LINES: 줄 세 개(1×1), ROW: 게이지를 가로로(2×1), COLUMN: 게이지를 세로로(1×2) */
    enum class Shape { LINES, ROW, COLUMN }

    const val CASE = "case"
    const val HEAD = "head"

    fun shape(w: Float, h: Float): Shape = when {
        w >= h * 1.4f -> Shape.ROW
        h >= w * 1.6f -> Shape.COLUMN
        else -> Shape.LINES
    }

    /** connected=false면 숫자는 남기되 지금 값이 아닌 것으로 흐리게 보인다 */
    fun cells(p: Pods, connected: Boolean): List<WidgetCell> {
        fun c(x: Cell) = if (connected) x else x.copy(live = false, charging = false)
        p.single?.let { return listOf(WidgetCell(HEAD, "배터리", c(it))) }
        return listOf(WidgetCell("L", "왼쪽", c(p.left)), WidgetCell("R", "오른쪽", c(p.right)), WidgetCell(CASE, "케이스", c(p.case)))
    }

    fun newest(p: Pods): Long = listOfNotNull(p.left, p.right, p.case, p.single).maxOf { it.atMs }

    /** 화면을 읽어 주는 기능이 읽을 글 */
    fun spoken(cells: List<WidgetCell>): String = "에어팟 배터리. " + cells.joinToString(". ") { (_, name, c) ->
        "$name ${UiText.pct(c)}" + when {
            c.pct < 0 -> ""
            c.charging -> ", 충전 중"
            !c.live -> ", 마지막 값"
            else -> ""
        }
    }
}

/**
 * 배경 색에 맞춘 그림·글자 색. 화이트 배경에 흰 이어폰은 안 보이므로 짙은 색으로 그린다.
 * 안드로이드에 기대지 않아 단위 시험이 가장 나쁜 배경화면에서의 대비를 잰다
 */
enum class Tone(val glass: Int, val ink: Int, val good: Int, val low: Int, val empty: Int, private val halo: Int) {
    DARK(0xFF0B1020.toInt(), 0xFFFFFFFF.toInt(), 0xFF4ADE80.toInt(), 0xFFFBBF24.toInt(), 0xFFF87171.toInt(), 0x000000),
    WHITE(0xFFFFFFFF.toInt(), 0xFF111827.toInt(), 0xFF16A34A.toInt(), 0xFFD97706.toInt(), 0xFFDC2626.toInt(), 0xFFFFFF);

    fun ink(alpha: Int): Int = (ink and 0xFFFFFF) or (alpha shl 24)

    /** 그림 둘레에 까는 반대 색. 배경화면이 비쳐도 가장자리가 드러난다 */
    fun halo(alpha: Int): Int = halo or (alpha shl 24)
}

/** 홈 화면 위젯을 그려 올린다. 값은 Hub에서만 읽는다 */
object PodsWidget {
    private val kinds = listOf(SmallWidget::class.java, WideWidget::class.java)
    private var shown: Any? = "처음"        // 앱이 죽었다 살아나면 남아 있던 그림이 지난 값일 수 있어 한 번은 꼭 다시 그린다

    /** 서비스가 상태를 알릴 때마다 부른다. 위젯에 보이는 것이 바뀌었을 때만 다시 그린다 */
    fun onState(ctx: Context) {
        val u = Hub.ui
        if (UiText.hasBattery(u.pods)) {
            val key = WidgetPlan.cells(u.pods, u.running && u.device != null).map { it.cell.copy(atMs = 0L) }
            if (key == shown) return
            shown = key
            Prefs.of(ctx).edit().putString(Prefs.WIDGET_LAST, PodsMerge.pack(u.pods)).apply()
        } else {
            if (shown == null) return
            shown = null
        }
        redraw(ctx)
    }

    fun redraw(ctx: Context) {
        val m = AppWidgetManager.getInstance(ctx) ?: return
        for (k in kinds) for (id in m.getAppWidgetIds(ComponentName(ctx, k))) draw(ctx, m, id, k == WideWidget::class.java)
    }

    fun cells(ctx: Context): List<WidgetCell> {
        val u = Hub.ui
        if (UiText.hasBattery(u.pods)) return WidgetPlan.cells(u.pods, u.running && u.device != null)
        val p = Prefs.of(ctx)
        // 위젯이 없던 판에서 막 올라왔으면 위젯용 값이 아직 없다. 기기마다 저장해 둔 값 가운데 가장 새것을 쓴다
        val last = PodsMerge.unpack(p.getString(Prefs.WIDGET_LAST, null))
            ?: p.all.filterKeys { it.startsWith(Prefs.SAVED_PODS) }.values.mapNotNull { PodsMerge.unpack(it as? String) }.maxByOrNull(WidgetPlan::newest)
        return WidgetPlan.cells(last ?: Pods(), false)
    }

    fun draw(ctx: Context, m: AppWidgetManager, id: Int, wide: Boolean) {
        val cells = cells(ctx)
        val sizes = sizes(m.getAppWidgetOptions(id), wide)
        val views = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            RemoteViews(sizes.associateWith { views(ctx, cells, it) })
        } else {
            views(ctx, cells, sizes.first())
        }
        m.updateAppWidget(id, views)
    }

    /** 홈 화면이 알려 준 크기(dp). 세로·가로 화면처럼 여럿일 수 있다. 아직 모르면 흔한 크기로 그린다 */
    private fun sizes(o: Bundle, wide: Boolean): List<SizeF> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            val given = o.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES).orEmpty()
            if (given.isNotEmpty()) return given.filter { it.width > 0 && it.height > 0 }.distinct().take(4).ifEmpty { listOf(usual(wide)) }
        }
        val w = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
        val h = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        return listOf(if (w > 0 && h > 0) SizeF(w.toFloat(), h.toFloat()) else usual(wide))
    }

    /** 진단에 적을 한 줄. 홈 화면마다 알려 주는 크기가 달라 모양이 이상할 때 이것부터 본다 */
    fun diag(ctx: Context): String {
        val m = AppWidgetManager.getInstance(ctx) ?: return "위젯: 이 폰에서 쓸 수 없음"
        val placed = kinds.flatMap { k ->
            val wide = k == WideWidget::class.java
            m.getAppWidgetIds(ComponentName(ctx, k)).map { id -> (if (wide) "2×1 " else "1×1 ") + sizes(m.getAppWidgetOptions(id), wide).joinToString("/") { "${it.width.toInt()}x${it.height.toInt()}" } }
        }
        return "위젯: ${placed.ifEmpty { listOf("놓지 않음") }.joinToString(", ")} 배경=${tone(ctx)} 투명도=${clear(ctx)}%"
    }

    fun usual(wide: Boolean) = if (wide) SizeF(160f, 85f) else SizeF(75f, 85f)

    private fun views(ctx: Context, cells: List<WidgetCell>, size: SizeF) = RemoteViews(ctx.packageName, R.layout.widget).apply {
        setImageViewBitmap(R.id.widget_draw, WidgetArt.bitmap(ctx, cells, size.width, size.height))
        setInt(R.id.widget_glass, "setColorFilter", tone(ctx).glass)
        setInt(R.id.widget_glass, "setImageAlpha", glassAlpha(ctx))
        setViewVisibility(R.id.widget_edge, if (glassAlpha(ctx) == 0) View.GONE else View.VISIBLE)
        setContentDescription(android.R.id.background, WidgetPlan.spoken(cells))
        val open = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        setOnClickPendingIntent(
            android.R.id.background,
            PendingIntent.getActivity(ctx, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        )
    }

    fun tone(ctx: Context): Tone = if (Prefs.of(ctx).getBoolean(Prefs.WIDGET_WHITE, false)) Tone.WHITE else Tone.DARK

    /** 투명도. 0이면 불투명, 100이면 배경 없음 */
    fun clear(ctx: Context): Int = Prefs.of(ctx).getInt(Prefs.WIDGET_CLEAR, Prefs.WIDGET_CLEAR_DEFAULT).coerceIn(0, 100)

    /** 투명도를 유리판의 진하기로 바꾼다 */
    fun glassAlpha(ctx: Context): Int = 255 * (100 - clear(ctx)) / 100
}

/** 유리판 위에 얹는 그림. 치수는 모두 dp이고 끝에서 화면 밀도를 곱한다 */
class WidgetArt private constructor(private val tone: Tone) {
    companion object {
        private const val CAP = 0.72f           // 글자 크기에 견준 숫자의 실제 높이

        fun bitmap(ctx: Context, cells: List<WidgetCell>, w: Float, h: Float): Bitmap = WidgetArt(PodsWidget.tone(ctx)).bitmap(ctx, cells, w, h)
    }

    private fun bitmap(ctx: Context, cells: List<WidgetCell>, w: Float, h: Float): Bitmap {
        val d = ctx.resources.displayMetrics.density
        val b = Bitmap.createBitmap((w * d).toInt().coerceIn(1, 2400), (h * d).toInt().coerceIn(1, 2400), Bitmap.Config.ARGB_8888)
        val c = Canvas(b).apply { scale(d, d) }
        val pad = min(w, h) * 0.12f
        val area = RectF(pad, pad, w - pad, h - pad)
        when (WidgetPlan.shape(w, h)) {
            WidgetPlan.Shape.LINES -> lines(c, area, cells)
            WidgetPlan.Shape.ROW -> split(area, cells.size, vertical = false, gap = 4f).forEachIndexed { i, r -> gauge(c, r, cells[i]) }
            WidgetPlan.Shape.COLUMN -> split(area, cells.size, vertical = true, gap = area.height() * 0.05f).forEachIndexed { i, r -> gauge(c, r, cells[i]) }
        }
        val halos = WidgetPlan.halos(PodsWidget.clear(ctx))
        return if (halos > 0) shaded(b, d, halos) else b
    }

    /** 자막 글자의 테두리처럼 그림 전체의 둘레에 반대 색을 깐다 */
    private fun shaded(art: Bitmap, d: Float, halos: Int): Bitmap {
        val off = IntArray(2)
        val shade = art.extractAlpha(Paint().apply { maskFilter = BlurMaskFilter(2.5f * d, BlurMaskFilter.Blur.NORMAL) }, off)
        return Bitmap.createBitmap(art.width, art.height, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply {
                val p = Paint().apply { color = tone.halo(WidgetPlan.HALO) }
                repeat(halos) { drawBitmap(shade, off[0].toFloat(), off[1].toFloat(), p) }
                drawBitmap(art, 0f, 0f, null)
            }
        }
    }

    private fun split(a: RectF, n: Int, vertical: Boolean, gap: Float): List<RectF> = List(n) { i ->
        if (vertical) {
            val s = (a.height() - gap * (n - 1)) / n
            RectF(a.left, a.top + i * (s + gap), a.right, a.top + i * (s + gap) + s)
        } else {
            val s = (a.width() - gap * (n - 1)) / n
            RectF(a.left + i * (s + gap), a.top, a.left + i * (s + gap) + s, a.bottom)
        }
    }

    private fun level(c: Cell): Int = when {
        !c.live -> tone.ink(0x99)
        c.pct <= 10 -> tone.empty
        c.pct <= 20 -> tone.low
        else -> tone.good
    }

    private fun ink(c: Cell) = if (c.live) tone.ink else tone.ink(WidgetPlan.FADED)

    private fun text(size: Float, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textSize = size
        this.color = color
        setShadowLayer(1.6f, 0f, 0.5f, tone.halo(0x80))      // 배경화면이 비쳐도 읽히게 한다
    }

    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    /** 줄마다 그림, 숫자, 그 밑의 가는 막대. 첫 그림의 위와 마지막 막대의 아래를 area에 딱 맞춰 위아래 여백을 같게 한다 */
    private fun lines(c: Canvas, area: RectF, cells: List<WidgetCell>) {
        val n = cells.size
        val row = area.height() / n
        val bar = (area.height() * 0.045f).coerceIn(2.5f, 6f)
        // 100%에 충전 번개까지 붙으면 그림과 닿는다. 가장 넓은 줄이 들어가는 크기로 모든 줄을 맞춘다
        val widest = cells.maxOf { width(it.cell, 100f) } / 100f + 1.8f
        val size = min((row - bar) * 0.86f, area.width() * min(0.25f, 1f / widest))
        val pic = min(size * 1.35f, row - bar - size * 0.24f - 2f)
        val tall = pic + size * 0.24f + bar
        val step = if (n > 1) (area.height() - tall) / (n - 1) else 0f
        val top = if (n > 1) area.top else area.centerY() - tall / 2
        cells.forEachIndexed { i, w ->
            val y = top + i * step
            line(c, RectF(area.left, y, area.right, y + tall), w, size, pic, bar)
        }
    }

    private fun line(c: Canvas, r: RectF, w: WidgetCell, size: Float, pic: Float, bar: Float) {
        val mid = r.top + pic / 2
        val base = mid + size * CAP / 2
        when (w.mark) {
            WidgetPlan.CASE -> PodsArt.case(c, r.left, mid, pic * 0.88f, picture(w.cell))
            WidgetPlan.HEAD -> headphone(c, r.left + size * 0.44f, mid, size * 0.88f, ink(w.cell))
            else -> {
                PodsArt.bud(c, r.left + pic * PodsArt.BUD_W / 2, mid, pic, w.mark == "R", picture(w.cell))
                c.drawText(w.mark, r.left + pic * PodsArt.BUD_W + size * 0.14f, base, text(size * 0.62f, ink(w.cell)))
            }
        }
        number(c, w.cell, r.right, base, size, Paint.Align.RIGHT)
        val track = RectF(r.left, r.bottom - bar, r.right, r.bottom)
        c.drawRoundRect(track, bar / 2, bar / 2, fill(tone.ink(0x33)))
        if (w.cell.pct > 0) {
            track.right = track.left + maxOf(bar, track.width() * w.cell.pct / 100f)
            c.drawRoundRect(track, bar / 2, bar / 2, fill(level(w.cell)))
        }
    }

    /** 동그란 게이지와 그 밑의 숫자 */
    private fun gauge(c: Canvas, r: RectF, w: WidgetCell) {
        val size = (min(r.width() * 0.36f, r.height() * 0.24f)).coerceAtLeast(9f)
        val gap = size * 0.24f
        val dia = min(r.width() * 0.94f, r.height() - size * 0.78f - gap)
        val top = r.centerY() - (dia + gap + size * 0.78f) / 2
        val stroke = dia * 0.105f
        val ring = RectF(r.centerX() - dia / 2, top, r.centerX() + dia / 2, top + dia).apply { inset(stroke / 2, stroke / 2) }
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND; color = tone.ink(0x33) }
        c.drawOval(ring, pen)
        if (w.cell.pct > 0) c.drawArc(ring, -90f, 360f * w.cell.pct / 100f, false, pen.apply { color = level(w.cell) })
        inside(c, r.centerX(), top + dia / 2, dia, w)
        number(c, w.cell, r.centerX(), top + dia + gap + size * 0.74f, size, Paint.Align.CENTER)
    }

    /** 게이지 안의 그림. 이어폰은 기둥 옆 빈자리에 L, R을 작게 넣는다 */
    private fun inside(c: Canvas, x: Float, y: Float, dia: Float, w: WidgetCell) {
        when (w.mark) {
            WidgetPlan.CASE -> PodsArt.case(c, x - dia * 0.235f, y, dia * 0.47f, picture(w.cell))
            WidgetPlan.HEAD -> headphone(c, x, y, dia * 0.42f, ink(w.cell))
            else -> {
                val side = if (w.mark == "R") -1 else 1
                PodsArt.bud(c, x + side * dia * 0.035f, y, dia * 0.53f, w.mark == "R", picture(w.cell))
                val size = dia * 0.19f
                c.drawText(w.mark, x - side * dia * 0.135f, y + dia * 0.15f + size * CAP / 2, text(size, ink(w.cell)).apply { textAlign = Paint.Align.CENTER })
            }
        }
    }

    private fun picture(cell: Cell) = fill(ink(cell)).apply { setShadowLayer(1.6f, 0f, 0.5f, tone.halo(0x66)) }

    /** number가 차지할 폭 */
    private fun width(cell: Cell, size: Float): Float =
        (if (cell.charging) size * 0.52f else 0f) + text(size, 0).measureText(if (cell.pct < 0) "–" else "${cell.pct}") + if (cell.pct < 0) 0f else text(size * 0.68f, 0).measureText("%")

    /** 숫자와 작은 % 기호. 충전 중이면 앞에 번개를 붙인다 */
    private fun number(c: Canvas, cell: Cell, x: Float, base: Float, size: Float, align: Paint.Align) {
        val big = text(size, ink(cell))
        val small = text(size * 0.68f, ink(cell))
        val n = if (cell.pct < 0) "–" else "${cell.pct}"
        val sign = if (cell.pct < 0) "" else "%"
        val bolt = if (cell.charging) size * 0.52f else 0f
        val wide = width(cell, size)
        var at = if (align == Paint.Align.RIGHT) x - wide else x - wide / 2
        if (bolt > 0) {
            bolt(c, at, base - size * 0.74f, size * 0.42f, size * 0.78f)
            at += bolt
        }
        c.drawText(n, at, base, big)
        c.drawText(sign, at + big.measureText(n), base, small)
    }

    private fun bolt(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val p = Path().apply {
            moveTo(x + w * 0.62f, y); lineTo(x, y + h * 0.58f); lineTo(x + w * 0.42f, y + h * 0.58f)
            lineTo(x + w * 0.34f, y + h); lineTo(x + w, y + h * 0.40f); lineTo(x + w * 0.56f, y + h * 0.40f); close()
        }
        c.drawPath(p, fill(tone.low).apply { setShadowLayer(1.2f, 0f, 0.4f, tone.halo(0x66)) })
    }

    private fun headphone(c: Canvas, x: Float, y: Float, size: Float, color: Int) {
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = size * 0.11f; this.color = color
            setShadowLayer(1.2f, 0f, 0.4f, tone.halo(0x66))
        }
        c.drawArc(RectF(x - size * 0.40f, y - size * 0.40f, x + size * 0.40f, y + size * 0.40f), 180f, 180f, false, pen)
        for (s in listOf(-0.40f, 0.40f)) c.drawRoundRect(RectF(x + size * (s - 0.10f), y, x + size * (s + 0.10f), y + size * 0.36f), size * 0.08f, size * 0.08f, fill(color))
    }
}

/** 에어팟 그림. 높이(케이스는 폭)를 100으로 둔 도형이라 어떤 크기로 그려도 또렷하다 */
private object PodsArt {
    const val BUD_W = 0.74f     // 이어폰 그림의 높이에 견준 폭

    private fun oval(x: Float, y: Float, rx: Float, ry: Float, turn: Float = 0f) = Path().apply {
        addOval(x - rx, y - ry, x + rx, y + ry, Path.Direction.CW)
        transform(Matrix().apply { setRotate(turn, x, y) })
    }

    private fun box(l: Float, t: Float, r: Float, b: Float, round: Float) = Path().apply { addRoundRect(l, t, r, b, round, round, Path.Direction.CW) }

    /** 왼쪽 이어폰: 둥근 머리, 틈을 두고 붙은 고무팁, 곧은 기둥. 오른쪽은 이것을 뒤집어 쓴다 */
    private val left = oval(45.5f, 26.2f, 26.2f, 24.5f, -16f).apply {
        op(oval(13.3f, 37.2f, 13.2f, 19.2f, 24f), Path.Op.DIFFERENCE)
        op(box(50.5f, 23.5f, 71.2f, 100f, 10.35f), Path.Op.UNION)
        op(oval(13.3f, 37.2f, 9.8f, 15.8f, 24f), Path.Op.UNION)
    }

    /** 납작하고 둥근 케이스: 뚜껑 틈과 가운데 불빛을 뚫어 둔다 */
    private val shell = box(0f, 0f, 100f, 76f, 33f).apply {
        op(box(-1f, 26f, 101f, 30.4f, 0f), Path.Op.DIFFERENCE)
        op(oval(50f, 43f, 4.4f, 4.4f), Path.Op.DIFFERENCE)
    }

    /** x, y는 그림의 가운데 */
    fun bud(c: Canvas, x: Float, y: Float, height: Float, right: Boolean, p: Paint) = put(c, left, p, Matrix().apply {
        setTranslate(-50f * BUD_W, -50f)
        postScale((if (right) -1 else 1) * height / 100f, height / 100f)
        postTranslate(x, y)
    })

    /** x는 왼쪽 끝, y는 세로 가운데 */
    fun case(c: Canvas, x: Float, y: Float, width: Float, p: Paint) = put(c, shell, p, Matrix().apply {
        setTranslate(0f, -38f)
        postScale(width / 100f, width / 100f)
        postTranslate(x, y)
    })

    private fun put(c: Canvas, shape: Path, p: Paint, m: Matrix) = c.drawPath(Path(shape).apply { transform(m) }, p)
}

/** 홈 화면이 부르는 입구. 크기를 바꾸면 그 크기에 맞게 다시 그린다 */
open class PodsWidgetProvider(private val wide: Boolean) : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, m: AppWidgetManager, ids: IntArray) = ids.forEach { PodsWidget.draw(ctx, m, it, wide) }

    override fun onAppWidgetOptionsChanged(ctx: Context, m: AppWidgetManager, id: Int, o: Bundle) = PodsWidget.draw(ctx, m, id, wide)
}

class SmallWidget : PodsWidgetProvider(false)
class WideWidget : PodsWidgetProvider(true)
