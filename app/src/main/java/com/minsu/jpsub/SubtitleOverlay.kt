package com.minsu.jpsub

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 다른 앱(TVer 등) 위에 뜨는 자막 창. 터치·포커스를 가져가지 않는다.
 * 모든 함수는 메인 스레드에서 부를 것.
 */
class SubtitleOverlay(private val ctx: Context, private val prefs: Prefs) {

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private var root: LinearLayout? = null
    private lateinit var prevTv: TextView
    private lateinit var curTv: TextView
    private lateinit var jaTv: TextView
    private lateinit var dbgTv: TextView

    private var curId = -1L
    private var curKo = ""
    private var curJa = ""
    private var curFinal = false
    private var level = 0f
    private var dbg = ""

    val isShown get() = root != null

    private val clearer = Runnable {
        prevTv.text = ""; prevTv.visibility = View.GONE
        curTv.text = ""; jaTv.text = ""
        curKo = ""; curJa = ""
        refreshVisibility()
    }

    fun canShow() = Settings.canDrawOverlays(ctx)

    fun show(): Boolean {
        if (root != null) return true
        if (!canShow()) return false
        val dp = ctx.resources.displayMetrics.density
        val fs = prefs.fontSp()

        fun tv(sizeSp: Float, color: Int, bold: Boolean): TextView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
            setPadding((14 * dp).toInt(), (3 * dp).toInt(), (14 * dp).toInt(), (3 * dp).toInt())
            // 화면 밖으로 안 나가게 너비 제한 → 자동 줄바꿈
            maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.86).toInt()
        }

        prevTv = tv(fs * 0.78f, Color.parseColor("#CCCCCC"), false).apply { visibility = View.GONE }
        curTv = tv(fs, Color.WHITE, true)
        jaTv = tv(fs * 0.55f, Color.parseColor("#BBD8FF"), false)
        dbgTv = tv(11f, Color.parseColor("#88FF88"), false)

        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.argb(150, 0, 0, 0))
                cornerRadius = 12 * dp
            }
            setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
            addView(prevTv); addView(curTv); addView(jaTv); addView(dbgTv)
        }
        val wrap = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(box, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = (if (prefs.position == 1) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
            y = (36 * dp).toInt()
            x = 0
        }
        return try {
            wm.addView(wrap, lp)
            root = wrap
            refreshVisibility()
            true
        } catch (e: Exception) {
            false
        }
    }

    fun hide() {
        main.removeCallbacks(clearer)
        root?.let { runCatching { wm.removeView(it) } }
        root = null
    }

    /** 일본어(인식) 업데이트 */
    fun setJa(id: Long, ja: String, isFinal: Boolean) {
        if (root == null) return
        switchTo(id)
        if (id != curId) return
        curJa = ja
        curFinal = isFinal
        render()
    }

    /** 한국어(번역) 업데이트 */
    fun setKo(id: Long, ko: String, isFinal: Boolean) {
        if (root == null) return
        if (id < curId) {
            // 이미 다음 문장이 시작됨 → 지난 문장 줄에 넣기
            if (isFinal) { prevTv.text = ko; prevTv.visibility = View.VISIBLE }
            bump(); return
        }
        switchTo(id)
        if (!isFinal && curFinal && curKo.isNotEmpty()) return // 확정 번역을 늦게 온 중간 번역이 덮지 않게
        curKo = ko
        curFinal = isFinal
        render()
    }

    fun setLevel(rms: Float) { level = rms; if (prefs.debug && root != null) renderDbg() }
    fun setDebug(s: String) { dbg = s; if (prefs.debug && root != null) renderDbg() }

    /** 테스트용 */
    fun demo() {
        if (root == null) return
        setJa(1, "今日はいい天気ですね", true)
        setKo(1, "오늘은 날씨가 좋네요", true)
        setJa(2, "テスト字幕が表示されています", false)
        setKo(2, "테스트 자막이 표시되고 있습니다", false)
        setDebug("테스트 자막 — 이게 보이면 오버레이 OK")
    }

    private fun switchTo(id: Long) {
        if (id > curId) {
            if (curKo.isNotEmpty()) { prevTv.text = curKo; prevTv.visibility = View.VISIBLE }
            else if (curJa.isNotEmpty() && prefs.translator == "off") { prevTv.text = curJa; prevTv.visibility = View.VISIBLE }
            curId = id; curKo = ""; curJa = ""; curFinal = false
        }
    }

    private fun render() {
        val translating = prefs.translator != "off"
        if (translating) {
            curTv.text = if (curKo.isEmpty()) "…" else curKo
            jaTv.text = if (prefs.showJa) curJa else ""
        } else {
            curTv.text = curJa
            jaTv.text = ""
        }
        curTv.setTextColor(if (curFinal) Color.WHITE else Color.parseColor("#FFE58A"))
        refreshVisibility()
        bump()
    }

    private fun renderDbg() {
        val bars = (level * 400).toInt().coerceIn(0, 10)
        dbgTv.text = "소리 " + "|".repeat(bars) + ".".repeat(10 - bars) + " " + "%.4f".format(level) + "  " + dbg
        dbgTv.visibility = View.VISIBLE
    }

    private fun refreshVisibility() {
        jaTv.visibility = if (jaTv.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        curTv.visibility = if (curTv.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        dbgTv.visibility = if (prefs.debug) View.VISIBLE else View.GONE
    }

    private fun bump() {
        main.removeCallbacks(clearer)
        main.postDelayed(clearer, 10000)
    }
}
