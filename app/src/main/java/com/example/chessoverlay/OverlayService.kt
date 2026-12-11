package com.example.chessoverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import java.nio.ByteBuffer

/** Скрытая подсказка хода: маленькие полупрозрачные точки (○ откуда, ● куда) или текст в углу доски. */
class HintView(ctx: Context) : View(ctx) {
    var board = RectF()
    var flip = false
    var move: Move? = null
    var text: String? = null

    private val dark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 0, 0, 0) }
    private val light = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 255, 255, 255) }
    private val ringD = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val ringL = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 255, 255)
        textSize = 30f
        setShadowLayer(4f, 0f, 0f, Color.argb(160, 0, 0, 0))
    }

    override fun onDraw(c: Canvas) {
        if (board.width() < 8f || board.height() < 8f) return
        val t = text
        if (t != null) {
            c.drawText(t, board.left + 12f, board.top + 30f, tp)
            return
        }
        val m = move ?: return
        val cell = board.width() / 8f
        val r = cell * 0.07f
        val x1 = board.left + ((if (flip) 7 - m.from % 8 else m.from % 8) + 0.5f) * cell
        val y1 = board.top + ((if (flip) 7 - m.from / 8 else m.from / 8) + 0.5f) * board.height() / 8f
        val x2 = board.left + ((if (flip) 7 - m.to % 8 else m.to % 8) + 0.5f) * cell
        val y2 = board.top + ((if (flip) 7 - m.to / 8 else m.to / 8) + 0.5f) * board.height() / 8f
        c.drawCircle(x1, y1, r * 1.4f, ringD)
        c.drawCircle(x1, y1, r * 1.4f, ringL)
        c.drawCircle(x2, y2, r + 2f, dark)
        c.drawCircle(x2, y2, r, light)
    }
}

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var arrow: ArrowView
    private lateinit var hint: HintView
    private lateinit var bubble: TextView
    private lateinit var stealth: TextView
    private lateinit var menu: LinearLayout
    private lateinit var bubbleLp: WindowManager.LayoutParams
    private lateinit var stealthLp: WindowManager.LayoutParams
    private lateinit var arrowLp: WindowManager.LayoutParams
    private lateinit var hintLp: WindowManager.LayoutParams
    private lateinit var menuLp: WindowManager.LayoutParams
    private lateinit var status: TextView
    private lateinit var btnAutoCap: Button
    private lateinit var btnAutoPlay: Button
    private lateinit var btnStealth: Button
    private lateinit var btnStealthEdit: Button
    private lateinit var btnPass: Button
    private var passMode = true
    private lateinit var levelBox: LinearLayout
    private var menuShown = false
    private var selectView: BoardSelectView? = null
    private var playWhite = true
    private val handler = Handler(Looper.getMainLooper())

    // Блиц: 3 уровня; Гроссмейстер: Легкий (атакующий, быстрый) / Средний / Сложный
    private var level = 0
    private val blDepth = intArrayOf(4, 5, 6)
    private val blTime = longArrayOf(2000L, 3500L, 5000L)
    private val gmDepth = intArrayOf(6, 10, 15)
    private val gmTime = longArrayOf(2500L, 8000L, 15000L)
    private val sfTime = longArrayOf(1000L, 4000L, 10000L)
    // режим: 0 = Блиц, 1 = Гроссмейстер
    private var mode = 0

    // скрытный режим
    private var stealthOn = false
    private var stealthEdit = false
    private var hintMode = 0 // 0 = точки, 1 = вибро-код, 2 = текст
    private var hintOnly = false
    private var bubbleAlpha = 1f
    private var hintClear: Runnable? = null

    // захват экрана (кадры живут только в оперативной памяти)
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vdisplay: VirtualDisplay? = null
    private var lastImg: Image? = null
    private var lastFrameAt = 0L
    private var busy = false

    // автоматика
    private var autoCapture = false
    private var autoPlay = false
    private var lastPlacement: String? = null
    private var afterOurMove: String? = null
    private var playedFrom: String? = null
    private var lastMoveAt = 0L
    private var retries = 0
    private var verifyFails = 0

    // быстрая «подпись» кадра доски: полное распознавание только когда картинка изменилась
    private val G = 48
    private var baseSig: IntArray? = null
    private var pendSig: IntArray? = null
    private var lastCaptureSig: IntArray? = null
    private var tickDelay = 500L
    private val scanOpts = longArrayOf(500L, 1000L, 2500L)
    private var scanMs = 500L

    private val tick = object : Runnable {
        override fun run() {
            tickDelay = scanMs
            autoTick()
            if (autoCapture || autoPlay) handler.postDelayed(this, tickDelay)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun overlayType() =
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun params(w: Int, h: Int, flags: Int): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(w, h, overlayType(), flags, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return lp
    }

    override fun onBind(i: Intent?): IBinder? = null

    /** Удаляем last_board.png, если он остался от старых версий. Скриншоты на диск не пишутся. */
    private fun cleanupOldScreens() {
        try {
            File(getExternalFilesDir(null) ?: filesDir, "last_board.png").delete()
        } catch (e: Exception) {
        }
        try {
            File(filesDir, "last_board.png").delete()
        } catch (e: Exception) {
        }
    }

    private fun buildNotif(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("chess_overlay", "Chess overlay", NotificationManager.IMPORTANCE_LOW))
        }
        val n = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "chess_overlay")
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return n.setContentTitle("Chess overlay").setSmallIcon(android.R.drawable.ic_menu_compass).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "chess.PROJECTION") {
            val code = intent.getIntExtra("code", 0)
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>("data")
            if (data != null) startProjection(code, data)
            return START_STICKY
        }
        try {
            startForeground(1, buildNotif())
        } catch (e: Exception) {
        }
        loadBoard()
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("chess_overlay", Context.MODE_PRIVATE)
        playWhite = prefs.getBoolean("playWhite", true)
        level = prefs.getInt("level11", prefs.getInt("level9", 0)).coerceIn(0, 2)
        mode = prefs.getInt("mode9", 0).coerceIn(0, 2)
        scanMs = prefs.getLong("scanMs9", 500L)
        if (scanOpts.contains(scanMs).not()) scanMs = 500L
        stealthOn = prefs.getBoolean("stealthOn", false)
        hintMode = prefs.getInt("hintMode", 0).coerceIn(0, 2)
        bubbleAlpha = prefs.getFloat("bubbleAlpha", 1f).coerceIn(0.1f, 1f)
        passMode = prefs.getBoolean("passMode", true)
        cleanupOldScreens()
        BoardRecognizer.loadTemplates(prefs) // эталоны остаются после перезапуска
        buildArrow()
        buildHint()
        buildBubble()
        buildStealth()
        buildMenu()
        handler.post(syncRun)
    }

    // ---------- доска (SharedPreferences) ----------

    private fun loadBoard() {
        arrow.board = RectF(
            prefs.getFloat("bl", 0f), prefs.getFloat("bt", 0f),
            prefs.getFloat("br", 0f), prefs.getFloat("bb", 0f)
        )
        arrow.flip = playWhite.not()
        updateFrame()
    }

    /** Рамка доски показывается только когда открыто меню и автоматика выключена (иначе она попадает в кадр). */
    private fun updateFrame() {
        arrow.showFrame = menuShown && autoCapture.not() && autoPlay.not()
        arrow.invalidate()
    }

    private fun hasBoard() = arrow.board.width() > 100f && arrow.board.height() > 100f

    private fun resetAuto() {
        lastPlacement = null
        afterOurMove = null
        playedFrom = null
        retries = 0
        verifyFails = 0
        baseSig = null
        pendSig = null
    }

    // ---------- окна ----------

    private fun buildArrow() {
        arrow = ArrowView(this)
        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val wlp = params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, f)
        wlp.alpha = 0.7f
        arrowLp = wlp
        wm.addView(arrow, wlp)
        loadBoard()
    }

    private fun buildHint() {
        hint = HintView(this)
        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val hlp = params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, f)
        hlp.alpha = 0.7f
        hintLp = hlp
        wm.addView(hint, hlp)
    }

    private fun roundBg(color: Int, r: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(r).toFloat()
    }

    private fun realSize(): IntArray {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return intArrayOf(dm.widthPixels, dm.heightPixels)
    }

    private fun makeDraggable(handle: View, lp: WindowManager.LayoutParams, target: View, onClick: (() -> Unit)?) {
        var dx = 0f
        var dy = 0f
        var sx = 0
        var sy = 0
        var moved = false
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val mx = (e.rawX - dx).toInt()
                    val my = (e.rawY - dy).toInt()
                    if (Math.abs(mx) > dp(4) || Math.abs(my) > dp(4)) moved = true
                    if (moved) {
                        lp.x = sx + mx
                        lp.y = sy + my
                        wm.updateViewLayout(target, lp)
                    }
                }
                MotionEvent.ACTION_UP -> if (moved.not()) onClick?.invoke()
            }
            true
        }
    }

    /** Широкая плашка двигается только вверх/вниз. */
    private fun makeVDraggable(handle: View, lp: WindowManager.LayoutParams, target: View) {
        var dy = 0f
        var sy = 0
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    dy = e.rawY; sy = lp.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxY = maxOf(0, realSize()[1] - target.height)
                    lp.y = (sy + (e.rawY - dy).toInt()).coerceIn(0, maxY)
                    try {
                        wm.updateViewLayout(target, lp)
                    } catch (ex: Exception) {
                    }
                }
            }
            true
        }
    }

    private fun buildBubble() {
        bubble = TextView(this).apply {
            text = "♞"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#EE1E1E1E"), 28)
            alpha = bubbleAlpha
        }
        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        bubbleLp = params(dp(56), dp(56), f)
        bubbleLp.x = dp(8)
        bubbleLp.y = dp(200)
        wm.addView(bubble, bubbleLp)
        makeDraggable(bubble, bubbleLp, bubble) { toggleMenu() }
    }

    /** Вторая кнопка «Сканировать»: прозрачность 99% (alpha 0.01). Нажатие = скрытый скан без стрелки. */
    private fun buildStealth() {
        stealth = TextView(this).apply {
            text = "◎"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#FF2E7D32"), 26)
            alpha = 0.01f
        }
        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        stealthLp = params(dp(52), dp(52), f)
        val sz = realSize()
        stealthLp.x = prefs.getInt("stX", sz[0] - dp(60))
        stealthLp.y = prefs.getInt("stY", dp(120))
        wm.addView(stealth, stealthLp)
        var dx = 0f
        var dy = 0f
        var sx = 0
        var sy = 0
        var moved = false
        stealth.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    dx = e.rawX; dy = e.rawY; sx = stealthLp.x; sy = stealthLp.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> if (stealthEdit) {
                    val mx = (e.rawX - dx).toInt()
                    val my = (e.rawY - dy).toInt()
                    if (Math.abs(mx) > dp(4) || Math.abs(my) > dp(4)) moved = true
                    if (moved) {
                        stealthLp.x = sx + mx
                        stealthLp.y = sy + my
                        try {
                            wm.updateViewLayout(stealth, stealthLp)
                        } catch (ex: Exception) {
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (stealthEdit) {
                        if (moved) prefs.edit().putInt("stX", stealthLp.x).putInt("stY", stealthLp.y).apply()
                    } else stealthScan()
                }
            }
            true
        }
        applyStealthState()
    }

    private fun applyStealthState() {
        stealth.visibility = if (stealthOn) View.VISIBLE else View.GONE
        stealth.alpha = if (stealthEdit) 0.85f else 0.01f
        val stSz = if (stealthOn || passMode.not()) dp(52) else 1
        fitWindow(stealth, stealthLp, stSz, stSz)
    }

    private fun btn(t: String, color: String = "#FF3A3A3A", click: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        textSize = 10f
        setTextColor(Color.WHITE)
        background = roundBg(Color.parseColor(color), 8)
        minHeight = 0
        minimumHeight = dp(26)
        setPadding(dp(4), 0, dp(4), 0)
        setOnClickListener { click() }
    }

    private fun styleToggle(b: Button, label: String, on: Boolean) {
        b.text = label + ": " + (if (on) "вкл" else "выкл")
        b.background = roundBg(Color.parseColor(if (on) "#FF2E7D32" else "#FF3A3A3A"), 8)
    }

    private fun updateToggles() {
        styleToggle(btnAutoCap, "Автозахват", autoCapture)
        styleToggle(btnAutoPlay, "Автоход", autoPlay)
        styleToggle(btnStealth, "Скрытный режим", stealthOn)
        btnPass.text = if (passMode) "Нажатия: сквозные ✓" else "Нажатия: блок (как раньше)"
        btnPass.background = roundBg(Color.parseColor(if (passMode) "#FF2E7D32" else "#FF3A3A3A"), 8)
        btnStealthEdit.text = if (stealthEdit) "Готово (закрепить)" else "Двигать скрытую кнопку"
        btnStealthEdit.background = roundBg(Color.parseColor(if (stealthEdit) "#FF1565C0" else "#FF3A3A3A"), 8)
    }

    /** Сегментированный переключатель (компактный). */
    private fun segmented(labels: List<String>, selected: Int, onSel: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tvs = ArrayList<TextView>()
        fun paint(sel: Int) {
            for ((i, tv) in tvs.withIndex()) {
                tv.background = roundBg(Color.parseColor(if (i == sel) "#FF2E7D32" else "#FF3A3A3A"), 6)
            }
        }
        labels.forEachIndexed { i, t ->
            val tv = TextView(this).apply {
                text = t
                textSize = 10f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(5), dp(2), dp(5))
                setOnClickListener {
                    paint(i)
                    onSel(i)
                }
            }
            tvs.add(tv)
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            lp.setMargins(dp(1), 0, dp(1), 0)
            row.addView(tv, lp)
        }
        paint(selected)
        return row
    }

    private fun rebuildLevels() {
        levelBox.removeAllViews()
        val labels = if (mode == 2) listOf("Быстрый 1 с", "Сильный 4 с", "Максимум 10 с") else if (mode == 1) listOf("Легкий гроссмейстер", "Средний гроссмейстер", "Сложный гроссмейстер")
        else listOf("Сложный", "Очень сложный", "Супер сложный")
        levelBox.addView(segmented(labels, level) { i ->
            level = i
            prefs.edit().putInt("level11", level).apply()
            resetAuto()
        })
    }

    private fun buildMenu() {
        menu = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg(Color.parseColor("#EE1E1E1E"), 12)
            visibility = View.GONE
        }
        val handle = TextView(this).apply {
            text = "⋮"
            textSize = 14f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#FF2E2E2E"), 12)
        }
        menu.addView(handle, LinearLayout.LayoutParams(dp(20), LinearLayout.LayoutParams.MATCH_PARENT))

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(3), dp(4), dp(3))
        }
        scroll.addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        menu.addView(scroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))

        fun rowLp(): LinearLayout.LayoutParams {
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, dp(3), 0, 0)
            return lp
        }

        fun lpB(w: Float): LinearLayout.LayoutParams {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w)
            lp.setMargins(dp(1), 0, dp(1), 0)
            return lp
        }

        // статус — сверху, чтобы был виден без прокрутки
        status = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.WHITE)
            maxLines = 3
            setPadding(dp(2), 0, dp(2), dp(1))
        }
        content.addView(status)

        // цвет + режим
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(segmented(listOf("♙ Белые", "♟ Чёрные"), if (playWhite) 0 else 1) { i ->
            playWhite = i == 0
            prefs.edit().putBoolean("playWhite", playWhite).apply()
            arrow.flip = playWhite.not()
            arrow.move = null
            arrow.invalidate()
            clearHint()
            resetAuto()
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row1.addView(segmented(listOf("⚡ Блиц", "♛ Гроссмейстер", "♚ Stockfish"), mode) { i ->
            mode = i
            prefs.edit().putInt("mode9", mode).apply()
            if (mode == 2) warmSf()
            rebuildLevels()
            resetAuto()
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2.6f))
        content.addView(row1, rowLp())

        // уровни (зависят от режима)
        levelBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rebuildLevels()
        content.addView(levelBox, rowLp())

        // интервал автозахвата
        content.addView(segmented(listOf("Скрин 0.5 с", "Скрин 1 с", "Скрин 2.5 с"), scanOpts.indexOf(scanMs).coerceAtLeast(0)) { i ->
            scanMs = scanOpts[i]
            prefs.edit().putLong("scanMs9", scanMs).apply()
            status.text = "Интервал автозахвата: ${scanMs / 1000.0} с"
        }, rowLp())

        // автоматика
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnAutoCap = btn("Автозахват: выкл") { toggleAutoCapture() }
        btnAutoPlay = btn("Автоход: выкл") { toggleAutoPlay() }
        row3.addView(btnAutoCap, lpB(1f))
        row3.addView(btnAutoPlay, lpB(1f))
        content.addView(row3, rowLp())

        // основные кнопки
        val row4 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row4.addView(btn("Доска") { startBoardSelect() }, lpB(0.9f))
        row4.addView(btn("Сканировать", "#FF2E7D32") { scan() }, lpB(1.2f))
        row4.addView(btn("Сброс стрелки") { resetArrow() }, lpB(1.2f))
        content.addView(row4, rowLp())

        val row5 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row5.addView(btn("Запомнить эталоны", "#FF1565C0") { learnTemplates() }, lpB(1.6f))
        row5.addView(btn("Закрыть") { stopSelf() }, lpB(0.8f))
        content.addView(row5, rowLp())

        // скрытный режим
        val rowS = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnStealth = btn("Скрытный режим: выкл") { toggleStealth() }
        btnStealthEdit = btn("Двигать скрытую кнопку") { toggleStealthEdit() }
        rowS.addView(btnStealth, lpB(1f))
        rowS.addView(btnStealthEdit, lpB(1f))
        content.addView(rowS, rowLp())

        content.addView(segmented(listOf("Показ: точки", "Показ: вибро", "Показ: текст"), hintMode) { i ->
            hintMode = i
            prefs.edit().putInt("hintMode", hintMode).apply()
            status.text = "Скрытый показ хода: " + arrayOf("точки (кольцо — откуда, точка — куда)", "вибро-код", "текст в углу доски")[i]
        }, rowLp())

        // видимость плавающей кнопки ♞
        val rowA = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rowA.addView(TextView(this).apply {
            text = "Видимость ♞"
            textSize = 10f
            setTextColor(Color.WHITE)
        })
        val sbar = SeekBar(this)
        sbar.max = 90
        sbar.progress = ((bubbleAlpha * 100).toInt() - 10).coerceIn(0, 90)
        sbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                bubbleAlpha = (p + 10) / 100f
                bubble.alpha = bubbleAlpha
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}

            override fun onStopTrackingTouch(s: SeekBar?) {
                prefs.edit().putFloat("bubbleAlpha", bubbleAlpha).apply()
            }
        })
        rowA.addView(sbar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(rowA, rowLp())
        btnPass = btn("Нажатия: сквозные") { togglePass() }
        content.addView(btnPass, rowLp())

        updateToggles()

        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val sz = realSize()
        menuLp = params(sz[0] - dp(16), dp(150), f) // фиксированная невысокая плашка, внутри — прокрутка
        menuLp.x = dp(8)
        menuLp.y = sz[1] - dp(190)
        wm.addView(menu, menuLp)
        resizeMenuWindow()
        makeVDraggable(handle, menuLp, menu)
    }

    // ---------- сквозные нажатия ----------
    /** Окна оверлея без содержимого сжимаются до 1x1 px и не перехватывают нажатия по экрану. */
    private val syncRun = object : Runnable {
        override fun run() {
            syncOverlays()
            handler.postDelayed(this, 100L)
        }
    }

    private fun fitWindow(v: View, lp: WindowManager.LayoutParams, w: Int, h: Int) {
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            try {
                wm.updateViewLayout(v, lp)
            } catch (e: Exception) {
            }
        }
    }

    private fun syncOverlays() {
        val needArrow = arrow.move != null || arrow.showFrame
        val needHint = hint.move != null || hint.text != null
        val full = WindowManager.LayoutParams.MATCH_PARENT
        val a = if (needArrow || passMode.not()) full else 1
        val h = if (needHint || passMode.not()) full else 1
        fitWindow(arrow, arrowLp, a, a)
        fitWindow(hint, hintLp, h, h)
        // два полноэкранных окна одновременно складываются по непрозрачности — подсказку делаем почти прозрачной
        val ha = if (needArrow && needHint) 0.25f else 0.7f
        if (hintLp.alpha != ha) {
            hintLp.alpha = ha
            try {
                wm.updateViewLayout(hint, hintLp)
            } catch (e: Exception) {
            }
        }
    }

    /** Меню закрыто — его окно 1x1 px (раньше оно оставалось невидимым прямоугольником 150dp внизу и глотало нажатия). */
    private fun resizeMenuWindow() {
        val sz = realSize()
        val open = menuShown || passMode.not()
        fitWindow(menu, menuLp, if (open) sz[0] - dp(16) else 1, if (open) dp(150) else 1)
    }

    private fun togglePass() {
        passMode = passMode.not()
        prefs.edit().putBoolean("passMode", passMode).apply()
        syncOverlays()
        resizeMenuWindow()
        applyStealthState()
        updateToggles()
        status.text = if (passMode) "Нажатия сквозные: всё вне ♞ и открытого меню нажимается (игра, браузер)."
        else "Режим «блок»: окна оверлея на весь экран, как раньше."
    }

    /** Прогрев: запускаем Stockfish сразу при выборе режима, чтобы первый ход не ждал загрузки нейросети. */
    private fun warmSf() {
        status.text = "Запускаю Stockfish..."
        Thread {
            val err = StockfishEngine.start(applicationContext)
            handler.post { status.text = if (err == null) "Stockfish готов ✓" else "Stockfish: $err" }
        }.start()
    }

    private fun resetArrow() {
        arrow.move = null
        arrow.invalidate()
        clearHint()
        status.text = "Стрелка сброшена"
        handler.postDelayed({
            if (busy.not()) {
                baseSig = boardSig()
                pendSig = null
            }
        }, 250L)
    }

    private fun toggleMenu() {
        menuShown = menuShown.not()
        menu.visibility = if (menuShown) View.VISIBLE else View.GONE
        resizeMenuWindow()
        updateFrame()
    }

    /** Показать/скрыть весь наш UI (чтобы он не попал в скриншот). Состояние меню не теряется. */
    private fun setUiVisible(v: Boolean) {
        val vis = if (v) View.VISIBLE else View.INVISIBLE
        arrow.visibility = vis
        hint.visibility = vis
        bubble.visibility = vis
        stealth.visibility = if (v.not()) View.INVISIBLE else if (stealthOn) View.VISIBLE else View.GONE
        menu.visibility = if (v) (if (menuShown) View.VISIBLE else View.GONE) else View.INVISIBLE
    }

    /** На время жеста наши окна не должны перехватывать нажатия по доске. */
    private fun setTouchable(on: Boolean) {
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        menuLp.flags = if (on) menuLp.flags and f.inv() else menuLp.flags or f
        bubbleLp.flags = if (on) bubbleLp.flags and f.inv() else bubbleLp.flags or f
        stealthLp.flags = if (on) stealthLp.flags and f.inv() else stealthLp.flags or f
        try {
            wm.updateViewLayout(menu, menuLp)
            wm.updateViewLayout(bubble, bubbleLp)
            wm.updateViewLayout(stealth, stealthLp)
        } catch (e: Exception) {
        }
    }

    // ---------- скрытный режим ----------

    private fun toggleStealth() {
        stealthOn = stealthOn.not()
        prefs.edit().putBoolean("stealthOn", stealthOn).apply()
        if (stealthOn.not()) stealthEdit = false
        applyStealthState()
        updateToggles()
        if (stealthOn) {
            // на 3 секунды показываем кнопку, чтобы было видно, где она
            stealth.alpha = 0.85f
            handler.postDelayed({ applyStealthState() }, 3000L)
            status.text = "Скрытный режим включён: невидимая кнопка (99% прозрачности). «Двигать скрытую кнопку» — поставить её вне доски."
        } else {
            status.text = "Скрытный режим выключен."
        }
    }

    private fun toggleStealthEdit() {
        if (stealthOn.not()) {
            status.text = "Сначала включи скрытный режим."
            return
        }
        stealthEdit = stealthEdit.not()
        applyStealthState()
        updateToggles()
        status.text = if (stealthEdit) "Перетащи зелёный кружок туда, где удобно (вне доски), потом нажми «Готово»."
        else "Скрытая кнопка закреплена (99% прозрачности)."
    }

    private fun stealthScan() {
        if (busy) return
        clearHint()
        cycle(false, true)
    }

    private fun clearHint() {
        hintClear?.let { handler.removeCallbacks(it) }
        hint.move = null
        hint.text = null
        hint.invalidate()
    }

    private fun showHintText(t: String) {
        hintClear?.let { handler.removeCallbacks(it) }
        hint.board = arrow.board
        hint.flip = playWhite.not()
        hint.move = null
        hint.text = t
        hint.invalidate()
        val r = Runnable { clearHint() }
        hintClear = r
        handler.postDelayed(r, 2000L)
    }

    private fun showHint(mv: Move, mateIn: Int) {
        hintClear?.let { handler.removeCallbacks(it) }
        hint.board = arrow.board
        hint.flip = playWhite.not()
        when (hintMode) {
            1 -> {
                vibrateMove(mv)
                return
            }
            2 -> {
                hint.text = fmt(mv) + (if (mateIn > 0) " #$mateIn" else "")
                hint.move = null
            }
            else -> {
                hint.text = null
                hint.move = mv
            }
        }
        hint.invalidate()
        val r = Runnable { clearHint() }
        hintClear = r
        handler.postDelayed(r, 3500L)
    }

    private fun showHintError() {
        if (hintMode == 1) vibrateRaw(longArrayOf(0L, 500L)) else showHintText("?")
    }

    /** Вибро-код: 4 числа — файл (a=1…h=8), ряд, файл, ряд клетки «куда». Число = количество коротких импульсов. */
    private fun vibrateMove(mv: Move) {
        val digits = intArrayOf(mv.from % 8 + 1, 8 - mv.from / 8, mv.to % 8 + 1, 8 - mv.to / 8)
        val pat = ArrayList<Long>()
        pat.add(0L)
        for ((i, d) in digits.withIndex()) {
            for (k in 0 until d) {
                pat.add(70L)
                pat.add(130L)
            }
            if (i < 3) pat[pat.size - 1] = 650L
        }
        vibrateRaw(pat.toLongArray())
    }

    @Suppress("DEPRECATION")
    private fun vibrateRaw(pat: LongArray) {
        try {
            val vib: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= 26) vib.vibrate(VibrationEffect.createWaveform(pat, -1))
            else vib.vibrate(pat, -1)
        } catch (e: Throwable) {
        }
    }

    // ---------- выбор доски: один вертикальный свайп ----------

    private fun startBoardSelect() {
        if (selectView != null) return
        setUiVisible(false)
        val sv = BoardSelectView(this, { r ->
            prefs.edit().putFloat("bl", r.left).putFloat("bt", r.top)
                .putFloat("br", r.right).putFloat("bb", r.bottom).commit()
            finishSelect()
            loadBoard()
            resetAuto()
            status.text = "Доска сохранена ✓ (${r.width().toInt()}x${r.height().toInt()})"
        }, {
            finishSelect()
            status.text = "Выбор отменён"
        })
        selectView = sv
        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        wm.addView(sv, params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, f))
    }

    private fun finishSelect() {
        selectView?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        selectView = null
        setUiVisible(true)
    }

    // ---------- захват экрана ----------

    private fun startProjection(code: Int, data: Intent) {
        try {
            val n = buildNotif()
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(1, n)
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(code, data)
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    handler.post { releaseProjection() }
                }
            }, handler)
            val sz = realSize()
            val ir = ImageReader.newInstance(sz[0], sz[1], PixelFormat.RGBA_8888, 3)
            // держим самый свежий кадр и время его прихода
            ir.setOnImageAvailableListener({ r ->
                try {
                    val img = r.acquireLatestImage()
                    if (img != null) {
                        lastImg?.close()
                        lastImg = img
                        lastFrameAt = SystemClock.uptimeMillis()
                    }
                } catch (e: Exception) {
                }
            }, handler)
            vdisplay = mp.createVirtualDisplay(
                "chess_capture", sz[0], sz[1], resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir.surface, null, handler
            )
            projection = mp
            reader = ir
            status.text = "Захват экрана включён. Открой Chess.com и нажми «Сканировать» в начальной позиции"
        } catch (e: Exception) {
            status.text = "Ошибка захвата: ${e.message}"
        }
    }

    private fun releaseProjection() {
        try {
            lastImg?.close()
        } catch (e: Exception) {
        }
        lastImg = null
        try {
            vdisplay?.release()
        } catch (e: Exception) {
        }
        try {
            reader?.close()
        } catch (e: Exception) {
        }
        vdisplay = null
        reader = null
        projection = null
    }

    private fun requestCapture() {
        val i = Intent(this, CaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(i)
        } catch (e: Exception) {
            status.text = "Не удалось запросить захват: ${e.message}"
        }
    }

    private fun viewRect(x: Int, y: Int, w: Int, h: Int) = RectF(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat())

    // ---------- подпись кадра (дешёвое обнаружение изменений на доске) ----------

    private fun boardSig(): IntArray? {
        val img = lastImg ?: return null
        if (hasBoard().not()) return null
        return try {
            val pl = img.planes[0]
            val buf = pl.buffer
            val rs = pl.rowStride
            val ps = pl.pixelStride
            val b = arrow.board
            val sig = IntArray(G * G * 3)
            for (j in 0 until G) {
                val y = (b.top + (j + 0.5f) * b.height() / G).toInt().coerceIn(0, img.height - 1)
                for (i in 0 until G) {
                    val x = (b.left + (i + 0.5f) * b.width() / G).toInt().coerceIn(0, img.width - 1)
                    val o = y * rs + x * ps
                    val k = (j * G + i) * 3
                    sig[k] = buf.get(o).toInt() and 255
                    sig[k + 1] = buf.get(o + 1).toInt() and 255
                    sig[k + 2] = buf.get(o + 2).toInt() and 255
                }
            }
            sig
        } catch (e: Exception) {
            null
        }
    }

    private fun distSeg(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val l2 = dx * dx + dy * dy
        var t = if (l2 <= 0f) 0f else ((px - x1) * dx + (py - y1) * dy) / l2
        t = t.coerceIn(0f, 1f)
        val qx = x1 + t * dx
        val qy = y1 + t * dy
        return Math.sqrt(((px - qx) * (px - qx) + (py - qy) * (py - qy)).toDouble()).toFloat()
    }

    /** Число сильно изменившихся точек. masked=true — не считать точки под нашим UI (кнопка/меню/стрелка). */
    private fun sigDiff(a: IntArray, b: IntArray, masked: Boolean): Int {
        val bd = arrow.board
        val rects = ArrayList<RectF>()
        var seg: FloatArray? = null
        if (masked) {
            rects.add(viewRect(bubbleLp.x, bubbleLp.y, bubbleLp.width, bubbleLp.height))
            if (menuShown) rects.add(viewRect(menuLp.x, menuLp.y, menu.width, menu.height))
            val mv = arrow.move
            if (mv != null) {
                val p1 = sqCenter(mv.from)
                val p2 = sqCenter(mv.to)
                seg = floatArrayOf(p1[0], p1[1], p2[0], p2[1])
            }
        }
        val cellPx = bd.width() / 8f
        var cnt = 0
        for (k in 0 until G * G) {
            if (masked) {
                val x = bd.left + ((k % G) + 0.5f) * bd.width() / G
                val y = bd.top + ((k / G) + 0.5f) * bd.height() / G
                var skip = false
                for (r in rects) {
                    if (r.contains(x, y)) {
                        skip = true
                        break
                    }
                }
                val sg = seg
                if (skip.not() && sg != null && distSeg(x, y, sg[0], sg[1], sg[2], sg[3]) < cellPx * 0.6f) skip = true
                if (skip) continue
            }
            val o = k * 3
            val d = maxOf(Math.abs(a[o] - b[o]), Math.abs(a[o + 1] - b[o + 1]), Math.abs(a[o + 2] - b[o + 2]))
            if (d > 28) cnt++
        }
        return cnt
    }

    private fun sigChanged(a: IntArray, b: IntArray, masked: Boolean = false): Boolean = sigDiff(a, b, masked) >= 6

    /**
     * fullHide=true  — прячем всё (ручное «Сканировать»).
     * fullHide=false — прячем только то, что реально попадает в кадр доски (стрелка, подсказка, и меню/кнопку, если
     *                  они перекрывают доску). Кадр берётся из памяти, на диск ничего не пишется.
     */
    private fun captureBoard(fullHide: Boolean, done: (Bitmap?, String) -> Unit) {
        if (reader == null) {
            done(null, "Захват экрана не включён.")
            return
        }
        val b = RectF(arrow.board)
        val hideAt = SystemClock.uptimeMillis()
        var hid = false
        if (fullHide) {
            setUiVisible(false)
            hid = true
        } else {
            if (arrow.move != null || arrow.showFrame) {
                arrow.visibility = View.INVISIBLE
                hid = true
            }
            if (hint.move != null || hint.text != null) {
                hint.visibility = View.INVISIBLE
                hid = true
            }
            if (RectF.intersects(b, viewRect(bubbleLp.x, bubbleLp.y, bubbleLp.width, bubbleLp.height))) {
                bubble.visibility = View.INVISIBLE
                hid = true
            }
            if (menuShown && RectF.intersects(b, viewRect(menuLp.x, menuLp.y, menu.width, menu.height))) {
                menu.visibility = View.INVISIBLE
                hid = true
            }
        }
        val needFresh = hid
        handler.postDelayed({ grab(b, hideAt, 0, needFresh, done) }, if (hid) 150L else 0L)
    }

    private fun grab(b: RectF, hideAt: Long, attempt: Int, needFresh: Boolean, done: (Bitmap?, String) -> Unit) {
        val cur = lastImg
        val fresh = cur != null && (needFresh.not() || lastFrameAt >= hideAt + 60)
        if (fresh.not() && attempt < 25) {
            handler.postDelayed({ grab(b, hideAt, attempt + 1, needFresh, done) }, 50L)
            return
        }
        if (cur == null) {
            setUiVisible(true)
            done(null, "Нет кадра экрана.")
            return
        }
        lastCaptureSig = boardSig()
        var bmp: Bitmap? = null
        try {
            val plane = cur.planes[0]
            val rs = plane.rowStride
            val ps = plane.pixelStride
            val l = b.left.toInt().coerceIn(0, cur.width - 2)
            val t = b.top.toInt().coerceIn(0, cur.height - 2)
            val w = b.width().toInt().coerceAtMost(cur.width - l).coerceAtLeast(1)
            val h = b.height().toInt().coerceAtMost(cur.height - t).coerceAtLeast(1)
            val out = ByteArray(w * h * 4)
            val buf = plane.buffer
            // копируем только область доски (а не весь экран)
            for (y in 0 until h) {
                buf.position((t + y) * rs + l * ps)
                buf.get(out, y * w * 4, w * 4)
            }
            val bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bm.copyPixelsFromBuffer(ByteBuffer.wrap(out))
            bmp = bm
        } catch (e: Exception) {
            bmp = null
        }
        // сам кадр не закрываем: он остаётся «последним» и закроется, когда придёт новый (только RAM)
        setUiVisible(true)
        val res = bmp
        if (res == null) done(null, "Ошибка скриншота.") else done(res, "")
    }

    // ---------- «Запомнить эталоны» ----------

    private fun restoreTemplates(old: Map<String, String?>, oldThr: Float, oldVer: Int) {
        val ed = prefs.edit()
        for ((k, v) in old) {
            if (v != null) ed.putString(k, v)
        }
        ed.putFloat("bright_thr", oldThr).putInt("tpl_ver", oldVer).commit()
        BoardRecognizer.loadTemplates(prefs)
    }

    /**
     * Принудительно переобучает эталоны фигур. Нужна начальная позиция на доске (свои фигуры внизу — как в «Белые/Чёрные»).
     * Если начальной позиции нет, прежние эталоны возвращаются обратно.
     */
    private fun learnTemplates() {
        if (busy) return
        if (hasBoard().not()) {
            status.text = "Сначала нажми «Доска» и проведи пальцем сверху вниз."
            return
        }
        if (reader == null) {
            requestCapture()
            status.text = "Разреши захват экрана и снова нажми «Запомнить эталоны»."
            return
        }
        busy = true
        arrow.move = null
        arrow.invalidate()
        clearHint()
        status.text = "Запоминаю эталоны (нужна начальная позиция)..."
        val old = HashMap<String, String?>()
        for (t in "pnbrqk") old["tpl_$t"] = prefs.getString("tpl_$t", null)
        val oldThr = prefs.getFloat("bright_thr", -1f)
        val oldVer = prefs.getInt("tpl_ver", 0)
        prefs.edit().remove("tpl_ver").commit()
        BoardRecognizer.loadTemplates(prefs) // эталонов нет -> распознаватель обучится по начальной позиции
        captureBoard(true) { bmp, msg ->
            if (bmp == null) {
                restoreTemplates(old, oldThr, oldVer)
                busy = false
                status.text = msg
            } else {
                val white = playWhite
                Thread {
                    val rec = BoardRecognizer.recognize(bmp, white, prefs)
                    bmp.recycle()
                    handler.post {
                        if (BoardRecognizer.hasTemplates()) {
                            status.text = "Эталоны запомнены ✓"
                        } else {
                            restoreTemplates(old, oldThr, oldVer)
                            status.text = "Не вышло: " + rec.msg + " Прежние эталоны сохранены."
                        }
                        resetAuto()
                        endCycle()
                    }
                }.start()
            }
        }
    }

    // ---------- переключатели ----------

    private fun restartTick() {
        handler.removeCallbacks(tick)
        baseSig = null
        pendSig = null
        if (autoCapture || autoPlay) handler.postDelayed(tick, 300L)
    }

    private fun toggleAutoCapture() {
        autoCapture = autoCapture.not()
        if (autoCapture) {
            lastPlacement = null
            if (reader == null) {
                requestCapture()
                status.text = "Разреши захват экрана — автозахват начнётся сам."
            } else status.text = "Автозахват включён (проверка каждые ${scanMs / 1000.0} с)."
        } else {
            status.text = "Автозахват выключен."
        }
        updateFrame()
        restartTick()
        updateToggles()
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
        }
    }

    private fun toggleAutoPlay() {
        if (autoPlay.not()) {
            if (AutoPlayer.instance == null) {
                status.text = "Включи службу «Chess AutoPlayer» (Настройки → Специальные возможности), потом снова нажми «Автоход»."
                openAccessibilitySettings()
                return
            }
            autoPlay = true
            lastPlacement = null
            afterOurMove = null
            playedFrom = null
            retries = 0
            verifyFails = 0
            arrow.move = null
            arrow.invalidate()
            if (reader == null) {
                requestCapture()
                status.text = "Автоход включён. Разреши захват экрана."
            } else status.text = "Автоход включён: ход сразу, как только распознан ход соперника."
        } else {
            autoPlay = false
            status.text = "Автоход выключен."
        }
        updateFrame()
        restartTick()
        updateToggles()
    }

    // ---------- цикл: скриншот -> распознавание -> ход ----------

    /** Тик: дешёвое сравнение кадра; тяжёлое распознавание только когда доска изменилась и успокоилась. */
    private fun autoTick() {
        if (busy || selectView != null) return
        if (SystemClock.uptimeMillis() - lastMoveAt < 600L) return
        if (hasBoard().not() || reader == null) return
        val s = boardSig() ?: return
        val base = baseSig
        if (base != null && sigChanged(s, base).not()) {
            pendSig = null
            return
        }
        val pend = pendSig
        if (pend == null || sigChanged(s, pend)) {
            pendSig = s
            tickDelay = minOf(150L, scanMs) // картинка ещё меняется (анимация хода) — перепроверим скоро
            return
        }
        pendSig = null
        cycle(true)
    }

    /** Конец цикла: обновляем «базовый» кадр; если пока думали, доска изменилась — сразу пересканируем. */
    private fun endCycle() {
        handler.postDelayed({
            val now = boardSig()
            val cap = lastCaptureSig
            baseSig = if (now != null && cap != null && sigChanged(now, cap, true)) null else now
            pendSig = null
            busy = false
        }, 200L)
    }

    private fun scan() {
        if (busy) return
        clearHint()
        cycle(false)
    }

    /** stealthReq=true — скрытый скан: без мигания интерфейса и без стрелки, ход показывается подсказкой. */
    private fun cycle(auto: Boolean, stealthReq: Boolean = false) {
        if (busy) return
        if (hasBoard().not()) {
            status.text = "Сначала нажми «Доска» и проведи пальцем сверху вниз."
            return
        }
        if (reader == null) {
            if (auto.not()) {
                requestCapture()
                status.text = "Разреши захват экрана и снова нажми «Сканировать»."
            }
            return
        }
        busy = true
        hintOnly = stealthReq
        if (auto.not()) {
            arrow.move = null
            arrow.invalidate()
            status.text = if (stealthReq) "Скрытый скан..." else "Скриншот..."
        }
        captureBoard(auto.not() && stealthReq.not()) { bmp, msg ->
            if (bmp == null) {
                busy = false
                status.text = msg
                if (stealthReq) showHintError()
            } else {
                val white = playWhite
                Thread {
                    val rec = BoardRecognizer.recognize(bmp, white, prefs)
                    bmp.recycle() // распознали — скриншот сразу удаляем из памяти
                    handler.post { onRecognized(rec, auto, white) }
                }.start()
            }
        }
    }

    private fun fmt(mv: Move): String {
        val s = mv.toString()
        return s.substring(0, 2) + "-" + s.substring(2, 4) + (if (mv.promo != ' ') "=" + mv.promo.uppercaseChar() else "")
    }

    private fun ruMoves(n: Int): String {
        val m100 = n % 100
        val m10 = n % 10
        return if (m100 in 11..14) "ходов" else if (m10 == 1) "ход" else if (m10 in 2..4) "хода" else "ходов"
    }

    private fun mateText(n: Int) = "Найден мат в $n ${ruMoves(n)}!"

    private fun onRecognized(rec: Rec, auto: Boolean, white: Boolean) {
        val fen = rec.fen
        val pos = if (fen != null) Position.fromFen(fen) else null
        if (fen == null || pos == null) {
            status.text = (if (auto) "Авто: " else "") + (if (fen == null) rec.msg else "Некорректный FEN: $fen")
            if (hintOnly) showHintError()
            endCycle()
            return
        }
        val placement = fen.substringBefore(' ')
        if (auto) {
            // мы уже сходили, соперник ещё нет
            if (placement == afterOurMove) {
                lastPlacement = placement
                status.text = "Авто: жду ход соперника"
                endCycle()
                return
            }
            if (playedFrom != null && placement != playedFrom) {
                playedFrom = null
                retries = 0
            }
            if (autoPlay && playedFrom != null && placement == playedFrom && retries >= 2) {
                lastPlacement = placement
                status.text = "Автоход: ход не удался 3 раза, остановил повторы"
                endCycle()
                return
            }
            // ход не прошёл (позиция та же, что до нашего хода) — разрешаем повтор
            val retry = autoPlay && playedFrom != null && placement == playedFrom && retries < 2 &&
                    SystemClock.uptimeMillis() - lastMoveAt > 500L
            if (placement == lastPlacement && retry.not()) {
                endCycle()
                return
            }
            val ourTurn = if (placement == BoardRecognizer.START_PLACEMENT) white else rec.turn != 0
            lastPlacement = placement
            if (ourTurn.not()) {
                status.text = "Авто: ход соперника"
                arrow.move = null
                arrow.invalidate()
                endCycle()
                return
            }
        }
        lastPlacement = placement
        pos.white = white // ищем лучший ход для выбранной стороны
        runEngine(pos, rec.msg + " ", placement, auto)
    }

    private fun runEngine(pos: Position, prefix: String, placement: String, auto: Boolean) {
        if (mode == 2) {
            val sfMs = sfTime[level]
            val fen = BoardRecognizer.placement(pos.b) + (if (pos.white) " w " else " b ") +
                    (if (pos.castle.isEmpty()) "-" else pos.castle) + " - 0 1"
            status.text = prefix + "Stockfish думает (до ${sfMs / 1000.0} с)..."
            Thread {
                val sf = try {
                    StockfishEngine.best(applicationContext, fen, sfMs)
                } catch (e: Throwable) {
                    SfResult(null, 0, 0, 0, e.message ?: "ошибка")
                }
                val m = sf.move
                var note = ""
                val res: EngineResult
                if (m != null && pos.legal().contains(m)) {
                    res = EngineResult(m, sf.mateIn, sf.depth, false)
                } else {
                    note = "Stockfish недоступен (" + (sf.error ?: "некорректный ход") + "), играет встроенный движок. "
                    res = try {
                        Engine.think(pos, 6, 5000L, true, false)
                    } catch (e: Throwable) {
                        EngineResult(null, 0, 0, false)
                    }
                }
                val pf = prefix + note
                handler.post { onBest(pos, res, pf, placement, auto) }
            }.start()
            return
        }
        val gm = mode == 1
        val d = if (gm) gmDepth[level] else blDepth[level]
        val t = if (gm) gmTime[level] else blTime[level]
        val aggressive = gm && level == 0 // «Легкий гроссмейстер»: быстро добить партию атакой/матом
        status.text = prefix + (if (gm) "Думаю (гроссмейстер, до ${t / 1000.0} с)..." else "Думаю...")
        Thread {
            val res = try {
                Engine.think(pos, d, t, gm, aggressive)
            } catch (e: Throwable) {
                EngineResult(null, 0, 0, false)
            }
            handler.post { onBest(pos, res, prefix, placement, auto) }
        }.start()
    }

    private fun onBest(pos: Position, res: EngineResult, prefix: String, placement: String, auto: Boolean) {
        val mv = res.move
        if (mv == null) {
            status.text = prefix + "Нет ходов"
            if (hintOnly) showHintError()
            endCycle()
            return
        }
        val mate = if (res.mateIn > 0) mateText(res.mateIn) else ""
        val info = if (res.mateIn > 0) mate + " Ход: " + fmt(mv)
        else "Лучший ход: ${fmt(mv)}" + (if (res.book) " (дебют)" else if (res.depth > 0) " (гл. ${res.depth})" else "")
        if (autoPlay && auto) {
            // стрелку не рисуем; ходим сразу (без пауз), после быстрой проверки, что доска не изменилась
            arrow.move = null
            arrow.invalidate()
            status.text = "Автоход: $info"
            playNow(pos, mv, placement, mate)
        } else if (hintOnly) {
            // скрытный режим: без стрелки
            arrow.move = null
            arrow.invalidate()
            showHint(mv, res.mateIn)
            status.text = prefix + info
            endCycle()
        } else {
            arrow.move = mv
            arrow.flip = playWhite.not()
            arrow.invalidate()
            status.text = prefix + info
            endCycle()
        }
    }

    private fun playNow(pos: Position, mv: Move, placement: String, mate: String) {
        if (autoPlay.not()) {
            endCycle()
            return
        }
        val cap = lastCaptureSig
        val now = boardSig()
        if (cap != null && now != null && sigChanged(now, cap, true) && verifyFails < 1) {
            verifyFails++
            status.text = "Автоход: позиция изменилась, пересчитаю"
            lastPlacement = null
            endCycle()
            return
        }
        verifyFails = 0
        executeMove(pos, mv, placement, mate)
    }

    private fun sqCenter(sq: Int): FloatArray {
        val f = sq % 8
        val r = sq / 8
        val b = arrow.board
        val fl = playWhite.not()
        val x = b.left + ((if (fl) 7 - f else f) + 0.5f) * b.width() / 8f
        val y = b.top + ((if (fl) 7 - r else r) + 0.5f) * b.height() / 8f
        return floatArrayOf(x, y)
    }

    private fun executeMove(pos: Position, mv: Move, placementBefore: String, mate: String) {
        val ap = AutoPlayer.instance
        if (ap == null) {
            autoPlay = false
            restartTick()
            updateToggles()
            updateFrame()
            status.text = "Автоход: служба «Chess AutoPlayer» не включена (Специальные возможности)."
            openAccessibilitySettings()
            busy = false
            return
        }
        val a = sqCenter(mv.from)
        val b = sqCenter(mv.to)
        setTouchable(false)
        status.text = "Автоход: делаю ${fmt(mv)}..."
        ap.playMove(a[0], a[1], b[0], b[1], mv.promo != ' ') { ok ->
            handler.post {
                setTouchable(true)
                lastMoveAt = SystemClock.uptimeMillis()
                if (ok) {
                    retries = if (playedFrom == placementBefore) retries + 1 else 0
                    playedFrom = placementBefore
                    afterOurMove = BoardRecognizer.placement(pos.make(mv).b)
                    status.text = "Автоход: сделан ход ${fmt(mv)}" + (if (mate.isNotEmpty()) " · $mate" else "")
                } else {
                    status.text = "Автоход: жест не выполнен"
                }
                endCycle() // доска изменилась -> сразу следующий скан проверит, что ход прошёл
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        StockfishEngine.stop()
        releaseProjection()
        cleanupOldScreens()
        try {
            projection?.stop()
        } catch (e: Exception) {
        }
        for (v in listOf<View?>(arrow, hint, bubble, stealth, menu, selectView)) {
            try {
                if (v != null) wm.removeView(v)
            } catch (e: Exception) {
            }
        }
    }
}
