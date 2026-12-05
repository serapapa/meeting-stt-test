package kr.moduit.meetingapp

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {

    // ---------- 상태 ----------
    private val ui = Handler(Looper.getMainLooper())
    private var index: VaultIndex? = null
    private val indexFile by lazy { File(filesDir, "meeting-index.json.gz") }

    class AgendaItem(val title: String) { var state = 0; var suggested = false }   // 0 대기, 1 진행 중, 2 완료
    class Card(val key: String, var chunkId: Int, var badge: String, var title: String, var points: List<String>,
               var quote: String, var issues: List<String>, var score: Float, val path: String, val noteTitle: String,
               var opened: Boolean = false)
    /** 받아 적은 한 덩어리. wt = 단어마다 화면에 처음 나타난 시각(회의 시작부터 ms). */
    class Line(val ms: Long, val text: String, val filled: Boolean, val wt: LongArray = LongArray(0))

    private var meetingName = ""
    private var scope = ""
    private var participants = ""
    private var meetingPlace = ""
    private val agenda = ArrayList<AgendaItem>()
    private val lines = ArrayList<Line>()
    private val pending = StringBuilder()
    private var lastPartial = ""
    private val cards = ArrayList<Card>()
    private var selectedKey: String? = null
    private var nextQueries = listOf<String>()
    private var recognizer: LiveRecognizer? = null
    private var meetingStart = 0L
    private var inFlight = false
    private var lastCallAt = 0L
    private var lastSentLen = 0
    private var calls = 0
    private var statusText = ""
    private var inMeeting = false
    private var isNew = false            // 예정 없던 신규 회의 → 끝날 때 정보 입력
    class Term(val term: String, val query: String, val why: String, val at: Long = 0)
    private val terms = ArrayList<Term>()

    // 회의 화면 패널
    private lateinit var agendaPanel: Panel
    private lateinit var logPanel: Panel
    private lateinit var cardsPanel: Panel
    private lateinit var detailPanel: Panel
    private lateinit var recView: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var footer: TextView
    private lateinit var endBtn: TextView
    private lateinit var logText: TextView

    private val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 앱이 멈추면 오류 내용을 남겼다가 다음에 열 때 보여 준다
        val crashFile = File(filesDir, "crash.txt")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { crashFile.writeText(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date()) + "\n" + android.util.Log.getStackTraceString(e)) } catch (_: Exception) {}
            prev?.uncaughtException(t, e)
        }
        File(cacheDir, "meeting.pcm").delete()   // 지난번 남은 임시 소리가 있으면 지운다
        C.apply(this)
        setTheme(if (C.dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        applyBars()
        val need = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CALENDAR, Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 2)
        showHome()
        if (indexFile.exists()) loadIndex { if (screen == "home") showHome() }
        autoIndex()
        if (crashFile.exists()) {
            val txt = crashFile.readText(); crashFile.delete()
            android.app.AlertDialog.Builder(this, dialogTheme()).setTitle("지난번에 앱이 멈췄어요")
                .setMessage("이 내용을 복사해서 보내 주세요.\n\n" + txt.take(3000))
                .setPositiveButton("복사") { _, _ ->
                    (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("crash", txt))
                }.setNegativeButton("닫기", null).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (screen == "home") showHome()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val wasDark = C.dark
        C.apply(this)
        if (wasDark != C.dark) {
            // 폰의 다크 모드가 바뀜 → 색을 바꿔 다시 그린다
            applyBars()
            if (inMeeting) { buildMeetingViews(); layoutMeeting(); renderAll(); return }
        }
        if (inMeeting) layoutMeeting() else if (screen == "home") showHome() else if (screen == "settings") showSettings()
    }

    private fun applyBars() {
        window.decorView   // 창 바탕을 먼저 만들어야 상태 표시줄 설정이 된다 (없으면 앱이 멈춤)
        window.statusBarColor = C.BG
        window.navigationBarColor = C.BG
        val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (C.dark) 0 else light, light)
        window.decorView.setBackgroundColor(C.BG)
    }

    private fun themed(): android.content.Context =
        android.view.ContextThemeWrapper(this, if (C.dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)

    private fun dialogTheme() = if (C.dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ---------- 색인 (앱을 열 때 자동 확인) ----------
    private var indexStatus: TextView? = null

    private fun indexLabel(): String {
        val idx = index ?: return if (indexFile.exists()) "색인 여는 중…" else "색인 없음 — 설정에서 깃허브 토큰을 넣으면 자동으로 받아요"
        return "색인 최신 · 노트 ${"%,d".format(idx.notes.size)}개 · ${idx.built.take(16).replace('T', ' ')} 기준"
    }

    private fun loadIndex(then: (() -> Unit)? = null) {
        thread {
            try {
                val idx = VaultIndex.load(indexFile)
                ui.post { index = idx; indexStatus?.text = indexLabel(); then?.invoke() }
            } catch (e: Exception) { ui.post { indexStatus?.text = "색인 열기 실패: ${e.message}" } }
        }
    }

    /** 새 색인이 있으면 조용히 받아서 바꾼다. */
    private fun autoIndex(force: Boolean = false) {
        val token = Prefs.get(this, Prefs.GH_TOKEN)
        if (token.isEmpty()) return
        thread {
            try {
                val gh = GitHub(token, Prefs.repo(this))
                val (stamp, url) = gh.indexAsset()
                if (!force && stamp == Prefs.get(this, Prefs.INDEX_STAMP) && indexFile.exists()) return@thread
                ui.post { indexStatus?.text = "새 색인 내려받는 중…" }
                val tmp = File(filesDir, "meeting-index.tmp")
                gh.download(url, tmp)
                tmp.renameTo(indexFile)
                Prefs.set(this, Prefs.INDEX_STAMP, stamp)
                loadIndex()
            } catch (e: Exception) { ui.post { indexStatus?.text = indexLabel() + " (새 색인 확인 실패)" } }
        }
    }

    private fun scopeList(): List<String> = listOf("전체") + (index?.scopes() ?: emptyList())

    private fun scopeSpinner(selected: String): Spinner {
        val sp = Spinner(themed()).apply { background = box(C.PANEL, 8, 1) }
        val list = ArrayList(scopeList())
        if (selected.isNotEmpty() && selected !in list) list.add(selected)
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list)
        val pos = list.indexOf(selected.ifEmpty { "전체" })
        if (pos >= 0) sp.setSelection(pos)
        return sp
    }

    private fun setSpinner(sp: Spinner, value: String) {
        @Suppress("UNCHECKED_CAST")
        val ad = sp.adapter as ArrayAdapter<String>
        var pos = (0 until ad.count).firstOrNull { ad.getItem(it) == value.ifEmpty { "전체" } } ?: -1
        if (pos < 0 && value.isNotEmpty()) { ad.add(value); pos = ad.count - 1 }
        if (pos >= 0) sp.setSelection(pos)
    }

    private fun spinnerScope(sp: Spinner): String = sp.selectedItem?.toString()?.takeIf { it != "전체" } ?: ""

    /** 일정 제목·메모에 나온 말로 프로젝트 폴더를 대강 맞춘다 (배지용). */
    private fun guessScope(text: String): String {
        val t = text.lowercase()
        val list = index?.scopes() ?: return ""
        list.firstOrNull { t.contains(it.substringAfterLast('/').lowercase()) }?.let { return it }
        if (t.contains("eams") || t.contains("이엠에스")) list.firstOrNull { it.endsWith("EA시스템") }?.let { return it }
        return ""
    }

    // ---------- 1. 첫 화면: 캘린더에서 회의 고르기 ----------
    private var dayOffset = 0
    private val dayFmt = SimpleDateFormat("M월 d일 (E)", Locale.KOREA)
    private val hm = SimpleDateFormat("HH:mm", Locale.KOREA)

    private fun twoColumns(left: View, right: View): View {
        val w = resources.configuration.screenWidthDp
        val root: LinearLayout
        for (v in listOf(left, right)) { v.background = box(C.PANEL, 16, 1); v.setPadding(dp(16), dp(14), dp(16), dp(14)) }
        if (w >= 480) {
            root = hbox().apply { gravity = Gravity.TOP; setPadding(dp(12), dp(12), dp(12), dp(12)); setBackgroundColor(C.BG) }
            root.addView(left, lp(0, MATCH, 1f).apply { rightMargin = dp(12) })
            root.addView(right, lp(0, MATCH, 2f))
            return root
        }
        // 커버 화면: 위아래로 쌓고, 오른쪽(목록·입력) 칸이 남은 높이를 쓴다
        root = vbox(12).apply { setBackgroundColor(C.BG) }
        root.addView(left, lp(MATCH, WRAP))
        root.addView(right, lp(MATCH, 0, 1f).apply { topMargin = dp(12) })
        return root
    }

    private var screen = "home"

    private fun showHome() {
        screen = "home"; inMeeting = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val day = Date(System.currentTimeMillis() + dayOffset * 86400000L)

        val left = vbox(0)
        left.addView(tv("회의 비서", 22f, C.TEXT, true))
        left.addView(tv(dayFmt.format(day), 15f, C.SUB).apply { setPadding(0, dp(4), 0, dp(12)) })
        left.addView(tabs(listOf("오늘", "내일"), dayOffset) { dayOffset = it; showHome() }, lp(WRAP, WRAP))
        left.addView(btn("＋ 신규 회의 — 바로 시작", primary = true) { startNewMeeting() }, lp(MATCH, dp(56)).apply { topMargin = dp(16) })
        left.addView(tv("신규 회의는 이름·안건 없이 시작하고, 끝날 때 입력해요.", 13f, C.DIM).apply { setPadding(0, dp(6), 0, 0) })
        left.addView(View(this), lp(MATCH, 0, 1f))
        indexStatus = tv(indexLabel(), 13f, C.TEXT)
        left.addView(kv("색인", indexStatus!!).apply { (getChildAt(0).layoutParams as LinearLayout.LayoutParams).width = dp(44) }, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        left.addView(btn("설정") { showSettings() }, lp(MATCH, dp(48)).apply { topMargin = dp(8) })

        val right = vbox()
        val head = tv("", 15f, C.TEXT, true)
        right.addView(head)
        val list = vbox()
        right.addView(ScrollView(this).apply { addView(list) }, lp(MATCH, 0, 1f).apply { topMargin = dp(8) })

        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            head.text = "캘린더"
            list.addView(tv("캘린더 일정을 보려면 권한이 필요해요.", 14f, C.SUB))
            list.addView(btn("캘린더 권한 허용") { requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), 2) }, lp(WRAP, dp(44)).apply { topMargin = dp(8) })
        } else {
            head.text = (if (dayOffset == 0) "오늘" else "내일") + " 일정 불러오는 중…"
            thread {
                val events = try { CalendarRepo.day(this, dayOffset) } catch (e: Exception) { null }
                ui.post {
                    if (screen != "home") return@post
                    if (events == null) { head.text = "일정을 읽지 못했어요"; return@post }
                    head.text = (if (dayOffset == 0) "오늘" else "내일") + " 일정 ${events.size}건 — 회의를 고르세요"
                    if (events.isEmpty()) list.addView(tv("일정이 없어요. 왼쪽 [신규 회의]로 시작하세요.", 14f, C.DIM))
                    events.forEach { ev -> list.addView(eventRow(ev), lp(MATCH, WRAP).apply { bottomMargin = dp(6) }) }
                }
            }
        }
        setContentView(twoColumns(left, right))
    }

    private fun eventRow(ev: CalendarRepo.Event): View {
        val row = hbox().apply { gravity = Gravity.TOP; background = rowBg(); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        val time = if (ev.allDay) "종일" else hm.format(Date(ev.begin)) + "\n" + hm.format(Date(ev.end))
        row.addView(tv(time, 14f, C.ACCTX, true), lp(dp(56), WRAP))
        val col = vbox()
        col.addView(tv(ev.title.ifBlank { "(제목 없음)" }, 16f, C.TEXT, true).apply { maxLines = 2 })
        val sub = listOfNotNull(ev.location.takeIf { it.isNotBlank() }, ev.memo.lines().firstOrNull { it.isNotBlank() }?.trim()).joinToString(" · ")
        if (sub.isNotEmpty()) col.addView(tv(sub, 13f, C.SUB).apply { maxLines = 2 })
        val g = guessScope(ev.title + " " + ev.memo)
        if (g.isNotEmpty()) col.addView(chip("📁 " + g.substringAfterLast('/'), "ok"), lp(WRAP, WRAP).apply { topMargin = dp(6) })
        row.addView(col, lp(0, WRAP, 1f))
        row.addView(tv("›", 22f, C.DIM))
        row.setOnClickListener { showSetup(ev) }
        return row
    }

    // ---------- 2. 회의 준비: 캘린더 메모로 미리 채움 ----------
    private fun showSetup(ev: CalendarRepo.Event) {
        screen = "setup"
        val left = vbox(0)
        left.addView(tv("‹ 일정 목록", 14f, C.ACCTX).apply { setPadding(0, 0, 0, dp(10)); setOnClickListener { showHome() } })
        left.addView(tv(ev.title.ifBlank { "(제목 없음)" }, 19f, C.TEXT, true))
        val whenTxt = if (ev.allDay) "종일" else hm.format(Date(ev.begin)) + " ~ " + hm.format(Date(ev.end))
        left.addView(tv(whenTxt + (if (ev.location.isNotBlank()) " · " + ev.location else ""), 13f, C.SUB).apply { setPadding(0, dp(4), 0, dp(12)) })
        left.addView(tv("캘린더 메모", 13f, C.SUB, true))
        val memoBox = tv(ev.memo.ifBlank { "(메모 없음)" }, 13f, C.SUB).apply { background = box(C.SUNK, 10); setPadding(dp(12), dp(10), dp(12), dp(10)) }
        left.addView(ScrollView(this).apply { addView(memoBox) }, lp(MATCH, 0, 1f).apply { topMargin = dp(4) })
        val startBtn = btn("● 회의 시작", primary = true) {}
        left.addView(startBtn, lp(MATCH, dp(56)).apply { topMargin = dp(12) })

        val right = vbox()
        val status = tv("", 13f, C.WARN)
        right.addView(status)
        val form = vbox()
        right.addView(ScrollView(this).apply { addView(form) }, lp(MATCH, 0, 1f))
        fun label(s: String) = form.addView(tv(s, 12f, C.SUB, true), lp(MATCH, WRAP).apply { topMargin = dp(14); bottomMargin = dp(4) })
        label("회의 이름")
        val nameIn = input("예: EAMS_기술협상2차", value = ev.title.trim().replace(' ', '_'))
        form.addView(nameIn)
        label("프로젝트 (이 폴더 자료를 먼저 추천)")
        val sp = scopeSpinner(guessScope(ev.title + " " + ev.memo))
        form.addView(sp, lp(MATCH, dp(48)))
        label("안건 (한 줄에 하나)")
        val agendaIn = input("예:\n인터페이스 대상 확정", multi = true).apply { minLines = 9 }
        form.addView(agendaIn)
        label("참석자 (한 줄에 한 명)")
        val peopleIn = input("예:\n최영민 과장 현업", multi = true, value = ev.attendees.joinToString("\n"))
        form.addView(peopleIn)

        // 메모를 Claude로 풀어 채운다 (같은 일정·같은 메모면 저장해 둔 결과 재사용)
        val cacheKey = "fill:${ev.id}:${(ev.title + ev.memo + ev.attendees).hashCode()}"
        fun apply(o: JSONObject, note: String) {
            o.optString("name").takeIf { it.isNotBlank() }?.let { nameIn.setText(it) }
            setSpinner(sp, o.optString("scope"))
            o.optJSONArray("agenda")?.let { a -> if (a.length() > 0) agendaIn.setText((0 until a.length()).joinToString("\n") { a.optString(it) }) }
            o.optJSONArray("people")?.let { a -> if (a.length() > 0) peopleIn.setText((0 until a.length()).joinToString("\n") { a.optString(it) }) }
            status.text = note
        }
        val cached = Prefs.get(this, cacheKey)
        val key = Prefs.get(this, Prefs.CLAUDE_KEY)
        when {
            cached.isNotEmpty() -> apply(JSONObject(cached), "캘린더 메모에서 채웠어요. 고칠 곳만 고치세요.")
            key.isEmpty() -> { agendaIn.setText(ev.memo.trim()); status.text = "Claude 키가 없어 메모를 그대로 넣었어요." }
            else -> {
                status.text = "캘린더 메모에서 채우는 중…"
                val sys = """
너는 라이언(유인우)의 회의 비서다. 구글 캘린더 일정의 제목·메모·참석자를 읽고 회의 준비 정보를 채운다.
- 메모에 없는 안건·참석자는 만들지 않는다. 메모가 비어 있으면 안건은 빈 목록.
- scope는 아래 폴더 목록 중 하나를 그대로 고른다. 확실하지 않으면 빈 문자열.
- EAMS·이엠에스·IBK 자산관리 = 모두잇/SI/EA시스템 관련.
폴더 목록:
${(index?.scopes() ?: emptyList()).joinToString("\n")}
""".trimIndent()
                val user = "제목: ${ev.title}\n시간: $whenTxt\n장소: ${ev.location}\n참석자(캘린더): ${ev.attendees.joinToString(", ").ifEmpty { "(없음)" }}\n메모:\n${ev.memo.ifBlank { "(없음)" }}"
                thread {
                    try {
                        val o = Claude(key).fillMeeting(sys, user)
                        Prefs.set(this, cacheKey, o.toString())
                        ui.post { if (screen == "setup") apply(o, "캘린더 메모에서 채웠어요. 고칠 곳만 고치세요.") }
                    } catch (e: Exception) {
                        ui.post { if (screen == "setup") { if (agendaIn.text.isEmpty()) agendaIn.setText(ev.memo.trim()); status.text = "자동 채우기 실패 — 메모를 그대로 넣었어요 (${e.message?.take(60)})" } }
                    }
                }
            }
        }

        startBtn.setOnClickListener {
            if (!readyToRecord()) return@setOnClickListener
            isNew = false; meetingPlace = ev.location
            meetingName = nameIn.text.toString().trim().ifEmpty { "회의" }
            scope = spinnerScope(sp)
            participants = peopleIn.text.toString().trim()
            agenda.clear()
            agendaIn.text.toString().lines().map { it.trim().trimStart('-', '•', '·', ' ') }.filter { it.isNotEmpty() }.forEach { agenda.add(AgendaItem(it)) }
            if (agenda.isNotEmpty()) agenda[0].state = 1
            startMeeting()
        }
        setContentView(twoColumns(left, right))
    }

    private fun readyToRecord(): Boolean {
        if (Prefs.get(this, Prefs.CLAUDE_KEY).isEmpty()) toast("Claude 키가 없어 받아 적기만 해요 (설정에서 넣으면 자료 추천이 켜져요)")
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return false
        }
        return true
    }

    private fun startNewMeeting() {
        if (!readyToRecord()) return
        isNew = true
        meetingName = "신규회의"; scope = ""; participants = ""; meetingPlace = ""; agenda.clear()
        startMeeting()
    }

    private fun showSettings() {
        screen = "settings"
        val root = vbox(20).apply { setBackgroundColor(C.BG) }
        val scroll = ScrollView(this).apply { setBackgroundColor(C.BG); addView(root) }
        root.addView(tv("설정", 22f, C.TEXT, true))
        root.addView(tv("값은 이 폰 안에만 저장됩니다.", 13f, C.SUB))
        fun field(label: String, key: String, hint: String, secret: Boolean): android.widget.EditText {
            root.addView(tv(label, 14f, C.SUB, true), lp(MATCH, WRAP).apply { topMargin = dp(16) })
            val e = input(hint, value = Prefs.get(this, key), secret = secret)
            root.addView(e); return e
        }
        val k = field("Claude API 키", Prefs.CLAUDE_KEY, "sk-ant-…", true)
        val g = field("깃허브 토큰 (ryan-archive 읽기·쓰기)", Prefs.GH_TOKEN, "github_pat_…", true)
        val r = field("볼트 저장소", Prefs.GH_REPO, "serapapa/ryan-archive", false)
        if (r.text.isEmpty()) r.setText("serapapa/ryan-archive")
        root.addView(tv("화면 밝기", 14f, C.SUB, true), lp(MATCH, WRAP).apply { topMargin = dp(16); bottomMargin = dp(6) })
        val modes = listOf("auto", "dark", "light")
        root.addView(tabs(listOf("폰 설정 따라", "항상 어둡게", "항상 밝게"), modes.indexOf(Prefs.get(this, "theme", "auto")).coerceAtLeast(0)) {
            Prefs.set(this, "theme", modes[it]); C.apply(this); applyBars(); showSettings()
        }, lp(WRAP, WRAP))
        val row = hbox()
        row.addView(btn("저장", primary = true) {
            Prefs.set(this, Prefs.CLAUDE_KEY, k.text.toString().trim())
            Prefs.set(this, Prefs.GH_TOKEN, g.text.toString().trim())
            Prefs.set(this, Prefs.GH_REPO, r.text.toString().trim())
            toast("저장했습니다"); showHome(); autoIndex()
        })
        row.addView(View(this), lp(dp(8), 1))
        row.addView(btn("색인 다시 받기") { toast("새 색인을 받아요"); showHome(); autoIndex(force = true) })
        row.addView(View(this), lp(dp(8), 1))
        row.addView(btn("돌아가기") { showHome() })
        root.addView(row, lp(MATCH, WRAP).apply { topMargin = dp(20) })
        setContentView(scroll)
    }

    // ---------- 회의 화면 ----------
    private fun startMeeting() {
        inMeeting = true; screen = "meeting"; terms.clear(); selectedWeb = null; topic = ""; driveRecs.clear()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lines.clear(); pending.setLength(0); lastPartial = ""; cards.clear(); selectedKey = null
        nextQueries = emptyList(); calls = 0; lastSentLen = 0; lastCallAt = 0; inFlight = false
        buildMeetingViews()
        layoutMeeting()
        renderAll()

        meetingStart = System.currentTimeMillis()
        pcmFile.delete(); utts = null; speakerNames = emptyMap(); spkState = "none"
        recognizer = LiveRecognizer(this, pcmFile,
            onPartial = { t -> ui.post { onPartial(t) } },
            onFinal = { t, ms -> ui.post { onFinal(t, ms) } },
            onStatus = { s -> ui.post { statusText = s; renderFooter() } })
        if (recognizer?.start() != true) toast("마이크를 시작하지 못했습니다")
        ui.post(ticker)
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!inMeeting) return
            val sec = (System.currentTimeMillis() - meetingStart) / 1000
            recView.text = "● REC %02d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60)
            levelBar.progress = recognizer?.level ?: 0
            maybeAnalyze()
            ui.postDelayed(this, 1000)
        }
    }

    private var cardTab = 0   // 0 추천 자료, 1 용어
    private lateinit var statChips: LinearLayout

    /** 회의 화면 부품을 지금 색으로 만든다 (처음, 그리고 다크 모드가 바뀔 때). */
    private fun buildMeetingViews() {
        webView?.destroy(); webView = null; webLoaded = ""
        agendaPanel = Panel(this, "안건")
        logPanel = Panel(this, "실시간 대화")
        cardsPanel = Panel(this, "추천 자료")
        detailPanel = Panel(this, "선택한 내용")
        logText = tv("", 14f, C.TEXT)
        logPanel.content.addView(logText)
        logPanel.right.addView(chip("● 듣는 중", "ok"))
        recView = chip("● REC 00:00:00", "rec")
        levelBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(C.OK)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(C.SUNK)
        }
        footer = tv("", 11f, C.DIM).apply { maxLines = 1; setPadding(dp(6), 0, dp(6), 0) }
        statChips = hbox()
        endBtn = btn("■ 회의 종료", danger = true) { confirmEnd() }.apply { textSize = 13f; setPadding(dp(16), 0, dp(16), 0) }
    }

    private fun renderAll() { renderAgenda(); renderCards(); renderDetail(); renderLog(); renderFooter() }

    /** 회의 종료: 확인창으로 한 번 더 묻는다. */
    private fun confirmEnd() {
        android.app.AlertDialog.Builder(this, dialogTheme())
            .setTitle("회의를 끝낼까요?")
            .setMessage(if (isNew) "받아 적기를 멈추고, 대화에서 회의 정보를 정리해요." else "받아 적기를 멈추고 회의록을 만들어요.")
            .setNegativeButton("계속하기", null)
            .setPositiveButton("회의 종료") { _, _ -> if (inMeeting) endMeeting() }
            .show()
    }

    private fun layoutMeeting() {
        listOf(agendaPanel.root, logPanel.root, cardsPanel.root, detailPanel.root, recView, levelBar, footer, endBtn, statChips).forEach { it.detach() }
        val w = resources.configuration.screenWidthDp
        val root = vbox(12).apply { setBackgroundColor(C.BG) }
        // 위쪽 막대 카드: REC · 소리 · 회의 이름 · 프로젝트 · 숫자 칩 · 종료
        val top = hbox().apply { background = box(C.PANEL, 16, 1); setPadding(dp(14), 0, dp(10), 0) }
        top.addView(recView)
        top.addView(levelBar, lp(dp(64), dp(8)).apply { leftMargin = dp(10); rightMargin = dp(10) })
        if (w >= 480) top.addView(tv(if (isNew) "신규 회의" else meetingName, 15f, C.TEXT, true).apply { maxLines = 1 }, lp(WRAP, WRAP).apply { rightMargin = dp(8) })
        val badge = if (isNew) chip("정보는 끝날 때 입력", "warn") else chip("📁 " + (if (scope.isEmpty()) "전체" else scope.substringAfterLast('/')), "ok")
        top.addView(badge)
        top.addView(View(this), lp(0, 1, 1f))
        if (w >= 600) top.addView(statChips, lp(WRAP, WRAP).apply { rightMargin = dp(8) })
        if (w >= 480) top.addView(endBtn, lp(WRAP, dp(38)))
        root.addView(top, lp(MATCH, dp(56)))
        val body: LinearLayout
        if (w >= 480) {
            // 펼친 화면(가로·세로 모두): 2×2 — 좌:우 1:2, 상:하 1:1, 카드 사이 12dp
            body = hbox().apply { gravity = Gravity.TOP }
            val left = vbox(); val right = vbox()
            left.addView(agendaPanel.root, lp(MATCH, 0, 1f).apply { bottomMargin = dp(12) })
            left.addView(logPanel.root, lp(MATCH, 0, 1f))
            right.addView(cardsPanel.root, lp(MATCH, 0, 1f).apply { bottomMargin = dp(12) })
            right.addView(detailPanel.root, lp(MATCH, 0, 1f))
            body.addView(left, lp(0, MATCH, 1f).apply { rightMargin = dp(12) })
            body.addView(right, lp(0, MATCH, 2f))
        } else { // 커버 화면: 추천 + 선택한 내용
            body = vbox()
            body.addView(cardsPanel.root, lp(MATCH, 0, 40f).apply { bottomMargin = dp(12) })
            body.addView(detailPanel.root, lp(MATCH, 0, 60f))
        }
        root.addView(body, lp(MATCH, 0, 1f).apply { topMargin = dp(12) })
        root.addView(footer, lp(MATCH, WRAP).apply { topMargin = dp(6) })
        if (w < 480) root.addView(endBtn, lp(MATCH, dp(48)).apply { topMargin = dp(8) })
        setContentView(root)
    }

    private fun renderFooter() {
        footer.text = statusText + if (inFlight) "  · 분석 중…" else ""
        statChips.removeAllViews()
        listOf("문장 ${lines.size}", "자료 ${cards.size}", "분석 ${calls}회").forEach {
            statChips.addView(chip(it), lp(WRAP, WRAP).apply { leftMargin = dp(6) })
        }
    }

    // ---------- 받아 적기 ----------
    private val curTimes = ArrayList<Long>()    // 지금 임시 글자의 단어별 시각
    private val pendTimes = ArrayList<Long>()   // pending 에 넘어간 단어들의 시각

    private fun wordCount(t: String) = t.split(Regex("\\s+")).count { it.isNotEmpty() }

    private fun onPartial(t: String) {
        val now = System.currentTimeMillis() - meetingStart
        if (lastPartial.isNotEmpty() && !t.startsWith(lastPartial.take(minOf(4, lastPartial.length)))) {
            pending.append(lastPartial).append(' ')
            pendTimes.addAll(curTimes); curTimes.clear()
        }
        val n = wordCount(t)
        while (curTimes.size < n) curTimes.add(now)
        while (curTimes.size > n) curTimes.removeAt(curTimes.size - 1)
        lastPartial = t
        renderLog()
    }

    /** 확정 글자의 단어 수에 맞춰, 임시 글자 때 잰 단어 시각을 나눠 붙인다. */
    private fun takeTimes(text: String, fallback: Long): LongArray {
        val times = pendTimes + curTimes
        pendTimes.clear(); curTimes.clear()
        val n = wordCount(text)
        return LongArray(n) { i -> if (times.isEmpty()) fallback else times[minOf(i * times.size / maxOf(n, 1), times.size - 1)] }
    }

    private fun onFinal(t: String, ms: Long) {
        val text = if (t.isNotBlank()) t else (pending.toString() + lastPartial).trim()
        val wt = takeTimes(text, ms)
        if (text.isNotEmpty()) lines.add(Line(ms, text, t.isBlank(), wt))
        pending.setLength(0); lastPartial = ""
        renderLog(); renderFooter()
    }

    private fun liveText(): String = (lines.joinToString(" ") { it.text } + " " + pending + lastPartial).trim()

    private fun renderLog() {
        val sb = android.text.SpannableStringBuilder()
        for (l in lines.takeLast(6)) sb.append(l.text).append("\n\n")
        val live = (pending.toString() + lastPartial).trim()
        if (live.isNotEmpty()) {
            val s = sb.length
            sb.append(live)
            sb.setSpan(android.text.style.ForegroundColorSpan(C.SUB), s, sb.length, 0)
        }
        logText.text = sb
        logPanel.scroll.post { logPanel.scroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- 안건 ----------
    private fun renderAgenda() {
        val holder = agendaPanel.content; holder.removeAllViews()
        val left = agenda.count { it.state != 2 }
        agendaPanel.right.removeAllViews()
        if (agenda.isNotEmpty()) agendaPanel.right.addView(chip("잔여 $left/${agenda.size}"))
        if (agenda.isEmpty()) holder.addView(tv(if (isNew) "신규 회의 — 다룬 안건은 끝날 때 대화에서 정리해요" else "등록된 안건 없음", 13f, C.DIM))
        agenda.forEachIndexed { i, a ->
            val row = hbox().apply { background = rowBg(a.state == 1); setPadding(dp(10), dp(9), dp(10), dp(9)) }
            row.addView(num(if (a.state == 2) "✓" else "${i + 1}", a.state == 1))
            val t = tv(a.title, 14f, when (a.state) { 2 -> C.DIM; 1 -> C.TEXT; else -> C.TEXT }, a.state == 1)
            if (a.state == 2) t.paintFlags = t.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            row.addView(t, lp(0, WRAP, 1f))
            if (a.suggested && a.state != 2) {
                row.addView(chip("완료?", "warn").apply { setOnClickListener { a.state = 2; a.suggested = false; renderAgenda() } })
            }
            row.setOnClickListener { a.state = (a.state + 1) % 3; a.suggested = false; renderAgenda() }
            holder.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
    }

    // ---------- 추천 자료 / 용어 (탭) ----------
    private fun renderCards() {
        val holder = cardsPanel.content; holder.removeAllViews()
        cardsPanel.setTitleView(tabs(listOf("추천 자료 ${cards.size}", "검색 추천 ${terms.size}"), cardTab) { cardTab = it; renderCards() }.let { t ->
            hbox().apply { addView(t) }
        })
        cardsPanel.right.removeAllViews()
        cardsPanel.right.addView(tv(if (scope.isNotEmpty()) "${scope.substringAfterLast('/')} 안에서만" else "볼트 전체", 12f, C.SUB))
        if (cardTab == 1) { renderTerms(holder); return }
        if (cards.isEmpty() && driveRecs.isEmpty()) holder.addView(tv(if (index == null) "색인이 없어 자료 추천은 쉬어요 (검색 추천은 동작해요)" else "대화가 쌓이면 관련 자료를 찾아 보여 드려요.", 13f, C.DIM))
        val sel = selectedKey ?: cards.firstOrNull()?.key
        cards.take(6).forEachIndexed { i, c ->
            val on = c.key == sel
            val row = hbox().apply { background = rowBg(on); setPadding(dp(10), dp(9), dp(10), dp(9)) }
            row.addView(num("${i + 1}", on))
            row.addView(chip(c.badge, if (on) "acc" else ""), lp(WRAP, WRAP).apply { rightMargin = dp(8) })
            row.addView(tv(c.title, 15f, C.TEXT, on).apply { maxLines = 2 }, lp(0, WRAP, 1f))
            row.setOnClickListener { selectedKey = c.key; selectedWeb = null; renderCards(); renderDetail() }
            holder.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
        if (driveRecs.isNotEmpty()) {
            holder.addView(tv("드라이브 문서", 12f, C.SUB, true).apply { setPadding(dp(4), dp(8), 0, dp(4)) })
            driveRecs.forEach { f ->
                val row = hbox().apply { background = rowBg(); setPadding(dp(10), dp(8), dp(10), dp(8)) }
                row.addView(tv("📄", 16f), lp(WRAP, WRAP).apply { rightMargin = dp(8) })
                val col = vbox()
                col.addView(tv(f.name, 14f, C.TEXT, true).apply { maxLines = 1 })
                col.addView(tv("${f.folder} · ${f.date}", 12f, C.SUB).apply { maxLines = 1 })
                row.addView(col, lp(0, WRAP, 1f))
                row.addView(chip("열기 ↗", "acc"))
                row.setOnClickListener { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(f.url))) } catch (_: Exception) { toast("드라이브를 열지 못했어요") } }
                holder.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
            }
        }
    }

    private var selectedWeb: Term? = null
    private var webView: android.webkit.WebView? = null
    private var webLoaded = ""

    private fun searchUrl(q: String) = "https://www.google.com/search?q=" + URLEncoder.encode(q, "UTF-8")

    /** 맥락에서 나온 검색 추천 → 누르면 아래 '선택한 내용' 칸에 구글 검색 결과를 바로 띄운다. */
    private fun renderTerms(holder: LinearLayout) {
        if (terms.isEmpty()) holder.addView(tv("논의 맥락에서 웹으로 찾아볼 만한 주제가 나오면 여기에 추천해요.", 13f, C.DIM))
        terms.forEach { t ->
            val on = selectedWeb === t
            val row = hbox().apply { background = rowBg(on); setPadding(dp(12), dp(10), dp(12), dp(10)) }
            val col = vbox()
            val head = hbox()
            head.addView(tv(t.term, 15f, C.TEXT, true), lp(0, WRAP, 1f))
            head.addView(tv(msLabel(t.at).substring(3), 12f, C.DIM))
            col.addView(head)
            col.addView(tv("🔍 ${t.query}", 13f, C.ACCTX))
            if (t.why.isNotBlank()) col.addView(tv(t.why, 12f, C.SUB).apply { maxLines = 2 })
            row.addView(col, lp(0, WRAP, 1f))
            row.setOnClickListener { selectedWeb = t; selectedKey = null; renderCards(); renderDetail() }
            holder.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): android.webkit.WebView {
        webView?.let { return it }
        val w = android.webkit.WebView(this).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            settings.isAlgorithmicDarkeningAllowed = C.dark
            webViewClient = android.webkit.WebViewClient()   // 링크를 눌러도 앱 안에서 연다
            visibility = View.GONE
        }
        detailPanel.root.addView(w, lp(MATCH, 0, 1f))
        webView = w
        return w
    }

    private fun renderDetail() {
        val holder = detailPanel.content; holder.removeAllViews()
        detailPanel.right.removeAllViews()
        val web = selectedWeb
        if (web != null) {
            val w = ensureWebView()
            detailPanel.header.text = "구글 검색"
            detailPanel.setTitleView(tv("🔍 ${web.query}", 14f, C.TEXT, true).apply { maxLines = 1 })
            detailPanel.right.addView(chip("브라우저로 ↗", "acc").apply {
                setOnClickListener { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(w.url ?: searchUrl(web.query)))) } catch (_: Exception) {} }
            })
            detailPanel.right.addView(chip("닫기").apply { setOnClickListener { selectedWeb = null; renderCards(); renderDetail() } }, lp(WRAP, WRAP).apply { leftMargin = dp(6) })
            detailPanel.scroll.visibility = View.GONE; w.visibility = View.VISIBLE
            val url = searchUrl(web.query)
            if (webLoaded != url) { webLoaded = url; w.loadUrl(url) }
            return
        }
        webView?.visibility = View.GONE; detailPanel.scroll.visibility = View.VISIBLE
        detailPanel.setTitleView(tv("선택한 내용", 14f, C.TEXT, true))
        val c = cards.firstOrNull { it.key == (selectedKey ?: cards.firstOrNull()?.key) }
        if (c == null) { holder.addView(tv("추천 자료를 누르면 여기에 합의·근거·예외가 나와요.", 13f, C.DIM)); return }
        c.opened = true
        detailPanel.right.addView(chip(c.badge, "acc"))
        holder.addView(tv(c.title, 18f, C.TEXT, true))
        holder.addView(tv("${c.noteTitle}  ·  ${c.path}", 12f, C.SUB).apply { setPadding(0, dp(4), 0, dp(8)) })
        fun add(v: View) = holder.addView(v, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        if (c.points.isNotEmpty()) add(kv("합의 · 핵심", tv(c.points.joinToString("\n") { "• $it" }, 15f, C.TEXT)))
        if (c.quote.isNotBlank()) add(kv("근거 발췌", tv("“${c.quote}”", 14f, C.SUB)))
        if (c.issues.isNotEmpty()) add(kv("예외 · 쟁점", tv(c.issues.joinToString("\n") { "• $it" }, 15f, C.WARN), C.WARN))
        val chunk = index?.chunks?.getOrNull(c.chunkId)
        // 근거 조각에 구글 드라이브·문서 링크가 있으면 바로 열 수 있게
        val links = chunk?.let { Regex("https://(?:drive|docs)\\.google\\.com/[^\\s)\\]>\"']+").findAll(it.text).map { m -> m.value }.distinct().take(3).toList() } ?: emptyList()
        if (links.isNotEmpty()) {
            val col = vbox()
            links.forEach { u -> col.addView(tv("📄 드라이브 문서 열기 ↗", 14f, C.ACCTX, true).apply {
                setPadding(0, dp(2), 0, dp(2)); setOnClickListener { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (_: Exception) {} } }) }
            add(kv("드라이브", col))
        }
        if (chunk != null) {
            val raw = tv(chunk.text, 14f, C.SUB).apply { visibility = View.GONE; background = box(C.SUNK, 10); setPadding(dp(12), dp(10), dp(12), dp(10)) }
            val more = tv("원문 조각 보기 ▾", 13f, C.ACCTX, true).apply { setPadding(dp(4), dp(8), 0, dp(6)) }
            more.setOnClickListener { raw.visibility = if (raw.visibility == View.GONE) View.VISIBLE else View.GONE }
            holder.addView(more); holder.addView(raw)
        }
    }

    // ---------- Claude 분석 ----------
    private var topic = ""

    private fun maybeAnalyze() {
        val now = System.currentTimeMillis()
        if (inFlight || now - lastCallAt < 12000) return
        val text = liveText()
        if (text.length - lastSentLen < 25) return
        if (Prefs.get(this, Prefs.CLAUDE_KEY).isEmpty()) return
        val idx = index
        inFlight = true; lastCallAt = now; lastSentLen = text.length
        renderFooter()
        val window = text.takeLast(900)
        val agendaState = agenda.mapIndexed { i, a -> "${i + 1}. ${a.title} (${listOf("대기", "진행 중", "완료")[a.state]})" }.joinToString("\n")
        val knownWeb = terms.take(8).joinToString(", ") { it.query }.ifEmpty { "(없음)" }
        val current = cards.take(6).joinToString("\n") { "- ${it.title} (C${it.chunkId})" }.ifEmpty { "(없음)" }
        val prevTopic = topic
        thread {
            try {
                val cl = Claude(Prefs.get(this, Prefs.CLAUDE_KEY))
                // ① 맥락 읽기: 지금 쟁점 · 볼트 검색어 · 웹 검색 추천
                val ctx = cl.readContext(systemPrompt(contextMode = true),
                    "[최근 웹 검색] $knownWeb\n\n[직전 쟁점] ${prevTopic.ifEmpty { "(없음)" }}\n\n[안건 상태]\n${agendaState.ifEmpty { "(없음)" }}\n\n" +
                    "[최근 대화 — 실시간 음성인식이라 오인식·띄어쓰기 오류가 많음. 끝부분이 가장 최근]\n$window")
                val newTopic = ctx.optString("topic")
                val qs = ctx.optJSONArray("vault_queries")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } } ?: emptyList()
                ui.post { applyWeb(ctx); if (newTopic.isNotBlank()) topic = newTopic }
                // ② 볼트 검색: 맥락 검색어마다 찾아 번갈아 섞기 (+ 최근 대화 원문 한 번)
                val lists = (qs + (newTopic) + text.takeLast(250)).filter { it.isNotBlank() }.map { q -> idx?.search(q, 6, scope) ?: emptyList() }
                val hits = ArrayList<VaultIndex.Hit>(); val seen = HashSet<Int>()
                for (r in 0 until 6) for (l in lists) { val h = l.getOrNull(r) ?: continue; if (seen.add(h.chunk.id) && hits.size < 10) hits.add(h) }
                val driveHits = idx?.searchDrive(qs + newTopic, 8) ?: emptyList()
                if (hits.isEmpty() && driveHits.isEmpty()) { ui.post { inFlight = false; calls++; statusText = cl.lastUsage; renderFooter() }; return@thread }
                val dcand = if (driveHits.isEmpty()) "(없음)" else driveHits.joinToString("\n") { "D${it.i} | ${it.folder}/${it.name} | ${it.date}" }
                val cand = if (hits.isEmpty()) "(없음)" else hits.joinToString("\n\n") { h ->
                    "C${h.chunk.id} | ${h.note.path} | ${h.note.title}${if (h.chunk.head.isNotEmpty()) " > " + h.chunk.head else ""}${if (h.note.date.isNotEmpty()) " | " + h.note.date else ""}\n${h.chunk.text.take(800)}"
                }
                // ③ 카드 고르기
                val user = "[지금 쟁점] ${newTopic.ifEmpty { "(모름)" }}\n\n[안건 상태]\n${agendaState.ifEmpty { "(없음)" }}\n\n[현재 카드]\n$current\n\n" +
                    "[최근 대화 — 실시간 음성인식이라 오인식·띄어쓰기 오류가 많음. 끝부분이 가장 최근]\n$window\n\n[후보 근거 조각]\n$cand\n\n[드라이브 후보 — 구글드라이브 'MODU it' 폴더의 파일 이름·위치·수정일]\n$dcand"
                val res = cl.analyzeTurn(systemPrompt(), user).also { statusUsage = cl.lastUsage }
                ui.post { applyDrive(res, driveHits); applyResult(res, hits.map { it.chunk.id }.toSet()); inFlight = false; calls++; renderFooter() }
            } catch (e: Exception) {
                ui.post { inFlight = false; statusText = "분석 오류: ${e.message?.take(80)}"; renderFooter() }
            }
        }
    }

    private val driveRecs = ArrayList<VaultIndex.DriveFile>()

    /** Claude가 고른 드라이브 파일을 맨 앞에 쌓는다 (최대 5개). */
    private fun applyDrive(res: JSONObject, allowed: List<VaultIndex.DriveFile>) {
        val a = res.optJSONArray("drive") ?: return
        for (i in (0 until a.length()).reversed()) {
            val f = allowed.firstOrNull { it.i == a.optInt(i, -1) } ?: continue
            driveRecs.removeAll { it.i == f.i }; driveRecs.add(0, f)
        }
        while (driveRecs.size > 5) driveRecs.removeAt(driveRecs.size - 1)
    }

    /** 맥락에서 나온 웹 검색 추천을 맨 앞에 쌓는다 (같은 검색어는 한 번만). */
    private fun applyWeb(ctx: JSONObject) {
        val a = ctx.optJSONArray("web") ?: return
        var added = false
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val title = o.optString("title").trim(); val q = o.optString("query").trim()
            if (title.isEmpty() || q.isEmpty() || terms.take(8).any { it.query.equals(q, true) }) continue
            terms.add(0, Term(title, q, o.optString("why").trim(), System.currentTimeMillis() - meetingStart)); added = true
        }
        while (terms.size > 40) terms.removeAt(terms.size - 1)   // 최신이 맨 위, 오래된 것부터 밀려남
        if (added) renderCards()
    }

    private var statusUsage = ""

    private fun systemPrompt(contextMode: Boolean = false): String = (if (contextMode) """
너는 라이언(유인우)의 회의 비서다. 실시간으로 받아 적은 회의 대화를 읽고, 지금 무엇을 논의하는지 맥락을 파악한다.
- topic: 지금 쟁점을 한 줄로. 대화 단어 몇 개가 아니라 '무엇을 정하려는지'로 쓴다.
- vault_queries: 라이언의 볼트에서 이 쟁점과 관련된 기존 결정·요구사항·질문·회의 기록을 찾을 검색어. 문서에 실제로 적혀 있을 법한 정식 명칭·동의어로.
- web: 매번 지금 쟁점에 맞는 웹 검색 1~3개를 만든다(기술 개념·표준·제품·사례·규정·비교). 대화에서 한 번 스친 단어가 아니라 지금 쟁점을 판단하는 데 필요한 것. 쟁점이 같아도 아직 안 본 각도(다른 개념·사례·비교)로 새로 만든다. [최근 웹 검색]과 같은 검색어는 다시 내지 않는다. 영어 자료가 나으면 영어 검색어.
- 음성인식 오인식(결제→결재, 이엠에스→EAMS, 포스트→호스트 등)은 문맥으로 해석한다.
""" else """
너는 라이언(유인우)의 회의 비서다. 회의 대화를 실시간으로 보면서, 라이언의 개인 아카이브(볼트)에서 지금 쟁점과 가장 관련 있는 자료를 골라 카드로 보여 준다.

규칙:
- 후보 근거 조각 중에서만 고른다. 조각에 없는 사실·수치·합의는 절대 만들지 않는다.
- 지금 대화의 쟁점과 가장 관련 높은 순서로 최대 5개. 관련 없으면 넣지 않는다(빈 목록 가능).
- 이미 있는 카드도 여전히 관련 있으면 같은 조각 번호로 다시 넣는다(순위 유지에 쓰임).
- title: 결론이 보이는 한 줄(예: "정산 주기 — 매월 말일 24:00 합의").
- points: 합의·핵심 사항을 짧은 개조식으로. quote: 조각 원문 그대로 발췌.
- issues: 조각에 나온 예외 사항이나 이번 대화와 부딪히는 예상 쟁점.
- 추천 후속 질문이나 대화를 유도하는 문구는 절대 만들지 않는다. 사실·합의·근거·예외만 쓴다.
- agenda_done: 대화상 마무리된 것으로 보이는 안건 번호(확실할 때만).
- next_queries: 대화에 새로 나온 주제로 다음 검색에 보탤 짧은 검색어.
- drive: [드라이브 후보](구글드라이브 파일 이름·위치)에서 지금 쟁점과 확실히 관련 있는 파일만. 이름만 비슷하거나 다른 프로젝트 파일은 넣지 않는다.
- 음성인식 오인식(예: 결제→결재, 이엠에스→EAMS, 포스트→호스트)은 문맥으로 해석한다.
""") + """
회의 정보:${if (isNew) "\n(예정에 없던 신규 회의라 이름·안건·참석자 정보가 없다. 대화 내용만으로 판단한다.)" else ""}
- 회의 이름: $meetingName
- 회의 범위(우선 폴더): ${scope.ifEmpty { "전체" }}
- 안건:
${agenda.mapIndexed { i, a -> "  ${i + 1}. ${a.title}" }.joinToString("\n").ifEmpty { "  (없음)" }}
- 참석자:
${participants.lines().joinToString("\n") { "  - $it" }.ifBlank { "  (미입력)" }}

볼트 구조 참고: 모두잇/SI/EA시스템 = IBK기업은행 EAMS(전사 자산관리시스템) 프로젝트. 회의록·요구사항·질문 원장·데모 변경이력·이슈관리대장이 있다. 라이언은 수행사 KSA의 PM/기획PL이다.
""".trimIndent()

    private fun applyResult(res: JSONObject, allowed: Set<Int>) {
        val idx = index
        if (idx == null) {
            nextQueries = emptyList(); statusText = statusUsage; renderCards(); return
        }
        val arr = res.optJSONArray("cards") ?: JSONArray()
        for (c in cards) c.score *= 0.5f
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val cid = o.optInt("chunk", -1)
            if (cid !in allowed && cards.none { it.chunkId == cid }) continue
            val chunk = idx.chunks.getOrNull(cid) ?: continue
            val note = idx.notes[chunk.note]
            val key = note.path + "#" + chunk.head
            fun strs(name: String) = o.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } } ?: emptyList()
            val add = (5 - i).toFloat().coerceAtLeast(1f)
            val ex = cards.firstOrNull { it.key == key }
            if (ex != null) {
                ex.score += add; ex.badge = o.optString("badge", ex.badge); ex.title = o.optString("title", ex.title)
                ex.points = strs("points").ifEmpty { ex.points }; ex.quote = o.optString("quote", ex.quote)
                ex.issues = strs("issues"); ex.chunkId = cid
            } else {
                cards.add(Card(key, cid, o.optString("badge", "참고"), o.optString("title", note.title), strs("points"),
                    o.optString("quote", ""), strs("issues"), add, note.path, note.title))
            }
        }
        cards.removeAll { it.score < 0.4f && it.key != selectedKey }
        cards.sortByDescending { it.score }
        while (cards.size > 8) { val last = cards.last(); if (last.key == selectedKey) break; cards.removeAt(cards.size - 1) }
        res.optJSONArray("agenda_done")?.let { a ->
            for (i in 0 until a.length()) agenda.getOrNull(a.optInt(i) - 1)?.let { if (it.state != 2) it.suggested = true }
        }
        nextQueries = res.optJSONArray("next_queries")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        statusText = statusUsage
        renderCards(); renderDetail(); renderAgenda()
    }

    // ---------- 회의 종료 · 회의록 ----------
    private fun msLabel(ms: Long): String { val s = ms / 1000; return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) }

    private fun transcriptMd(date: String): String {
        val sb = StringBuilder()
        sb.append("---\ntype: 회의기록\ndate: $date\nmeeting: $meetingName\nscope: ${scope.ifEmpty { "전체" }}\n")
        sb.append("source: 회의 비서 앱 실시간 인식(안드로이드 시스템 인텔리전스), ${if (utts != null) "화자는 기기에서 목소리로 나눈 뒤 Claude가 맥락으로 확인" else "화자 미구분"}, 오인식 포함\n---\n\n")
        sb.append("# $meetingName — 실시간 기록 ($date)\n\n")
        val u = utts
        if (u != null) for (x in u) sb.append("[${msLabel(x.ms)}] **${spkLabel(x.spk)}**: ${x.text}\n\n")
        else for (l in lines) sb.append("[${msLabel(l.ms)}]${if (l.filled) " (임시 글자로 보완)" else ""} ${l.text}\n\n")
        return sb.toString()
    }

    // ---------- 회의 후 화자 구분: 목소리(기기 안) → Claude 맥락 검증 ----------
    private val pcmFile by lazy { File(cacheDir, "meeting.pcm") }   // 화자 분리용 임시 소리 — 분석 뒤 바로 지움
    private var utts: List<Speakers.Utt>? = null
    private var speakerNames: Map<Int, String> = emptyMap()
    @Volatile private var spkState = "none"      // none / running / done / failed
    @Volatile private var spkProgress = ""
    @Volatile private var spkNote = ""
    private val spkWaiters = ArrayList<() -> Unit>()

    private fun spkLabel(id: Int) = speakerNames[id]?.takeIf { it.isNotBlank() } ?: "화자${id + 1}"

    private fun startSpeakerWork() {
        if (lines.isEmpty() || !pcmFile.exists()) { spkState = "failed"; pcmFile.delete(); return }
        spkState = "running"; spkProgress = "목소리로 화자 나누는 중…"; spkNote = ""
        val snapshot = ArrayList(lines)
        val key = Prefs.get(this, Prefs.CLAUDE_KEY)
        thread {
            try {
                val segs = Speakers.diarize(this, pcmFile) { p -> spkProgress = p }
                pcmFile.delete()
                if (segs.isEmpty()) throw IllegalStateException("나눌 목소리 구간이 없어요")
                val u = Speakers.assign(snapshot, segs).toMutableList()
                var names = emptyMap<Int, String>()
                if (key.isNotEmpty() && u.size > 1) {
                    spkProgress = "대화 맥락으로 화자 확인하는 중…"
                    val all = u.mapIndexed { i, x -> "[$i] S${x.spk + 1}: ${x.text}" }
                    val body = if (all.sumOf { it.length } > 60000) all.take(250) + listOf("…(중략)…") + all.takeLast(250) else all
                    val sys = """
너는 라이언(유인우, 수행사 KSA의 PM·기획PL)의 회의록 보조다. 회의 녹음을 목소리로 화자를 나눈 결과(S1, S2 …)와 음성인식 글자를 받는다.
- 목소리 구분은 대체로 맞지만, 짧은 맞장구·말 겹침·화자 바뀌는 경계에서 틀린다.
- names: 참석자 목록·호칭(예: "김팀장님")·자기소개·역할에 맞는 발언으로 확신할 때만 이름을 붙인다. 모르면 역할이나 빈 문자열.
- 같은 사람이 두 번호로 나뉜 것이 분명하면 same_as 로 묶는다.
- fixes: 질문과 답이 같은 화자로 붙는 등 맥락상 분명히 틀린 문장만 고친다. 애매하면 고치지 않는다.
- 음성인식 오인식(이엠에스→EAMS 등)은 문맥으로 해석한다.
""".trimIndent()
                    val user = "회의: $meetingName\n참석자:\n${participants.ifBlank { "(미입력)" }}\n\n화자 나눈 대화:\n" + body.joinToString("\n")
                    // 이름 붙이기가 실패해도 목소리로 나눈 결과는 그대로 쓴다
                    val res = try { Claude(key).labelSpeakers(sys, user) } catch (e: Exception) {
                        spkNote = "이름 붙이기 1차 실패(${e.message?.take(200)}) — 다른 모델로 다시 시도"
                        val first = e.message?.take(200)
                        try { Claude(key).labelSpeakers(sys, user, "claude-haiku-5-5").also { spkNote = "화자 이름은 보조 모델로 붙였어요 (1차 오류: $first)" } } catch (e2: Exception) {
                            spkNote = "화자 이름은 못 붙였어요(${e2.message?.take(200)}). 목소리로 나눈 '화자1·화자2'로 표시해요."; JSONObject()
                        }
                    }
                    val m = HashMap<Int, String>(); val same = HashMap<Int, Int>()
                    res.optJSONArray("names")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
                        val id = o.optInt("id") - 1; m[id] = o.optString("name"); val sa = o.optInt("same_as", 0); if (sa > 0) same[id] = sa - 1 } }
                    res.optJSONArray("fixes")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
                        u.getOrNull(o.optInt("i", -1))?.spk = o.optInt("id") - 1 } }
                    for (x in u) same[x.spk]?.let { x.spk = it }
                    names = m
                }
                // 화자 수정 뒤 같은 화자 연속 문장은 합친다
                val merged = ArrayList<Speakers.Utt>()
                for (x in u) if (merged.isNotEmpty() && merged.last().spk == x.spk) {
                    val l = merged.removeAt(merged.size - 1); merged.add(Speakers.Utt(l.ms, l.spk, l.text + " " + x.text))
                } else merged.add(x)
                ui.post { utts = merged; speakerNames = names; spkState = "done"; flushSpk() }
            } catch (e: Throwable) {
                pcmFile.delete()
                ui.post { spkState = "failed"; spkProgress = "화자 구분 실패: ${e.message?.take(300)}"; flushSpk() }
            }
        }
    }

    private fun flushSpk() { val w = ArrayList(spkWaiters); spkWaiters.clear(); w.forEach { it() } }

    /** 화자 구분이 끝나면(또는 실패하면) 실행. */
    private fun whenSpeakersReady(cb: () -> Unit) { if (spkState == "running") spkWaiters.add(cb) else cb() }

    /** 회의록·저장·공유에 쓰는 대화: 화자 구분이 됐으면 화자별, 아니면 시간별. */
    private fun dialogue(): String {
        val u = utts
        return if (u != null) u.joinToString("\n") { "[${msLabel(it.ms)}] ${spkLabel(it.spk)}: ${it.text}" }
        else lines.joinToString("\n") { "[${msLabel(it.ms)}] ${it.text}" }
    }

    /** 공유용 원문: 머리말 없이 시간과 문장만. */
    private fun transcriptText(date: String): String =
        "$meetingName — 실시간 기록 ($date)\n(음성인식 원문${if (utts != null) ", 화자는 목소리로 나눈 뒤 맥락으로 확인" else ", 화자 미구분"}·오인식 포함)\n\n" + dialogue()

    /** 안드로이드 공유창 (카톡·메일·메모 등). */
    private fun share(text: String, subject: String) {
        if (text.isBlank()) { toast("공유할 내용이 없어요"); return }
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_SUBJECT, subject); putExtra(Intent.EXTRA_TEXT, text)
        }
        try { startActivity(Intent.createChooser(i, "공유하기")) } catch (_: Exception) { toast("공유하지 못했어요") }
    }

    private fun endMeeting() {
        webView?.destroy(); webView = null; webLoaded = ""; selectedWeb = null
        recognizer?.stop()
        // 마지막으로 남은 임시 글자도 기록에 넣는다
        val tail = (pending.toString() + lastPartial).trim()
        val endMs = System.currentTimeMillis() - meetingStart
        if (tail.isNotEmpty()) lines.add(Line(endMs, tail, true, takeTimes(tail, endMs)))
        pending.setLength(0); lastPartial = ""
        inMeeting = false
        startSpeakerWork()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (isNew) showEndNew() else showMinutes()
    }

    // ---------- 4. 신규 회의 종료: 대화에서 정보 추정 → 확인·수정 ----------
    private fun showEndNew() {
        screen = "endnew"
        val endAt = meetingStart + (lines.lastOrNull()?.ms ?: 0L)
        val mins = ((System.currentTimeMillis() - meetingStart) / 60000).coerceAtLeast(1)
        val left = vbox(0)
        left.addView(chip("신규 회의 · 종료", "warn"), lp(WRAP, WRAP))
        left.addView(tv("이 회의의 정보를 확인해 주세요", 19f, C.TEXT, true).apply { setPadding(0, dp(6), 0, dp(10)) })
        left.addView(tv("${dayFmt.format(Date(meetingStart))} ${hm.format(Date(meetingStart))} ~ ${hm.format(Date(maxOf(endAt, System.currentTimeMillis())))} (${mins}분)", 14f, C.SUB))
        left.addView(tv("받아 적은 문장 ${lines.size}개 · 열어 본 자료 ${cards.count { it.opened }}건", 14f, C.SUB).apply { setPadding(0, dp(4), 0, 0) })
        left.addView(View(this), lp(MATCH, 0, 1f))
        val makeBtn = btn("회의록 만들기", primary = true) {}
        left.addView(makeBtn, lp(MATCH, dp(56)))
        val rawBtn = btn("입력 없이 원문 기록만 저장") {}
        left.addView(rawBtn, lp(MATCH, dp(48)).apply { topMargin = dp(8) })
        left.addView(btn("원문 공유") { share(transcriptText(fmt.format(Date(meetingStart))), "실시간 기록 (${fmt.format(Date(meetingStart))})") }, lp(MATCH, dp(48)).apply { topMargin = dp(8) })
        val saveStatus = tv("", 13f, C.SUB).apply { setPadding(0, dp(8), 0, 0) }
        left.addView(saveStatus)

        val right = vbox()
        val status = tv("", 13f, C.WARN)
        right.addView(status)
        val form = vbox()
        right.addView(ScrollView(this).apply { addView(form) }, lp(MATCH, 0, 1f))
        fun label(s: String) = form.addView(tv(s, 12f, C.SUB, true), lp(MATCH, WRAP).apply { topMargin = dp(14); bottomMargin = dp(4) })
        label("회의 이름")
        val nameIn = input("예: EAMS_성능테스트_긴급협의")
        form.addView(nameIn)
        label("프로젝트 (회의록 저장 폴더)")
        val sp = scopeSpinner("")
        form.addView(sp, lp(MATCH, dp(48)))
        val scopeWhy = tv("", 12f, C.DIM)
        form.addView(scopeWhy)
        label("다룬 안건 (한 줄에 하나)")
        val agendaIn = input("", multi = true).apply { minLines = 9 }
        form.addView(agendaIn)
        label("참석자 (한 줄에 한 명)")
        val peopleIn = input("", multi = true)
        form.addView(peopleIn)

        val key = Prefs.get(this, Prefs.CLAUDE_KEY)
        if (lines.isEmpty()) status.text = "받아 적은 내용이 없어요."
        else if (key.isEmpty()) status.text = "Claude 키가 없어 직접 입력해 주세요."
        else {
            status.text = "대화에서 회의 정보를 추정하는 중…"
            val all = lines.joinToString("\n") { it.text }
            val text = if (all.length > 16000) all.take(8000) + "\n…(중략)…\n" + all.takeLast(8000) else all
            val sys = """
너는 라이언(유인우, 수행사 KSA의 PM·기획PL)의 회의 비서다. 예정에 없던 회의를 실시간 음성인식으로 받아 적은 기록을 읽고 회의 정보를 추정한다.
- name: 대화 핵심 주제로 짧게(공백 대신 밑줄).
- scope: 아래 폴더 목록 중 대화와 가장 관련 있는 하나를 그대로. scope_reason에 근거(예: "대화에 'EAMS'가 12번 나옴").
- agenda: 실제로 다룬 주제만 2~6개.
- people: 대화 속 호칭·이름(예: "김팀장님")에서 찾은 참석자만. 라이언 본인은 "유인우 (본인)". 없으면 빈 목록.
- 음성인식 오인식(이엠에스→EAMS 등)은 문맥으로 해석한다. 없는 내용은 만들지 않는다.
폴더 목록:
${(index?.scopes() ?: emptyList()).joinToString("\n")}
""".trimIndent()
            thread {
                try {
                    val o = Claude(key).fillMeeting(sys, "실시간 기록:\n$text")
                    ui.post {
                        if (screen != "endnew") return@post
                        nameIn.setText(o.optString("name"))
                        setSpinner(sp, o.optString("scope"))
                        scopeWhy.text = o.optString("scope_reason")
                        o.optJSONArray("agenda")?.let { a -> agendaIn.setText((0 until a.length()).joinToString("\n") { a.optString(it) }) }
                        o.optJSONArray("people")?.let { a -> peopleIn.setText((0 until a.length()).joinToString("\n") { a.optString(it) }) }
                        status.text = "대화에서 추정해 채웠어요. 고칠 곳만 고치세요."
                    }
                } catch (e: Exception) { ui.post { if (screen == "endnew") status.text = "추정 실패 — 직접 입력해 주세요 (${e.message?.take(60)})" } }
            }
        }

        fun takeForm() {
            meetingName = nameIn.text.toString().trim().ifEmpty { "신규회의" }
            scope = spinnerScope(sp)
            participants = peopleIn.text.toString().trim()
            agenda.clear()
            agendaIn.text.toString().lines().map { it.trim().trimStart('-', '•', '·', ' ') }.filter { it.isNotEmpty() }
                .forEach { agenda.add(AgendaItem(it).apply { state = 2 }) }
        }
        makeBtn.setOnClickListener { takeForm(); showMinutes() }
        rawBtn.setOnClickListener {
            if (lines.isEmpty()) { toast("받아 적은 내용이 없어요"); return@setOnClickListener }
            takeForm(); rawBtn.isEnabled = false; saveStatus.text = "원문 기록 저장 중…"
            val date = fmt.format(Date(meetingStart))
            thread {
                try {
                    val gh = GitHub(Prefs.get(this, Prefs.GH_TOKEN), Prefs.repo(this))
                    val safe = meetingName.replace(Regex("[\\\\/:*?\"<>|]"), "").replace(' ', '_')
                    val p = gh.createFile("대화/회의/${date}_${safe}_실시간기록.md", transcriptMd(date), "회의 실시간 기록: $meetingName ($date)")
                    ui.post { saveStatus.text = "저장했어요: $p" }
                } catch (e: Exception) { ui.post { saveStatus.text = "저장 실패: ${e.message}"; rawBtn.isEnabled = true } }
            }
        }
        setContentView(twoColumns(left, right))
    }

    private var minutesMd = ""

    private fun showMinutes() {
        screen = "minutes"
        val date = fmt.format(Date(meetingStart))
        val root = vbox(16).apply { setBackgroundColor(C.BG) }
        val head = hbox()
        head.addView(tv("회의록", 22f, C.TEXT, true), lp(0, WRAP, 1f))
        head.addView(chip("직접 고칠 수 있어요"))
        root.addView(head)
        val status = tv("회의록을 작성하는 중입니다 (1~2분)…", 14f, C.SUB)
        root.addView(status)
        // 회의록 본문: 화면에서 바로 고친다 (저장·공유는 고친 내용으로)
        val body = android.widget.EditText(this).apply {
            setTextColor(C.TEXT); textSize = 15f; background = null; gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = "회의록이 여기에 나와요"; setHintTextColor(C.DIM); isEnabled = false
        }
        val scroll = ScrollView(this).apply { background = box(C.PANEL, 16, 1); setPadding(dp(16), dp(12), dp(16), dp(12)); addView(body) }
        root.addView(scroll, lp(MATCH, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(12) })
        val row = hbox()
        val shareMin = btn("회의록 공유") { share(body.text.toString(), "$meetingName 회의록 ($date)") }.apply { isEnabled = false }
        val saveBtn = btn("볼트에 저장", primary = true) {}
        saveBtn.isEnabled = false
        saveBtn.setOnClickListener {
            saveBtn.isEnabled = false; status.text = "볼트에 저장하는 중…"
            val md = body.text.toString()
            thread {
                try {
                    val gh = GitHub(Prefs.get(this, Prefs.GH_TOKEN), Prefs.repo(this))
                    val ymd = date.replace("-", "")
                    val safe = meetingName.replace(Regex("[\\\\/:*?\"<>|]"), "").replace(' ', '_')
                    val folder = index?.minutesFolder(scope) ?: "대화/회의"
                    val p1 = gh.createFile("$folder/${ymd}_${safe}_회의록.md", md, "회의록: $meetingName ($date) — 회의 비서 앱")
                    val p2 = gh.createFile("대화/회의/${date}_${safe}_실시간기록.md", transcriptMd(date), "회의 실시간 기록: $meetingName ($date)")
                    ui.post { status.text = "저장했습니다:\n$p1\n$p2" }
                } catch (e: Exception) { ui.post { status.text = "저장 실패: ${e.message}"; saveBtn.isEnabled = true } }
            }
        }
        // 화자 구분이 뒤에서 끝나면, 원하면 화자를 반영해 다시 쓴다
        val redo = btn("화자 반영해 다시 쓰기") {}.apply { visibility = View.GONE }
        redo.setOnClickListener {
            redo.visibility = View.GONE; saveBtn.isEnabled = false; shareMin.isEnabled = false; body.isEnabled = false
            writeMinutes(date, status, body, saveBtn, shareMin)
        }
        fun gap() = View(this).also { row.addView(it, lp(dp(8), 1)) }
        row.addView(saveBtn); gap(); row.addView(shareMin); gap()
        row.addView(btn("원문 공유") { share(transcriptText(date), "$meetingName 실시간 기록 ($date)") }); gap()
        row.addView(redo); gap()
        row.addView(btn("처음으로") { showHome(); if (indexFile.exists()) loadIndex() })
        root.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) })
        setContentView(root)

        if (lines.isEmpty()) { status.text = "받아 적은 내용이 없어 회의록을 만들지 않았습니다."; return }
        // 기다리지 않고 바로 쓴다. 화자 구분은 뒤에서 계속 돌고, 끝나면 원문(공유·저장)에 반영된다.
        writeMinutes(date, status, body, saveBtn, shareMin)
        whenSpeakersReady {
            if (screen != "minutes") return@whenSpeakersReady
            if (utts != null) { redo.visibility = View.VISIBLE; toast("화자 구분 끝 — 원문 공유·저장에 반영했어요") }
        }
    }

    private val dayKo = SimpleDateFormat("yyyy-MM-dd(E)", Locale.KOREA)

    private fun writeMinutes(date: String, status: TextView, body: android.widget.EditText, saveBtn: android.widget.Button, shareMin: android.widget.Button) {
        val key = Prefs.get(this, Prefs.CLAUDE_KEY)
        if (key.isEmpty()) {
            minutesMd = transcriptMd(date); body.setText(minutesMd); body.isEnabled = true
            status.text = "Claude 키가 없어 실시간 기록만 넣었어요."; saveBtn.isEnabled = true; shareMin.isEnabled = true; return
        }
        status.text = "회의록을 작성하는 중입니다 (1~2분). 다른 앱을 써도 되고, 끝나면 알림으로 알려 드려요."
        MinutesService.start(this, "$meetingName 회의록을 작성하고 있어요")
        val opened = cards.filter { it.opened }.joinToString("\n") { "- ${it.title} — ${it.path}" }.ifEmpty { "(없음)" }
        val agendaState = agenda.mapIndexed { i, a -> "${i + 1}. ${a.title} (${listOf("대기", "진행 중", "완료")[a.state]})" }.joinToString("\n")
        val hasSpk = utts != null
        val endAt = meetingStart + (lines.lastOrNull()?.ms ?: 0L)
        val sys = """
너는 라이언(유인우, 수행사 KSA의 PM·기획PL)의 회의록 작성 보조다. 회의 비서 앱이 실시간 음성인식으로 받아 적은 기록으로, 라이언이 EAMS 회의록을 쓰는 방식 그대로 마크다운 회의록을 쓴다.

원칙:
- 원문에 충실하게. 기록에 없는 결정·담당자·수치·일정은 만들지 않는다(모르면 '미정'). 추정은 하지 않는다.
- 음성인식 오인식(결제→결재, 이엠에스/EMS→EAMS, 포스트→호스트, 대본→DevOn, 플래타→Fleta, 타듬→TADDM 등)은 문맥으로 바로잡는다.
- 인사말·여담·잡담은 뺀다.
- ${if (hasSpk) "기록의 화자는 기기에서 목소리로 나눈 뒤 맥락으로 확인한 것이다. '화자3'처럼 이름이 없는 화자는 맥락상 분명할 때만 소속·이름을 붙인다." else "기록에는 화자 표시가 없다. 참석자 목록과 발언 내용(질문·답·호칭·역할)으로 화자가 분명할 때만 적고, 애매하면 [소속 미상]으로 쓴다."}

형식 (반드시 이 구조):
---
type: 회의록
project: (프로젝트, 예: EAMS)
date: YYYY-MM-DD
attendees: [이름, 이름, …]
source: 회의 비서 앱 실시간 기록(${if (hasSpk) "화자 자동 구분" else "화자 미구분"})
tags: [프로젝트, 회의록, 핵심 주제어 …]
---

# YYYY.MM.DD 회의명 — 핵심 주제 한 줄

> **일시** YYYY-MM-DD(요일) 시작~끝
> **장소** (모르면 미기재)
> **참석** [수행사 KSA] 이름 직함(역할), … / [현업 소속] 이름 직함, … / [기타 소속] …
> **안건** ① … ② … ③ …

범례 ■ 수행사(KSA) ■ 현업 ■ 기타
※ 녹취 STT 오인식은 문맥으로 바로잡아 정리함. 시각은 녹취 기준.

---

# 1부. (큰 주제)   ← 회의가 짧으면 '# 1부' 없이 바로 질문 목록

**1) 물음표로 끝나는 질문형 소제목?**
- [소속 : 이름 직함] 발언 요지를 원문에 가깝게 개조식으로. 합의·결론은 **굵게**.
- [소속 : 이름 직함] …

**2) …?**
…

---

# 부록. 확인·후속 요청 사항

**현업(소속) 확인**
1. …

**수행사(KSA) 후속**
1. …

- 마크다운 본문만 출력한다. 앞뒤 설명을 붙이지 않는다.
""".trimIndent()
        val user = "회의 이름: $meetingName\n일시: ${dayKo.format(Date(meetingStart))} ${hm.format(Date(meetingStart))}~${hm.format(Date(endAt))}\n" +
            "장소: ${meetingPlace.ifBlank { "(미기재)" }}\n회의 범위: ${scope.ifEmpty { "전체" }}\n참석자:\n${participants.ifBlank { "(미입력)" }}\n\n" +
            "안건과 상태:\n${agendaState.ifEmpty { "(없음)" }}\n\n회의 중 열어 본 자료:\n$opened\n\n실시간 기록${if (hasSpk) "(화자 구분)" else ""}:\n" + dialogue()
        thread {
            try {
                val md = Claude(key).minutes(sys, user)
                ui.post {
                    minutesMd = md; body.setText(md); body.isEnabled = true
                    status.text = (if (spkNote.isNotEmpty()) spkNote + "\n" else "") + "완성! 고칠 곳은 바로 고치고 [회의록 공유]·[볼트에 저장] 하세요."
                    saveBtn.isEnabled = true; shareMin.isEnabled = true
                    MinutesService.finish(this, "회의록 완성", "$meetingName — 눌러서 확인·공유하세요")
                }
            } catch (e: Exception) {
                ui.post {
                    status.text = "회의록 작성 실패: ${e.message}\n실시간 기록만 넣었어요."
                    val t = transcriptMd(date); minutesMd = t; body.setText(t); body.isEnabled = true; saveBtn.isEnabled = true; shareMin.isEnabled = true
                    MinutesService.finish(this, "회의록 작성 실패", "$meetingName — 실시간 기록만 저장·공유할 수 있어요")
                }
            }
        }
    }

    override fun onDestroy() {
        recognizer?.stop()
        super.onDestroy()
    }
}
