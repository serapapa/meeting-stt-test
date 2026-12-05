package kr.moduit.meetingapp

import android.content.Context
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

/** 검은 화면용 색과 화면 조각 만들기 도우미. */
object C {
    val BG = Color.parseColor("#0B0D10")
    val PANEL = Color.parseColor("#15181D")
    val LINE = Color.parseColor("#262B33")
    val TEXT = Color.parseColor("#F2F4F7")
    val SUB = Color.parseColor("#9AA3AF")
    val DIM = Color.parseColor("#6B7280")
    val ACCENT = Color.parseColor("#4C8DFF")
    val ACCENT_BG = Color.parseColor("#14284D")
    val REC = Color.parseColor("#FF4D4F")
    val OK = Color.parseColor("#3DD68C")
    val WARN = Color.parseColor("#F5A524")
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

fun Context.btn(text: String, primary: Boolean = false, onClick: () -> Unit): Button = Button(this).apply {
    this.text = text; isAllCaps = false; textSize = 15f
    setTextColor(if (primary) Color.WHITE else C.TEXT)
    background = box(if (primary) C.ACCENT else C.PANEL, 8, if (primary) 0 else 1)
    setPadding(dp(16), dp(8), dp(16), dp(8))
    setOnClickListener { onClick() }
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

/** 제목 + 스크롤 영역으로 된 패널. content 에 내용을 넣는다. */
class Panel(ctx: Context, title: String) {
    val root: LinearLayout = ctx.vbox(10).apply { background = ctx.box(C.PANEL, 10) }
    val header: TextView = ctx.tv(title, 14f, C.SUB, true)
    val scroll = ScrollView(ctx)
    val content: LinearLayout = ctx.vbox()
    init {
        root.addView(header)
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = ctx.dp(6) })
    }
}

fun View.detach() { (parent as? ViewGroup)?.removeView(this) }

fun lp(w: Int, h: Int, weight: Float = 0f, margin: Int = 0, ctx: Context? = null) =
    LinearLayout.LayoutParams(w, h, weight).apply { if (ctx != null) setMargins(ctx.dp(margin), ctx.dp(margin), ctx.dp(margin), ctx.dp(margin)) }

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
