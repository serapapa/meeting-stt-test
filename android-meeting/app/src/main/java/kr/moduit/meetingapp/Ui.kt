package kr.moduit.meetingapp

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 색. 폰이 다크 모드면 어두운 색, 아니면 밝은 색 (EAMS 데모 라운드형 기준). */
object C {
    var dark = true; private set
    var BG = 0; var PANEL = 0; var LINE = 0; var ROW = 0; var SUNK = 0
    var TEXT = 0; var SUB = 0; var DIM = 0
    var ACCENT = 0; var ACCENT_BG = 0; var ACCTX = 0
    var REC = 0; var OK = 0; var WARN = 0; var PILLON = 0; var PILLONTX = 0

    private fun c(s: String) = Color.parseColor(s)

    fun apply(ctx: Context) {
        val mode = Prefs.get(ctx, "theme", "auto")
        dark = when (mode) {
            "dark" -> true
            "light" -> false
            else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        if (dark) {
            BG = c("#0B0D10"); PANEL = c("#15181D"); LINE = c("#232831"); ROW = c("#1B1F25"); SUNK = c("#0F1216")
            TEXT = c("#F2F4F7"); SUB = c("#9AA3AF"); DIM = c("#6B7280")
            ACCENT = c("#4C8DFF"); ACCENT_BG = c("#14284D"); ACCTX = c("#8AB4FF")
            REC = c("#FF4D4F"); OK = c("#3DD68C"); WARN = c("#F5A524"); PILLON = c("#F2F4F7"); PILLONTX = c("#0B0D10")
        } else {
            BG = c("#F3F5F8"); PANEL = c("#FFFFFF"); LINE = c("#E3E7ED"); ROW = c("#F6F8FB"); SUNK = c("#EDF0F4")
            TEXT = c("#1A1F29"); SUB = c("#5B6573"); DIM = c("#8A93A0")
            ACCENT = c("#1F4FA8"); ACCENT_BG = c("#E8EFFC"); ACCTX = c("#1F4FA8")
            REC = c("#D9363E"); OK = c("#12855A"); WARN = c("#B76E00"); PILLON = c("#FFFFFF"); PILLONTX = c("#1A1F29")
        }
    }

    fun alpha(color: Int, a: Int) = Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
}

fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.tv(text: String, size: Float = 15f, color: Int = C.TEXT, bold: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setLineSpacing(0f, 1.15f)
    }

fun Context.box(bg: Int = C.PANEL, radius: Int = 10, stroke: Int = 0, strokeColor: Int = C.LINE) = GradientDrawable().apply {
    setColor(bg); cornerRadius = dp(radius).toFloat()
    if (stroke > 0) setStroke(dp(stroke), strokeColor)
}

/** 알약 단추. primary=파란 알약, danger=빨간 알약. */
fun Context.btn(text: String, primary: Boolean = false, danger: Boolean = false, onClick: () -> Unit): Button = Button(this).apply {
    this.text = text; isAllCaps = false; textSize = 15f; stateListAnimator = null
    setTypeface(typeface, Typeface.BOLD)
    val bg = when { danger -> C.REC; primary -> C.ACCENT; else -> C.PANEL }
    setTextColor(if (primary || danger) Color.WHITE else C.TEXT)
    background = box(bg, 28, if (primary || danger) 0 else 1)
    setPadding(dp(18), dp(6), dp(18), dp(6))
    setOnClickListener { onClick() }
}

/** 작은 알약 칩. kind: "", "ok", "warn", "acc", "rec" */
fun Context.chip(text: String, kind: String = ""): TextView = tv(text, 12f).apply {
    val (fg, bg, st) = when (kind) {
        "ok" -> Triple(C.OK, C.ROW, C.alpha(C.OK, 0x60))
        "warn" -> Triple(C.WARN, C.ROW, C.alpha(C.WARN, 0x70))
        "acc" -> Triple(C.ACCTX, C.ACCENT_BG, C.alpha(C.ACCENT, 0x70))
        "rec" -> Triple(Color.WHITE, C.REC, C.REC)
        else -> Triple(C.SUB, C.ROW, C.LINE)
    }
    setTextColor(fg); if (kind == "rec") setTypeface(typeface, Typeface.BOLD)
    background = box(bg, 14, 1, st)
    setPadding(dp(10), dp(3), dp(10), dp(3)); maxLines = 1
}

/** 둥근 행 (selected 면 강조색 테두리). */
fun Context.rowBg(selected: Boolean = false) = if (selected) box(C.ACCENT_BG, 10, 2, C.ACCENT) else box(C.ROW, 10)

/** 번호 동그라미. */
fun Context.num(text: String, on: Boolean = false): TextView = tv(text, 12f, if (on) Color.WHITE else C.SUB, true).apply {
    gravity = Gravity.CENTER
    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (on) C.ACCENT else C.SUNK) }
    layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(10) }
}

/** 회색 트랙 + 흰 알약 탭. */
fun Context.tabs(labels: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout = hbox().apply {
    background = box(C.SUNK, 18); setPadding(dp(3), dp(3), dp(3), dp(3))
    labels.forEachIndexed { i, s ->
        val on = i == selected
        addView(tv(s, 13f, if (on) C.PILLONTX else C.SUB, on).apply {
            setPadding(dp(14), dp(5), dp(14), dp(5))
            if (on) background = box(C.PILLON, 16)
            setOnClickListener { onPick(i) }
        })
    }
}

/** 둥근 속성 행: 왼쪽 이름, 오른쪽 값(View). */
fun Context.kv(label: String, value: View, labelColor: Int = C.SUB): LinearLayout = hbox().apply {
    gravity = Gravity.TOP
    background = box(C.ROW, 10); setPadding(dp(12), dp(9), dp(12), dp(9))
    addView(tv(label, 12f, labelColor, true).apply { setPadding(0, dp(2), 0, 0) }, LinearLayout.LayoutParams(dp(92), WRAP))
    addView(value, LinearLayout.LayoutParams(0, WRAP, 1f))
}

fun Context.input(hint: String, multi: Boolean = false, value: String = "", secret: Boolean = false): EditText = EditText(this).apply {
    this.hint = hint; setText(value); setTextColor(C.TEXT); setHintTextColor(C.DIM); textSize = 15f
    background = box(C.PANEL, 8, 1)
    setPadding(dp(12), dp(10), dp(12), dp(10))
    inputType = when {
        secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        multi -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        else -> InputType.TYPE_CLASS_TEXT
    }
    if (multi) { minLines = 3; gravity = Gravity.TOP or Gravity.START }
}

fun Context.vbox(pad: Int = 0): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL; setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
}

fun Context.hbox(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
}

/** 둥근 카드: 머리 줄(제목 + 오른쪽 칸) + 구분선 + 스크롤 본문. */
class Panel(ctx: Context, title: String, scrollable: Boolean = true) {
    val root: LinearLayout = ctx.vbox().apply { background = ctx.box(C.PANEL, 16, 1) ; clipToOutline = true }
    val head: LinearLayout = ctx.hbox().apply { setPadding(ctx.dp(16), 0, ctx.dp(12), 0) }
    val header: TextView = ctx.tv(title, 14f, C.TEXT, true)
    val right: LinearLayout = ctx.hbox()
    val scroll = ScrollView(ctx)
    val content: LinearLayout = ctx.vbox(12)
    init {
        head.addView(header, LinearLayout.LayoutParams(0, WRAP, 1f))
        head.addView(right)
        root.addView(head, LinearLayout.LayoutParams(MATCH, ctx.dp(46)))
        root.addView(View(ctx).apply { setBackgroundColor(C.LINE) }, LinearLayout.LayoutParams(MATCH, 1))
        if (scrollable) {
            scroll.addView(content)
            root.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        } else root.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
    }
    /** 머리 줄 제목 자리에 다른 View(예: 탭)를 넣는다. */
    fun setTitleView(v: View) {
        head.removeViewAt(0)
        head.addView(v, 0, LinearLayout.LayoutParams(0, WRAP, 1f))
    }
}

fun View.detach() { (parent as? ViewGroup)?.removeView(this) }

fun lp(w: Int, h: Int, weight: Float = 0f, margin: Int = 0, ctx: Context? = null) =
    LinearLayout.LayoutParams(w, h, weight).apply { if (ctx != null) setMargins(ctx.dp(margin), ctx.dp(margin), ctx.dp(margin), ctx.dp(margin)) }

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
