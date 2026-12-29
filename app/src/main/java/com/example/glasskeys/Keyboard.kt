package com.example.glasskeys

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.*
import android.inputmethodservice.InputMethodService
import android.media.AudioManager
import android.os.*
import android.provider.Settings
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*

private val LAYOUTS = mapOf(
    "ru" to listOf("йцукенгшщзх", "фывапролджэ", "ячсмитьбю").map { r -> r.map { it.toString() } },
    "en" to listOf("qwertyuiop", "asdfghjkl", "zxcvbnm").map { r -> r.map { it.toString() } },
    "sym" to listOf("1234567890", "@#₽_&-+()/", "*\"':;!?").map { r -> r.map { it.toString() } },
    "emoji" to listOf("😀 😂 🥹 😍 😘 😎 🤔 😴", "😭 😡 🥳 🤯 🙏 👍 👎 👏", "❤️ 🔥 ✨ 🎉 💯 👀 🤝 💔").map { it.split(" ") }
)
private val ALTS: Map<String, String> =
    "йцукенгшщз".mapIndexed { i, c -> c.toString() to "1234567890"[i].toString() }.toMap() +
    "qwertyuiop".mapIndexed { i, c -> c.toString() to "1234567890"[i].toString() }.toMap() +
    mapOf("е" to "ё", "ь" to "ъ", "." to ",")

private fun argb(a: Int, rgb: Int) = (a shl 24) or (rgb and 0xFFFFFF)

private class Key(val label: String, val code: String = label, val weight: Float = 1f, val kind: String = "char") {
    val rect = RectF()
    var press = 0f
    var tx = 0f
    var ty = 0f
}

private class Touch(val key: Key, var x: Float) {
    var long = false
    var done = false
    lateinit var task: Runnable
}

class KeyboardView(private val ime: GlassIME) : View(ime) {
    val dp = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ui = Handler(Looper.getMainLooper())
    private val audio = ime.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var lang = "ru"
    private var page = "ru"
    private var shift = 0
    private var lastShift = 0L
    private var keys = listOf<Key>()
    private val touches = HashMap<Int, Touch>()
    private var bg = 0
    private var keyColor = 0
    private var func = 0
    private var accent = 0
    private var textColor = 0
    private var onAccent = 0

    private fun theme() {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        bg = argb(255, if (night) 0x1B1B1F else 0xF0F0F7)
        keyColor = argb(255, if (night) 0x303034 else 0xFFFFFF)
        func = argb(255, if (night) 0x434659 else 0xDCE2F9)
        accent = argb(255, if (night) 0xB3C5FF else 0x415E91)
        textColor = argb(255, if (night) 0xF2F0F4 else 0x1B1B1F)
        onAccent = argb(255, if (night) 0x162E60 else 0xFFFFFF)
        if (Build.VERSION.SDK_INT >= 31) {
            fun c(id: Int) = ime.getColor(id)
            bg = c(if (night) android.R.color.system_neutral1_900 else android.R.color.system_neutral1_50)
            if (night) keyColor = c(android.R.color.system_neutral1_800)
            func = c(if (night) android.R.color.system_accent2_700 else android.R.color.system_accent2_100)
            accent = c(if (night) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
        }
    }

    fun start() {
        cancel()
        theme()
        page = lang
        shift = 0
        autoCaps()
        rebuild()
    }

    private fun rebuild() {
        keys = listOf()
        invalidate()
    }

    private fun build() {
        val letters = page == "ru" || page == "en"
        val rows = LAYOUTS.getValue(page).map { r -> r.map { Key(it) }.toMutableList() }.toMutableList()
        if (letters) rows[2].add(0, Key("⇧", "shift", 1.4f, "func"))
        rows[2].add(Key("⌫", "del", 1.4f, "func"))
        val unit = width / rows.maxOf { r -> r.fold(0f) { s, k -> s + k.weight } }
        rows.add(mutableListOf(
            Key(if (letters) "?123" else "АБВ", "mode", 1.5f, "func"),
            Key("☺", "emoji", 1f, "func"),
            Key("🌐", "lang", 1f, "func"),
            Key(if (lang == "ru") "Русский" else "English", " ", 4.2f, "space"),
            Key("."),
            Key("↵", "enter", 1.6f, "accent")
        ))
        var y = 56 * dp
        rows.forEachIndexed { i, row ->
            val total = row.fold(0f) { s, k -> s + k.weight }
            val u = if (i == 3) width / total else unit
            var x = (width - total * u) / 2
            for (k in row) {
                k.rect.set(x + 2.5f * dp, y + 4 * dp, x + k.weight * u - 2.5f * dp, y + 50 * dp)
                x += k.weight * u
            }
            y += 54 * dp
        }
        keys = rows.flatten()
    }

    private fun shown(k: Key) = if (shift > 0 && k.kind == "char") k.label.uppercase() else k.label

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int) {
        p.textSize = size * dp
        p.color = color
        p.textAlign = Paint.Align.CENTER
        c.drawText(s, x, y - (p.ascent() + p.descent()) / 2, p)
    }

    private fun box(c: Canvas, r: RectF, radius: Float, fill: Int) {
        p.color = fill
        p.setShadowLayer(2 * dp, 0f, 1.2f * dp, argb(60, 0))
        c.drawRoundRect(r, radius, radius, p)
        p.clearShadowLayer()
    }

    // Стеклянная кромка: блик сверху и переливающийся край
    private fun glass(c: Canvas, r: RectF, radius: Float) {
        p.color = argb(255, 0xFFFFFF)
        p.shader = LinearGradient(0f, r.top, 0f, r.bottom,
            intArrayOf(argb(80, 0xFFFFFF), argb(8, 0xFFFFFF), argb(30, 0xFFFFFF)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRoundRect(r, radius, radius, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.4f * dp
        p.shader = LinearGradient(r.left, r.top, r.right, r.bottom,
            intArrayOf(argb(255, 0xFFFFFF), argb(30, 0xFFFFFF), argb(20, 0x88CCFF), argb(110, 0xFFB8E0), argb(220, 0xFFFFFF)),
            floatArrayOf(0f, 0.3f, 0.55f, 0.8f, 1f), Shader.TileMode.CLAMP)
        val inner = RectF(r)
        inner.inset(0.7f * dp, 0.7f * dp)
        c.drawRoundRect(inner, radius, radius, p)
        p.shader = null
        p.style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        if (keys.isEmpty()) build()
        canvas.drawColor(bg)
        var animating = false
        for (k in keys) {
            val r = k.rect
            val s = k.press
            val save = canvas.save()
            canvas.scale(1 - 0.07f * s, 1 - 0.07f * s, r.centerX(), r.centerY())
            val active = k.kind == "accent" || (k.code == "shift" && shift > 0)
            val fill = if (active) accent else if (k.kind == "func") func else keyColor
            val radius = if (k.kind == "char") (10 + 12 * s) * dp else r.height() / 2
            box(canvas, r, radius, fill)
            if (k.kind != "char") glass(canvas, r, radius)
            if (s > 0) {
                val clip = canvas.save()
                canvas.clipRect(r)
                p.color = argb((80 * s).toInt(), accent)
                canvas.drawCircle(k.tx, k.ty, r.width() * (1.2f - s) + 8 * dp, p)
                canvas.restoreToCount(clip)
            }
            val label = if (k.code == "shift" && shift == 2) "⇪" else shown(k)
            val size = if (k.kind == "space" || k.code == "mode") 14f else 23f
            text(canvas, label, r.centerX(), r.centerY(), size, if (active) onAccent else textColor)
            val alt = ALTS[k.code]
            if (alt != null && k.kind == "char") text(canvas, alt, r.right - 7 * dp, r.top + 9 * dp, 10f, argb(140, textColor))
            canvas.restoreToCount(save)
            if (s > 0 && touches.values.none { it.key === k }) {
                k.press = maxOf(0f, s - 0.09f)
                animating = true
            }
        }
        for (t in touches.values) if (t.key.kind == "char") {
            val r = t.key.rect
            val b = RectF(r.centerX() - 27 * dp, r.top - 58 * dp, r.centerX() + 27 * dp, r.top - 4 * dp)
            b.offset(maxOf(0f, -b.left) - maxOf(0f, b.right - width), 0f)
            box(canvas, b, 24 * dp, func)
            glass(canvas, b, 24 * dp)
            val s = if (t.long) ALTS[t.key.code] ?: shown(t.key) else shown(t.key)
            text(canvas, s, b.centerX(), b.centerY(), 30f, textColor)
        }
        if (animating) postInvalidateOnAnimation()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        val pid = e.getPointerId(i)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = e.getX(i)
                val y = e.getY(i)
                keys.firstOrNull { x >= it.rect.left - 3 * dp && x <= it.rect.right + 3 * dp &&
                    y >= it.rect.top - 4 * dp && y <= it.rect.bottom + 4 * dp }?.let { down(pid, it, x, y) }
            }
            MotionEvent.ACTION_MOVE -> for (n in 0 until e.pointerCount) {
                val t = touches[e.getPointerId(n)] ?: continue
                if (t.key.code != " ") continue
                val steps = ((e.getX(n) - t.x) / (14 * dp)).toInt()
                if (steps != 0) {
                    val code = if (steps > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                    repeat(kotlin.math.abs(steps)) { ime.sendDownUpKeyEvents(code) }
                    t.x += steps * 14 * dp
                    t.done = true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> up(pid)
            MotionEvent.ACTION_CANCEL -> cancel()
        }
        invalidate()
        return true
    }

    private fun down(pid: Int, k: Key, x: Float, y: Float) {
        touches.keys.toList().forEach { up(it) }
        k.press = 1f
        k.tx = x
        k.ty = y
        val t = Touch(k, x)
        t.task = Runnable {
            if (k.code == "del") {
                ime.sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
                ui.postDelayed(t.task, 50)
            } else if (k.code in ALTS) {
                t.long = true
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                invalidate()
            }
        }
        touches[pid] = t
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        audio.playSoundEffect(when (k.code) {
            "del" -> AudioManager.FX_KEYPRESS_DELETE
            " " -> AudioManager.FX_KEYPRESS_SPACEBAR
            "enter" -> AudioManager.FX_KEYPRESS_RETURN
            else -> AudioManager.FX_KEYPRESS_STANDARD
        }, 0.5f)
        if (k.code == "del") {
            ime.sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
            t.done = true
        }
        ui.postDelayed(t.task, 350)
    }

    private fun cancel() {
        touches.values.forEach { ui.removeCallbacks(it.task) }
        touches.clear()
    }

    private fun up(pid: Int) {
        val t = touches.remove(pid) ?: return
        ui.removeCallbacks(t.task)
        val k = t.key
        val ic = ime.currentInputConnection
        if (t.done || ic == null) {
            autoCaps()
            return
        }
        when (k.code) {
            "shift" -> {
                val now = SystemClock.uptimeMillis()
                shift = if (now - lastShift < 300) 2 else if (shift > 0) 0 else 1
                lastShift = now
            }
            "lang" -> { lang = if (lang == "ru") "en" else "ru"; page = lang; rebuild() }
            "emoji" -> { page = "emoji"; rebuild() }
            "mode" -> { page = if (page == lang) "sym" else lang; rebuild() }
            "enter" -> ime.sendKeyChar('\n')
            else -> {
                ic.commitText(if (t.long) ALTS[k.code] ?: shown(k) else if (k.kind == "char") shown(k) else k.code, 1)
                if (shift == 1) shift = 0
                autoCaps()
            }
        }
    }

    private fun autoCaps() {
        val ic = ime.currentInputConnection ?: return
        val info = ime.currentInputEditorInfo ?: return
        if (shift != 2) shift = if (ic.getCursorCapsMode(info.inputType) != 0) 1 else 0
    }
}

class GlassIME : InputMethodService() {
    private var board: KeyboardView? = null

    override fun onCreateInputView(): View {
        val view = KeyboardView(this)
        board = view
        val frame = FrameLayout(this)
        frame.addView(view, FrameLayout.LayoutParams(-1, (288 * view.dp).toInt()))
        return frame
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        board?.start()
    }
}

class SetupActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var enable: Button
    private lateinit var choose: Button
    private val imm get() = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(pad, pad, pad, pad)
        status = TextView(this)
        status.textSize = 20f
        enable = Button(this)
        enable.text = "1. Включить GlassKeys"
        enable.setOnClickListener { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
        choose = Button(this)
        choose.text = "2. Сделать основной"
        choose.setOnClickListener { imm.showInputMethodPicker() }
        val field = EditText(this)
        field.hint = "Проверьте клавиатуру здесь"
        listOf(status, enable, choose, field).forEach { box.addView(it) }
        setContentView(box)
        refresh()
    }

    private fun refresh() {
        val enabled = imm.enabledInputMethodList.any { it.packageName == packageName }
        val current = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
        val selected = current.startsWith("$packageName/")
        enable.isEnabled = !enabled
        choose.isEnabled = enabled && !selected
        status.text = if (selected) "Готово, это ваша основная клавиатура"
            else if (enabled) "Теперь выберите клавиатуру" else "Сначала включите клавиатуру в настройках"
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) refresh()
    }
}
