package com.bctool.airpods

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 앱의 단 하나뿐인 화면. 화면은 처음에 한 번만 만들고, 상태가 바뀌면 글자와 보임만 바꾼다
 * (다시 만들면 스크롤이 튀고 열린 선택창이 닫힌다).
 */
class MainActivity : Activity() {

    private companion object {
        const val REQ_PERM = 100
        const val PKG_CHATGPT = "com.openai.chatgpt"
        const val PKG_PERPLEXITY = "ai.perplexity.app.android"
        const val CUSTOM = "*custom*"
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var kit: UiKit
    private val handler = Handler(Looper.getMainLooper())
    private val listener: (UiState) -> Unit = { render(it) }
    private val tick = object : Runnable {
        override fun run() {
            refreshSetup()
            renderLog()
            handler.postDelayed(this, 1000L)
        }
    }

    private var askedAt = 0L
    private var lastBtAccess: Boolean? = null
    private var optionalOpen = false
    private var advancedOpen = false
    private var customApp = false
    private var ancShown: List<Int> = emptyList()

    // 배터리
    private lateinit var tvConn: TextView
    private lateinit var tvName: TextView
    private lateinit var tvModel: TextView
    private lateinit var cellRow: LinearLayout
    private lateinit var leftCell: CellView
    private lateinit var rightCell: CellView
    private lateinit var caseCell: CellView
    private lateinit var singleCell: CellView
    private lateinit var tvWorn: TextView
    private lateinit var tvSource: TextView
    private lateinit var tvPodsNote: TextView
    private lateinit var tvDeviceNote: TextView
    private lateinit var btnBtSettings: Button

    // 설정 점검
    private lateinit var setupCard: LinearLayout
    private lateinit var tvSetupTitle: TextView
    private lateinit var needPerm: NeedRow
    private lateinit var needListener: NeedRow
    private lateinit var needOverlay: NeedRow
    private lateinit var btnOptional: Button
    private lateinit var optionalBox: LinearLayout
    private lateinit var optBattery: NeedRow
    private lateinit var optAccess: NeedRow

    // 소음 모드
    private lateinit var ancCard: LinearLayout
    private lateinit var tvAncNow: TextView
    private lateinit var ancGrid: LinearLayout
    private lateinit var tvAncNote: TextView
    private val ancButtons = HashMap<Int, Button>()

    // 버튼
    private lateinit var tvButtonState: TextView
    private lateinit var tvLastPress: TextView
    private lateinit var swRelay: Switch
    private lateinit var press1: Picker
    private lateinit var press2: Picker
    private lateinit var press3: Picker
    private lateinit var swLongPress: Switch
    private lateinit var tvLongPress: TextView

    // AI
    private lateinit var aiMethod: Picker
    private lateinit var appBox: LinearLayout
    private lateinit var appPicker: Picker
    private lateinit var etPackage: EditText
    private lateinit var tvAppState: TextView
    private lateinit var swMic: Switch
    private lateinit var tvLastAi: TextView
    private lateinit var tvLastMic: TextView

    // 귀 감지
    private lateinit var swEar: Switch
    private lateinit var tvEarNote: TextView

    // 위젯
    private val widgetViews = ArrayList<Pair<View, Boolean>>()      // 미리 보기 둘. 뒤의 값은 넓은 것인지
    private lateinit var look: WidgetLook

    // 고급
    private lateinit var btnAdvanced: Button
    private lateinit var advancedBox: LinearLayout
    private lateinit var swAap: Switch
    private lateinit var tvAapNote: TextView
    private lateinit var claimBox: LinearLayout
    private lateinit var swClaim: Switch
    private lateinit var targetPicker: Picker
    private lateinit var tvTargetNote: TextView
    private lateinit var swSwap: Switch

    // 문제 확인
    private lateinit var btnCapture: Button
    private lateinit var tvCapture: TextView
    private lateinit var tvLog: TextView

    // ---------------- 생명주기 ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.prepare(this)
        prefs = Prefs.of(this)
        kit = UiKit(this)
        optionalOpen = savedInstanceState?.getBoolean("optional") ?: false
        advancedOpen = savedInstanceState?.getBoolean("advanced") ?: false
        customApp = savedInstanceState?.getBoolean("customApp") ?: false
        askedAt = savedInstanceState?.getLong("askedAt") ?: 0L
        window.statusBarColor = Palette.BG
        window.navigationBarColor = Palette.BG
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContentView(buildScreen())
    }

    override fun onResume() {
        super.onResume()
        Cmd.send(this)
        syncControls()
        Hub.listen(listener)
        handler.post(tick)
    }

    override fun onPause() {
        Hub.unlisten(listener)
        handler.removeCallbacks(tick)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("optional", optionalOpen)
        outState.putBoolean("advanced", advancedOpen)
        outState.putBoolean("customApp", customApp)
        outState.putLong("askedAt", askedAt)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERM) return
        // 서비스는 곧이어 불리는 onResume이 켠다
        refreshSetup()
        val elapsed = SystemClock.elapsedRealtime() - askedAt
        val skipped = permissions.indices.any {
            UiText.dialogSkipped(
                grantResults.getOrNull(it) == PackageManager.PERMISSION_DENIED,
                shouldShowRequestPermissionRationale(permissions[it]),
                elapsed
            )
        }
        if (skipped) {
            toast("권한 창이 뜨지 않아 앱 정보를 엽니다. '권한'에서 허용해 주세요")
            open(appDetails())
        }
    }

    // ---------------- 화면 만들기 (한 번만) ----------------

    private fun buildScreen(): View {
        val scroll = ScrollView(this).apply {
            id = android.R.id.list      // 번호가 있어야 화면이 다시 만들어져도 보던 자리로 돌아온다
            setBackgroundColor(Palette.BG)
            isFillViewport = true
        }
        val root = kit.column().apply {
            setPadding(kit.dp(16), kit.dp(16), kit.dp(16), kit.dp(24))
            // 입력칸이 처음부터 초점을 잡아 자판이 올라오는 것을 막는다
            isFocusableInTouchMode = true
        }
        scroll.addView(root)
        applyInsets(scroll)

        kit.text(root, "AirPods Universal Ctrl", 22f, Palette.TEXT, bold = true)
        kit.text(root, "BC v" + Hub.version(this), 13f, Palette.DIM).setPadding(0, 0, 0, kit.dp(10))

        buildBatteryCard(root)
        buildSetupCard(root)
        buildAncCard(root)
        buildButtonCard(root)
        buildAiCard(root)
        buildEarCard(root)
        buildWidgetCard(root)
        buildAdvancedCard(root)
        buildCheckCard(root)
        return scroll
    }

    /** 가장자리까지 그리는 폰에서 상태 막대·아래 막대·자판에 가리지 않게 한다 */
    private fun applyInsets(view: View) {
        view.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                v.setPadding(i.left, i.top, i.right, i.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom
                )
            }
            insets
        }
    }

    private fun buildBatteryCard(root: LinearLayout) {
        val card = kit.card(root)
        tvConn = kit.text(card, size = 14f, bold = true)
        tvName = kit.text(card, size = 19f, color = Palette.TEXT, bold = true)
        tvModel = kit.text(card, size = 13f, color = Palette.DIM)
        cellRow = kit.row()
        leftCell = CellView(cellRow, "왼쪽")
        rightCell = CellView(cellRow, "오른쪽")
        caseCell = CellView(cellRow, "케이스")
        card.addView(cellRow, kit.full(top = 10, bottom = 4))
        singleCell = CellView(card, "배터리", inRow = false)
        tvWorn = kit.text(card, size = 14f)
        tvSource = kit.text(card, size = 13f, color = Palette.DIM)
        tvPodsNote = kit.text(card, size = 13f)
        tvDeviceNote = kit.text(card, size = 14f, color = Palette.TEXT)
        btnBtSettings = kit.button(card, "블루투스 설정 열기", filled = true) {
            open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
    }

    private fun buildSetupCard(root: LinearLayout) {
        setupCard = kit.card(root)
        tvSetupTitle = kit.text(setupCard, size = 16f, bold = true)
        // 막힘을 푸는 안내에 적는 이름은 설정 화면에 실제로 보이는 이름이어야 한다
        val label = applicationInfo.loadLabel(packageManager).toString()

        val permName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "① 근처 기기·알림 권한" else "① 위치·알림 권한"
        needPerm = NeedRow(setupCard, permName, "에어팟을 찾고 상태 알림을 보여 주려면 필요합니다.")
        needPerm.button("권한 허용하기") { askPermissions() }

        needListener = NeedRow(setupCard, "② 알림 접근", "음악 앱을 재생·멈춤하려면 필요합니다. 알림 내용은 읽지 않습니다.")
        needListener.button("알림 접근 켜기") { openListenerSettings() }
        kit.text(
            needListener.box,
            "'제한된 설정'이라며 막히면: 설정 → 애플리케이션 → $label → 오른쪽 위 ⋮ → 제한된 설정 허용. 그다음 다시 켜 주세요. " +
                "⋮ 는 한 번 막힌 뒤에 나타납니다.",
            13f, Palette.SUB
        )
        kit.button(needListener.box, "앱 정보 열기 (⋮ 가 있는 곳)") { open(appDetails()) }

        needOverlay = NeedRow(setupCard, "③ 다른 앱 위에 표시", "화면이 꺼져 있을 때 AI를 띄우려면 필요합니다.")
        needOverlay.button("다른 앱 위에 표시 켜기") {
            open(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            )
        }
        kit.text(needOverlay.box, "목록이 나오면 '$label'을 골라 켜세요. 여기도 막히면 ②의 방법으로 푸세요.", 13f, Palette.SUB)

        btnOptional = kit.button(setupCard, "") {
            optionalOpen = !optionalOpen
            refreshSetup()
        }
        optionalBox = kit.column()
        setupCard.addView(optionalBox, kit.full())
        optBattery = NeedRow(optionalBox, "배터리 사용 제한 풀기", "폰이 앱을 자주 끄면 '제한 없음'으로 바꿔 주세요.")
        optBattery.button("배터리 설정 열기") {
            open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetails())
        }
        optAccess = NeedRow(optionalBox, "접근성", "③을 켤 수 없을 때 대신 쓰는 길입니다. 화면 내용은 읽지 않습니다.")
        optAccess.button("접근성 설정 열기") { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    }

    private fun buildAncCard(root: LinearLayout) {
        ancCard = kit.card(root)
        kit.title(ancCard, "소음 모드")
        tvAncNow = kit.text(ancCard, size = 14f, color = Palette.TEXT)
        ancGrid = kit.column()
        ancCard.addView(ancGrid, kit.full())
        for (mode in 1..4) {
            ancButtons[mode] = kit.button(null, UiText.ancName(mode)) { send(Cmd.ANC, mode) }
        }
        tvAncNote = kit.text(ancCard, size = 13f, color = Palette.WARN)
        ancCard.visibility = View.GONE
    }

    private fun buildButtonCard(root: LinearLayout) {
        val card = kit.card(root)
        kit.title(card, "에어팟 버튼")
        tvButtonState = kit.text(card, size = 14f, color = Palette.TEXT, bold = true)
        tvLastPress = kit.text(card, size = 13f, color = Palette.DIM)
        swRelay = kit.toggle(card, "버튼 기능 사용") { saveSwitch(Prefs.RELAY, true, it) }
        press1 = pressPicker(card, "한 번 누르기", Prefs.PRESS1)
        press2 = pressPicker(card, "두 번 누르기", Prefs.PRESS2)
        press3 = pressPicker(card, "세 번 누르기", Prefs.PRESS3)
        swLongPress = kit.toggle(card, "길게 누르기도 이 앱이 받기") { setLongPress(it) }
        tvLongPress = kit.text(card, size = 13f)
    }

    private fun pressPicker(card: LinearLayout, label: String, key: String): Picker {
        kit.text(card, label, 13f).setPadding(0, kit.dp(8), 0, 0)
        return Picker(this, kit, card) { save { putString(key, it) } }
    }

    private fun buildAiCard(root: LinearLayout) {
        val card = kit.card(root)
        kit.title(card, "AI 부르기")
        kit.text(card, "부르는 방법", 13f)
        aiMethod = Picker(this, kit, card) {
            save { putString(Prefs.AI_METHOD, it) }
            syncApp()
        }

        appBox = kit.column()
        card.addView(appBox, kit.full())
        kit.text(appBox, "열 앱", 13f)
        appPicker = Picker(this, kit, appBox) { choice ->
            customApp = choice == CUSTOM
            if (!customApp) save { putString(Prefs.AI_PACKAGE, choice) }
            syncApp()
        }
        etPackage = EditText(this).apply {
            hint = "패키지 이름 (예: com.example.app)"
            setTextColor(Palette.TEXT)
            setHintTextColor(Palette.DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = kit.rounded(Palette.FIELD, 8, Palette.LINE)
            minHeight = kit.dp(48)
            setPadding(kit.dp(12), kit.dp(8), kit.dp(12), kit.dp(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val typed = s?.toString()?.trim().orEmpty()
                    if (!customApp || typed == savedPackage()) return
                    prefs.edit().putString(Prefs.AI_PACKAGE, typed).apply()
                    showAppState()
                }
            })
        }
        appBox.addView(etPackage, kit.full(top = 4))
        tvAppState = kit.text(appBox, size = 13f)

        swMic = kit.toggle(card, "AI가 에어팟 마이크로 듣기") { saveSwitch(Prefs.AI_MIC, true, it) }
        kit.text(card, "AI가 듣는 동안만 에어팟 마이크를 켭니다. 이때 음악은 잠깐 멈춥니다. 소리가 이상해지면 끄세요.", 13f, Palette.DIM)
        kit.button(card, "지금 시험", filled = true) { AssistRouterActivity.test(this, null) }
        tvLastAi = kit.text(card, size = 13f)
        tvLastMic = kit.text(card, size = 13f)
    }

    private fun buildEarCard(root: LinearLayout) {
        val card = kit.card(root)
        kit.title(card, "귀 감지")
        swEar = kit.toggle(card, "귀에서 빼면 멈추고 다시 끼면 재생") { saveSwitch(Prefs.EAR, true, it) }
        tvEarNote = kit.text(card, "전용 채널이 연결됐을 때만 동작합니다.", 13f, Palette.WARN)
    }

    private fun buildWidgetCard(root: LinearLayout) {
        val card = kit.card(root)
        kit.title(card, "홈 화면 위젯")
        // 얼마나 비치는지 보이도록 배경화면처럼 색이 있는 바탕에 올린다
        val stage = kit.row().apply {
            gravity = Gravity.CENTER
            setPadding(kit.dp(12), kit.dp(18), kit.dp(12), kit.dp(18))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF7DD3FC.toInt(), 0xFF6366F1.toInt(), 0xFFF472B6.toInt()))
                .apply { cornerRadius = kit.dp(12).toFloat() }
        }
        for (wide in listOf(false, true)) {
            val v = layoutInflater.inflate(R.layout.widget, stage, false)
            val size = PodsWidget.usual(wide)
            stage.addView(v, LinearLayout.LayoutParams(kit.dp(size.width.toInt()), kit.dp(size.height.toInt())).apply { if (wide) leftMargin = kit.dp(14) })
            widgetViews.add(v to wide)
        }
        card.addView(stage, kit.full(top = 4, bottom = 4))
        val pair = kit.row()
        for ((i, name) in listOf("1×1 놓기", "2×1 놓기").withIndex()) {
            pair.addView(kit.button(null, name, filled = true) { placeWidget(i == 1) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = kit.dp(8) })
        }
        card.addView(pair, kit.full(top = 8))
        look = WidgetLook(this, kit, card) { renderWidget() }
        kit.text(card, "놓은 위젯을 길게 누르면 크기를 바꾸거나, '설정'에서 배경과 투명도를 바꿀 수 있습니다. 흐린 숫자는 지금 값이 아니라 마지막으로 받은 값입니다.", 13f, Palette.DIM)
    }

    /** 폰의 홈 화면이 받아 주면 바로 놓고, 아니면 어디서 찾는지 알려 준다 */
    private fun placeWidget(wide: Boolean) {
        val kind = ComponentName(this, if (wide) WideWidget::class.java else SmallWidget::class.java)
        val ok = AppWidgetManager.getInstance(this)?.let { it.isRequestPinAppWidgetSupported && it.requestPinAppWidget(kind, null, null) } ?: false
        if (!ok) toast("홈 화면 빈 곳을 길게 눌러 '위젯'에서 이 앱을 찾아 주세요")
    }

    private fun buildAdvancedCard(root: LinearLayout) {
        val card = kit.card(root)
        btnAdvanced = kit.button(card, "") {
            advancedOpen = !advancedOpen
            syncFolds()
            if (advancedOpen) syncTargets()
        }
        advancedBox = kit.column()
        card.addView(advancedBox, kit.full(top = 6))

        swAap = kit.toggle(advancedBox, "에어팟 전용 채널 사용") { saveSwitch(Prefs.AAP, true, it) }
        tvAapNote = kit.text(advancedBox, size = 13f)
        kit.button(advancedBox, "전용 채널 다시 연결") { send(Cmd.AAP_RETRY, done = "다시 연결합니다") }

        claimBox = kit.column()
        advancedBox.addView(claimBox, kit.full(top = 8))
        swClaim = kit.toggle(claimBox, "두 번 누르기를 직접 받기") { saveSwitch(Prefs.CLAIM, false, it) }
        kit.text(claimBox, "주의: 앱이 강제 종료되면 두 번 누르기가 안 될 수 있습니다.", 13f, Palette.WARN)

        kit.text(advancedBox, "내 에어팟 고르기", 13f).setPadding(0, kit.dp(10), 0, 0)
        targetPicker = Picker(this, kit, advancedBox) { save { putString(Prefs.TARGET, it) } }
        tvTargetNote = kit.text(advancedBox, size = 13f, color = Palette.WARN)

        swSwap = kit.toggle(advancedBox, "근처 신호의 좌우 바꾸기") { saveSwitch(Prefs.SWAP, false, it) }
        kit.button(advancedBox, "버튼 다시 잡기") { send(Cmd.GRAB, done = "버튼을 다시 잡습니다") }
        kit.button(advancedBox, "근처 신호 다시 학습") { send(Cmd.RELEARN, done = "다시 학습합니다. 케이스를 폰 옆에서 열어 주세요") }
    }

    private fun buildCheckCard(root: LinearLayout) {
        val card = kit.card(root)
        kit.title(card, "문제 확인")
        tvCapture = kit.text(card, size = 13f)
        btnCapture = kit.button(card, "60초 기록", filled = true) { send(Cmd.CAPTURE) }
        kit.button(card, "진단 복사") { copyDiag() }
        kit.text(card, "최근 기록 (위가 최신)", 13f, Palette.DIM).setPadding(0, kit.dp(10), 0, kit.dp(2))
        tvLog = kit.text(card, size = 11f, color = Palette.SUB).apply { typeface = Typeface.MONOSPACE }
    }

    // ---------------- 작은 묶음 ----------------

    /** 배터리 한 칸: 이름, 큰 숫자, 충전·시각, 착용 */
    private inner class CellView(parent: LinearLayout, name: String, inRow: Boolean = true) {
        val box = kit.column()
        private val value: TextView
        private val note: TextView
        val wear: TextView

        init {
            fun center(size: Float, color: Int) =
                kit.text(box, size = size, color = color).apply { gravity = Gravity.CENTER_HORIZONTAL }
            center(13f, Palette.SUB).text = name
            // 좁은 칸에서 큰 글자 설정이어도 "100%"가 잘리지 않게 크기를 스스로 줄인다
            value = TextView(this@MainActivity).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                typeface = Typeface.DEFAULT_BOLD
                setAutoSizeTextTypeUniformWithConfiguration(12, 32, 1, TypedValue.COMPLEX_UNIT_SP)
            }
            box.addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, kit.dp(48)))
            note = center(13f, Palette.DIM)
            wear = center(13f, Palette.SUB)
            val lp = if (inRow) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) else kit.full(top = 8)
            parent.addView(box, lp)
        }

        fun show(c: Cell, wearText: String) {
            value.put(UiText.pct(c))
            value.setTextColor(if (c.live && c.pct >= 0) Palette.TEXT else Palette.DIM)
            note.showText(UiText.cellNote(c, System.currentTimeMillis()))
            wear.showText(wearText)
        }
    }

    /** 켜야 할 설정 한 가지 */
    private inner class NeedRow(parent: LinearLayout, private val name: String, why: String) {
        val box = kit.column()
        private val head: TextView
        private var action: Button? = null

        init {
            head = kit.text(box, name, 15f, Palette.TEXT, bold = true)
            kit.text(box, why, 13f, Palette.SUB)
            parent.addView(box, kit.full(top = 12))
        }

        fun button(label: String, onClick: () -> Unit) {
            action = kit.button(box, label, filled = true, onClick = onClick)
        }

        fun label(text: String) {
            action?.put(text)
        }

        /** 선택 설정은 켜진 뒤에도 보이므로 상태를 글로 적는다 */
        fun state(on: Boolean) {
            head.put(name + if (on) "  ✓ 켜짐" else "  · 꺼짐")
            action?.let { kit.setFilled(it, false) }
        }
    }

    // ---------------- 그리기 ----------------

    private fun render(s: UiState) {
        val bt = Access.bluetooth(this)
        renderBattery(s, bt)
        renderAnc(s.anc)

        tvButtonState.put(
            "지금: " + when {
                !bt -> "권한이 없어 버튼을 잡지 않습니다"
                s.button.isNotBlank() -> s.button
                !s.running -> "서비스가 꺼져 있습니다"
                else -> "확인 중"
            }
        )
        tvLastPress.put("최근 누름: ${s.lastPress}")
        tvLastAi.put("최근 결과: ${s.lastAi}")
        tvLastMic.put("마이크: ${s.lastMic}")

        tvEarNote.show(!s.aapReady)
        tvAapNote.put("상태: " + s.aapNote.ifBlank { if (s.aapReady) "연결됨" else "연결 안 됨" })
        claimBox.show(s.claimable)

        renderCapture(s.capture)
        renderWidget()
    }

    private fun renderWidget() {
        val cells = PodsWidget.cells(this)
        for ((v, wide) in widgetViews) {
            val size = PodsWidget.usual(wide)
            v.contentDescription = WidgetPlan.spoken(cells)
            v.findViewById<ImageView>(R.id.widget_draw).setImageBitmap(WidgetArt.bitmap(this, cells, size.width, size.height))
            v.findViewById<ImageView>(R.id.widget_glass).apply { setColorFilter(PodsWidget.tone(this@MainActivity).glass); imageAlpha = PodsWidget.glassAlpha(this@MainActivity) }
            v.findViewById<View>(R.id.widget_edge).show(PodsWidget.glassAlpha(this) > 0)
        }
    }

    private fun renderBattery(s: UiState, bt: Boolean) {
        val connected = s.device != null
        val p = s.pods
        when {
            !bt -> tvConn.paint("⚠ 권한이 필요합니다", Palette.WARN)
            connected -> tvConn.paint("● 에어팟 연결됨", Palette.OK)
            else -> tvConn.paint("○ 에어팟 연결 안 됨", Palette.WARN)
        }
        tvName.showText(s.device.orEmpty())
        tvModel.showText(p.model)

        val numbers = connected || UiText.hasBattery(p)
        val single = p.single
        cellRow.show(numbers && single == null)
        singleCell.box.show(numbers && single != null)
        if (single != null) {
            singleCell.show(single, if (connected) UiText.singleWear(p) else "")
        } else {
            // 좌우를 아직 모르면 칸마다 "착용 모름"을 적는 대신 아래에 개수 한 줄을 적는다
            val perSide = connected && UiText.wornSummary(p).isEmpty()
            leftCell.show(p.left, if (perSide) UiText.wear(p.leftIn) else "")
            rightCell.show(p.right, if (perSide) UiText.wear(p.rightIn) else "")
            caseCell.show(p.case, "")
        }
        tvWorn.showText(if (connected) UiText.wornSummary(p) else "")
        tvSource.showText(if (numbers) "출처: ${p.src.label}" else "")
        tvPodsNote.showText(s.podsNote)
        tvDeviceNote.showText(
            when {
                !bt -> "권한이 없어 에어팟을 확인할 수 없습니다. 아래 ①을 눌러 주세요."
                s.deviceNote.isNotBlank() -> s.deviceNote
                connected -> ""
                !s.running -> "서비스를 켜는 중입니다."
                else -> "폰에 에어팟을 연결해 주세요."
            }
        )
        btnBtSettings.show(!connected && bt)
    }

    private fun renderAnc(a: Anc) {
        val allowed = a.allowed.filter { it in ancButtons }.sorted()
        ancCard.show(allowed.isNotEmpty())
        if (allowed.isEmpty()) return
        if (allowed != ancShown) {
            ancShown = allowed
            ancGrid.removeAllViews()
            for (pair in allowed.chunked(2)) {
                val line = kit.row()
                for ((i, mode) in pair.withIndex()) {
                    val b = ancButtons.getValue(mode)
                    (b.parent as? ViewGroup)?.removeView(b)
                    line.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (i > 0) leftMargin = kit.dp(8)
                    })
                }
                ancGrid.addView(line, kit.full(top = 8))
            }
        }
        for (mode in allowed) {
            val b = ancButtons.getValue(mode)
            val on = a.mode == mode
            b.put((if (on) "✓ " else "") + UiText.ancName(mode))
            if (b.tag != on) {
                b.tag = on
                kit.setFilled(b, on)
            }
            b.isEnabled = !a.busy
        }
        tvAncNow.put(if (a.busy) "바꾸는 중…" else "지금: ${UiText.ancName(a.mode)}")
        tvAncNote.showText(a.note)
    }

    private fun renderCapture(left: Int) {
        btnCapture.put(if (left > 0) "기록 중… ${left}초 남음" else "60초 기록")
        btnCapture.isEnabled = left <= 0
        tvCapture.put(
            when {
                left > 0 -> "지금 문제가 되는 동작을 다시 해 보세요."
                Hub.captureText.isNotEmpty() -> "✓ 기록이 끝났습니다. '진단 복사'를 눌러 보내 주세요."
                else -> "안 되는 것이 있으면 '60초 기록'을 누르고 다시 해 본 뒤 '진단 복사'를 누르세요."
            }
        )
    }

    private fun renderLog() {
        tvLog.put(Hub.logText(12).ifEmpty { "아직 기록이 없습니다." })
        renderCapture(Hub.ui.capture)
    }

    /** 설정 화면에서 돌아온 것은 알림이 없으므로 직접 다시 본다 */
    private fun refreshSetup() {
        val bt = Access.bluetooth(this)
        val notify = Access.notifications(this)
        val permOk = bt && notify
        val listenerOk = Access.listener(this)
        val overlayOk = Access.overlay(this)

        if (lastBtAccess != bt) {
            val first = lastBtAccess == null
            lastBtAccess = bt
            if (!first) {
                Cmd.send(this)
                syncTargets()
                render(Hub.ui)
            }
        }

        needPerm.box.show(!permOk)
        needPerm.label(if (bt) "알림 허용하기" else "권한 허용하기")
        needListener.box.show(!listenerOk)
        needOverlay.box.show(!overlayOk)

        val missing = listOf(permOk, listenerOk, overlayOk).count { !it }
        if (missing == 0) {
            tvSetupTitle.paint("✓ 필수 설정 완료", Palette.OK)
        } else {
            tvSetupTitle.paint("⚠ 먼저 켜 주세요 (${missing}개 남음)", Palette.WARN)
        }
        if (setupCard.tag != (missing == 0)) {
            setupCard.tag = missing == 0
            setupCard.background =
                if (missing == 0) kit.rounded(Palette.CARD, 14) else kit.rounded(Palette.WARN_BG, 14, Palette.WARN_LINE, 2)
        }

        optBattery.state(Access.battery(this))
        optAccess.state(Access.accessibility())
        syncFolds()
        syncLongPress()
    }

    private fun syncFolds() {
        btnOptional.put(if (optionalOpen) "선택 설정 접기 ▲" else "선택 설정 보기 ▼")
        optionalBox.show(optionalOpen)
        btnAdvanced.put(if (advancedOpen) "고급 설정 접기 ▲" else "고급 설정 보기 ▼")
        advancedBox.show(advancedOpen)
    }

    // ---------------- 저장값 ↔ 화면 ----------------

    private fun syncControls() {
        swRelay.isChecked = prefs.getBoolean(Prefs.RELAY, true)
        swMic.isChecked = prefs.getBoolean(Prefs.AI_MIC, true)
        swEar.isChecked = prefs.getBoolean(Prefs.EAR, true)
        swAap.isChecked = prefs.getBoolean(Prefs.AAP, true)
        swClaim.isChecked = prefs.getBoolean(Prefs.CLAIM, false)
        swSwap.isChecked = prefs.getBoolean(Prefs.SWAP, false)
        look.sync()
        press1.set(UiText.ACTIONS, prefs.getString(Prefs.PRESS1, null) ?: AirPodsPacketCore.ACT_PLAY_PAUSE)
        press2.set(UiText.ACTIONS, prefs.getString(Prefs.PRESS2, null) ?: AirPodsPacketCore.ACT_AI_ASSIST)
        press3.set(UiText.ACTIONS, prefs.getString(Prefs.PRESS3, null) ?: AirPodsPacketCore.ACT_NEXT_TRACK)
        aiMethod.set(AiLauncher.choices(this), AiLauncher.valid(prefs.getString(Prefs.AI_METHOD, null)))
        syncApp()
        syncTargets()
    }

    private fun savedPackage(): String = prefs.getString(Prefs.AI_PACKAGE, null) ?: AiLauncher.GEMINI_APP

    private fun installed(pkg: String): Boolean = packageManager.getLaunchIntentForPackage(pkg) != null

    private fun syncApp() {
        val method = AiLauncher.valid(prefs.getString(Prefs.AI_METHOD, null))
        appBox.show(method == AiLauncher.APP)

        val presets = listOf(AiLauncher.GEMINI_APP to "Gemini", PKG_CHATGPT to "ChatGPT", PKG_PERPLEXITY to "Perplexity")
        val items = presets.map { (pkg, name) -> pkg to if (installed(pkg)) name else "$name (설치 안 됨)" } +
            (CUSTOM to "직접 입력")
        val saved = savedPackage()
        if (presets.none { it.first == saved }) customApp = true
        appPicker.set(items, if (customApp) CUSTOM else saved)
        etPackage.show(customApp)
        if (customApp && etPackage.text.toString().trim() != saved) etPackage.setText(saved)
        showAppState()
    }

    private fun showAppState() {
        val pkg = savedPackage()
        when {
            pkg.isBlank() -> tvAppState.paint("패키지 이름을 적어 주세요. 비워 두면 Gemini를 엽니다.", Palette.WARN)
            installed(pkg) -> tvAppState.paint("✓ 이 폰에 설치돼 있습니다.", Palette.OK)
            customApp -> tvAppState.paint("⚠ 앱을 찾지 못했습니다. 이름을 확인해 주세요.", Palette.WARN)
            else -> tvAppState.paint("⚠ 이 폰에 설치돼 있지 않습니다.", Palette.WARN)
        }
    }

    @SuppressLint("MissingPermission")
    private fun syncTargets() {
        val saved = prefs.getString(Prefs.TARGET, "").orEmpty()
        val items = mutableListOf("" to "자동으로 찾기")
        var note = ""
        val needPermission = "근처 기기 권한을 허용하면 목록이 보입니다."
        if (!Access.bluetooth(this)) {
            note = needPermission
        } else try {
            val devices = getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()
            devices.map { it.address to (it.name ?: "이름 없음") }
                .sortedWith(compareBy<Pair<String, String>> { !it.second.contains("airpods", ignoreCase = true) }.thenBy { it.second })
                .forEach { (address, name) -> items.add(address to "$name (${Hub.mask(address)})") }
            if (devices.isEmpty()) note = "등록된 블루투스 기기가 없습니다."
        } catch (e: SecurityException) {
            Hub.log("화면", "블루투스 목록을 읽지 못함: ${e.javaClass.simpleName}")
            note = needPermission
        }
        if (saved.isNotEmpty() && items.none { it.first == saved }) {
            items.add(saved to "저장해 둔 기기 (${Hub.mask(saved)})")
        }
        targetPicker.set(items, saved)
        tvTargetNote.showText(note)
    }

    /** 서비스가 새 설정을 바로 읽도록 알린다 */
    private fun save(change: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply { change() }.apply()
        Cmd.send(this)
    }

    private fun saveSwitch(key: String, default: Boolean, on: Boolean) {
        // 코드로 맞춘 것은 저장값과 같으므로 여기서 걸러진다
        if (prefs.getBoolean(key, default) != on) save { putBoolean(key, on) }
    }

    /**
     * 길게 누르기 연결이 앱 설정 파일에 없으면 null.
     * 없는 항목은 읽을 때는 조용히 넘어가고 바꿀 때 앱이 죽으므로, 있는지부터 확인한다.
     */
    private fun longPressOn(): Boolean? = try {
        packageManager.getActivityInfo(
            ComponentName(packageName, "com.bctool.airpods.LongPressEntry"),
            PackageManager.MATCH_DISABLED_COMPONENTS
        )
        LongPress.isOn(this)
    } catch (e: PackageManager.NameNotFoundException) {
        // 1초마다 다시 보므로 처음 한 번만 적는다
        if (swLongPress.isEnabled) Hub.log("화면", "길게 누르기 항목이 이 판에 없음")
        null
    }

    private fun syncLongPress() {
        val on = longPressOn()
        swLongPress.isEnabled = on != null
        swLongPress.isChecked = on == true
        tvLongPress.showText(
            when (on) {
                null -> "이 판에서는 길게 누르기를 쓸 수 없습니다."
                true -> "켜짐: 에어팟을 길게 누르면 뜨는 선택창에서 이 앱을 고르고 '항상'을 누르세요. 위의 '부르는 방법'으로 열립니다."
                false -> "끄면 폰이 구글 비서(Gemini나 어시스턴트)를 직접 부릅니다. 잠긴 화면에서도 됩니다. 처음 뜨는 선택창에서 'Google'과 '항상'을 고르세요. " +
                    "(에어팟에서 길게 누르기가 'Siri'인 쪽만 됩니다)"
            }
        )
    }

    private fun setLongPress(on: Boolean) {
        val now = longPressOn() ?: return
        if (on == now) return
        try {
            LongPress.set(this, on)
        } catch (e: RuntimeException) {
            // 권한 거절이나 없는 항목. 어느 쪽이든 앱이 죽으면 안 된다
            Hub.log("화면", "길게 누르기 설정 실패: ${e.javaClass.simpleName} ${e.message}")
            toast("길게 누르기를 바꾸지 못했습니다")
            syncLongPress()
            return
        }
        syncLongPress()
        if (on) {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("길게 누르기를 켰습니다")
                .setMessage("에어팟을 길게 누르면 선택창이 한 번 뜹니다. 이 앱을 고르고 '항상'을 누르세요.\n\nGemini를 쓰려면 이 기능을 끄는 편이 낫습니다. 그러면 폰이 구글 비서를 직접 부릅니다.")
                .setPositiveButton("알겠습니다", null)
                .show()
        }
    }

    // ---------------- 동작 ----------------

    private fun send(action: String, value: Int = 0, done: String? = null) {
        when {
            !Access.bluetooth(this) -> toast("먼저 ① 권한을 허용해 주세요")
            !Cmd.send(this, action, value) -> toast("서비스를 켜지 못했습니다. 아래 최근 기록을 확인해 주세요")
            done != null -> toast(done)
        }
    }

    private fun askPermissions() {
        val wanted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            mutableListOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            askedAt = SystemClock.elapsedRealtime()
            requestPermissions(missing.toTypedArray(), REQ_PERM)
        } else if (!Access.notifications(this)) {
            open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName), appDetails())
        }
    }

    private fun openListenerSettings() {
        val list = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val mine = ComponentName(this, MediaListenerService::class.java).flattenToString()
            val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, mine)
            open(detail, list)
        } else {
            open(list)
        }
    }

    private fun appDetails() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))

    /** 앞의 것부터 열어 보고, 안 열리면 다음 것을 연다 */
    private fun open(vararg intents: Intent) {
        for (i in intents) {
            try {
                startActivity(i)
                return
            } catch (e: ActivityNotFoundException) {
                Hub.log("화면", "설정 화면 없음: ${i.action}")
            } catch (e: SecurityException) {
                Hub.log("화면", "설정 화면을 열 수 없음: ${i.action}")
            }
        }
        toast("설정 화면을 열지 못했습니다. 폰의 설정에서 직접 찾아 주세요")
    }

    private fun copyDiag() {
        try {
            val cm = getSystemService(ClipboardManager::class.java)
            if (cm == null) {
                toast("복사할 수 없습니다")
                return
            }
            cm.setPrimaryClip(ClipData.newPlainText("airpods_diag", Hub.diag(this)))
            toast("진단 내용을 복사했습니다. 붙여넣기 해서 보내 주세요")
        } catch (e: RuntimeException) {
            Hub.log("화면", "진단 복사 실패: ${e.javaClass.simpleName} ${e.message}")
            toast("복사하지 못했습니다. 아래 최근 기록을 사진으로 보내 주세요")
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------- 바뀐 것만 바꾸기 ----------------

    private fun TextView.put(s: String) {
        if (text.toString() != s) text = s
    }

    private fun TextView.paint(s: String, color: Int) {
        put(s)
        setTextColor(color)
        show(true)
    }

    private fun TextView.showText(s: String) {
        put(s)
        show(s.isNotEmpty())
    }

    private fun View.show(on: Boolean) {
        val v = if (on) View.VISIBLE else View.GONE
        if (visibility != v) visibility = v
    }
}
