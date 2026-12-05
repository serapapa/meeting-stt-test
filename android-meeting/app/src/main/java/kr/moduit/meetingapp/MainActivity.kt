package kr.moduit.meetingapp

import android.Manifest
import android.app.Activity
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
    class Line(val ms: Long, val text: String, val filled: Boolean)

    private var meetingName = ""
    private var scope = ""
    private var participants = ""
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
        window.statusBarColor = C.BG
        window.navigationBarColor = C.BG
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        showHome()
        if (indexFile.exists()) loadIndex()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (inMeeting) layoutMeeting()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ---------- 색인 ----------
    private var indexStatus: TextView? = null
    private var scopeSpinner: Spinner? = null

    private fun loadIndex() {
        indexStatus?.text = "색인 여는 중…"
        thread {
            try {
                val idx = VaultIndex.load(indexFile)
                ui.post {
                    index = idx
                    indexStatus?.text = "색인: 노트 ${idx.notes.size}개 · 조각 ${idx.chunks.size}개 · ${idx.built.take(16).replace('T', ' ')} 기준"
                    fillScopes()
                }
            } catch (e: Exception) { ui.post { indexStatus?.text = "색인 열기 실패: ${e.message}" } }
        }
    }

    private fun updateIndex() {
        val token = Prefs.get(this, Prefs.GH_TOKEN)
        if (token.isEmpty()) { toast("설정에서 깃허브 토큰을 먼저 넣어 주세요"); return }
        indexStatus?.text = "새 색인 확인 중…"
        thread {
            try {
                val gh = GitHub(token, Prefs.repo(this))
                val (stamp, url) = gh.indexAsset()
                if (stamp == Prefs.get(this, Prefs.INDEX_STAMP) && indexFile.exists()) {
                    ui.post { indexStatus?.text = "이미 최신 색인입니다"; loadIndex() }; return@thread
                }
                ui.post { indexStatus?.text = "색인 내려받는 중…" }
                gh.download(url, indexFile)
                Prefs.set(this, Prefs.INDEX_STAMP, stamp)
                ui.post { loadIndex() }
            } catch (e: Exception) { ui.post { indexStatus?.text = "색인 받기 실패: ${e.message}" } }
        }
    }

    private fun fillScopes() {
        val sp = scopeSpinner ?: return
        val list = listOf("전체") + (index?.scopes() ?: emptyList())
        sp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list)
        val last = Prefs.get(this, Prefs.LAST_SCOPE)
        val pos = list.indexOf(last)
        if (pos >= 0) sp.setSelection(pos)
    }

    // ---------- 첫 화면: 회의 준비 ----------
    private fun showHome() {
        inMeeting = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = vbox(20).apply { setBackgroundColor(C.BG) }
        val scroll = ScrollView(this).apply { setBackgroundColor(C.BG); addView(root) }
        root.addView(tv("회의 비서", 24f, C.TEXT, true))
        indexStatus = tv(if (indexFile.exists()) "색인 여는 중…" else "색인이 없습니다. [색인 받기]를 눌러 주세요.", 13f, C.SUB)
        root.addView(indexStatus)
        val row = hbox()
        row.addView(btn("색인 받기") { updateIndex() })
        row.addView(View(this), lp(dp(8), 1))
        row.addView(btn("설정") { showSettings() })
        root.addView(row, lp(MATCH, WRAP).apply { topMargin = dp(8) })

        fun label(s: String) = tv(s, 14f, C.SUB, true).also { root.addView(it, lp(MATCH, WRAP).apply { topMargin = dp(16) }) }
        label("회의 이름")
        val nameIn = input("예: EAMS_기술협상2차", value = Prefs.get(this, "last_name"))
        root.addView(nameIn)
        label("회의 범위 (이 폴더 자료를 먼저 보여 줌)")
        val sp = Spinner(this).apply { background = box(C.PANEL, 8, 1) }
        scopeSpinner = sp
        root.addView(sp, lp(MATCH, dp(48)))
        label("안건 (한 줄에 하나)")
        val agendaIn = input("예:\n인터페이스 대상 확정\n성능 테스트 범위", multi = true)
        root.addView(agendaIn)
        label("참석자 (한 줄에 한 명: 이름 직급 소속/역할)")
        val peopleIn = input("예:\n유인우 부장 수행사 PM\n최영민 과장 현업", multi = true)
        root.addView(peopleIn)

        sp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val s = sp.selectedItem?.toString() ?: return
                agendaIn.setText(Prefs.get(this@MainActivity, "agenda:$s"))
                peopleIn.setText(Prefs.get(this@MainActivity, "people:$s"))
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        fillScopes()

        root.addView(btn("회의 시작", primary = true) {
            val idx = index
            when {
                idx == null -> toast("색인을 먼저 받아 주세요")
                Prefs.get(this, Prefs.CLAUDE_KEY).isEmpty() -> toast("설정에서 Claude API 키를 먼저 넣어 주세요")
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
                else -> {
                    val s = sp.selectedItem?.toString() ?: "전체"
                    Prefs.set(this, Prefs.LAST_SCOPE, s)
                    Prefs.set(this, "last_name", nameIn.text.toString())
                    Prefs.set(this, "agenda:$s", agendaIn.text.toString())
                    Prefs.set(this, "people:$s", peopleIn.text.toString())
                    meetingName = nameIn.text.toString().trim().ifEmpty { "회의" }
                    scope = if (s == "전체") "" else s
                    participants = peopleIn.text.toString().trim()
                    agenda.clear()
                    agendaIn.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { agenda.add(AgendaItem(it)) }
                    if (agenda.isNotEmpty()) agenda[0].state = 1
                    startMeeting()
                }
            }
        }, lp(MATCH, dp(56)).apply { topMargin = dp(24) })
        setContentView(scroll)
    }

    private fun showSettings() {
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
        val row = hbox()
        row.addView(btn("저장", primary = true) {
            Prefs.set(this, Prefs.CLAUDE_KEY, k.text.toString().trim())
            Prefs.set(this, Prefs.GH_TOKEN, g.text.toString().trim())
            Prefs.set(this, Prefs.GH_REPO, r.text.toString().trim())
            toast("저장했습니다"); showHome(); if (indexFile.exists()) loadIndex()
        })
        row.addView(View(this), lp(dp(8), 1))
        row.addView(btn("돌아가기") { showHome(); if (indexFile.exists()) loadIndex() })
        root.addView(row, lp(MATCH, WRAP).apply { topMargin = dp(20) })
        setContentView(scroll)
    }

    // ---------- 회의 화면 ----------
    private fun startMeeting() {
        inMeeting = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lines.clear(); pending.setLength(0); lastPartial = ""; cards.clear(); selectedKey = null
        nextQueries = emptyList(); calls = 0; lastSentLen = 0; lastCallAt = 0; inFlight = false
        agendaPanel = Panel(this, "회의 안건")
        logPanel = Panel(this, "실시간 대화")
        cardsPanel = Panel(this, "추천 자료")
        detailPanel = Panel(this, "선택한 자료")
        logText = tv("", 14f, C.TEXT)
        logPanel.content.addView(logText)
        recView = tv("● REC 00:00", 15f, C.REC, true)
        levelBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        footer = tv("", 12f, C.DIM)
        endBtn = tv("회의 종료 · 회의록 생성 (길게 누르기)", 14f, android.graphics.Color.WHITE, true).apply {
            background = box(C.REC, 8); setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { toast("실수 방지를 위해 길게 눌러 주세요") }
            setOnLongClickListener { endMeeting(); true }
        }
        layoutMeeting()
        renderAgenda(); renderCards(); renderDetail(); renderLog()

        meetingStart = System.currentTimeMillis()
        recognizer = LiveRecognizer(this, null,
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

    private fun layoutMeeting() {
        listOf(agendaPanel.root, logPanel.root, cardsPanel.root, detailPanel.root, recView, levelBar, footer, endBtn).forEach { it.detach() }
        val w = resources.configuration.screenWidthDp
        val root = vbox(8).apply { setBackgroundColor(C.BG) }
        // 위쪽 막대
        val top = hbox()
        top.addView(recView)
        top.addView(levelBar, lp(dp(80), dp(10)).apply { leftMargin = dp(10); rightMargin = dp(10) })
        val scopeBadge = tv("📁 " + (if (scope.isEmpty()) "전체" else scope.substringAfterLast('/')), 13f, C.SUB)
        top.addView(scopeBadge, lp(0, WRAP, 1f))
        if (w >= 480) top.addView(endBtn)
        root.addView(top, lp(MATCH, dp(44)))
        val body: LinearLayout
        when {
            w >= 840 -> { // 펼침 가로: 왼쪽 28% (안건 35 / 대화 65), 오른쪽 72% (추천 42 / 상세 58)
                body = hbox().apply { gravity = Gravity.TOP }
                val left = vbox(); val right = vbox()
                left.addView(agendaPanel.root, lp(MATCH, 0, 35f).apply { bottomMargin = dp(6) })
                left.addView(logPanel.root, lp(MATCH, 0, 65f))
                right.addView(cardsPanel.root, lp(MATCH, 0, 42f).apply { bottomMargin = dp(6) })
                right.addView(detailPanel.root, lp(MATCH, 0, 58f))
                body.addView(left, lp(0, MATCH, 28f).apply { rightMargin = dp(6) })
                body.addView(right, lp(0, MATCH, 72f))
            }
            w >= 480 -> { // 펼침 세로
                body = vbox()
                body.addView(cardsPanel.root, lp(MATCH, 0, 30f).apply { bottomMargin = dp(6) })
                body.addView(detailPanel.root, lp(MATCH, 0, 40f).apply { bottomMargin = dp(6) })
                val bottom = hbox().apply { gravity = Gravity.TOP }
                bottom.addView(agendaPanel.root, lp(0, MATCH, 35f).apply { rightMargin = dp(6) })
                bottom.addView(logPanel.root, lp(0, MATCH, 65f))
                body.addView(bottom, lp(MATCH, 0, 30f))
            }
            else -> { // 커버 화면: 프롬프터 보기
                body = vbox()
                body.addView(cardsPanel.root, lp(MATCH, 0, 40f).apply { bottomMargin = dp(6) })
                body.addView(detailPanel.root, lp(MATCH, 0, 60f))
            }
        }
        root.addView(body, lp(MATCH, 0, 1f))
        root.addView(footer, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        if (w < 480) root.addView(endBtn, lp(MATCH, WRAP).apply { topMargin = dp(4) })
        setContentView(root)
    }

    private fun renderFooter() {
        footer.text = "$statusText   |   분석 ${calls}회${if (inFlight) " · 분석 중…" else ""}"
    }

    // ---------- 받아 적기 ----------
    private fun onPartial(t: String) {
        if (lastPartial.isNotEmpty() && !t.startsWith(lastPartial.take(minOf(4, lastPartial.length)))) {
            pending.append(lastPartial).append(' ')
        }
        lastPartial = t
        renderLog()
    }

    private fun onFinal(t: String, ms: Long) {
        val text = if (t.isNotBlank()) t else (pending.toString() + lastPartial).trim()
        if (text.isNotEmpty()) lines.add(Line(ms, text, t.isBlank()))
        pending.setLength(0); lastPartial = ""
        renderLog()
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
        agendaPanel.header.text = "회의 안건 (잔여 $left/${agenda.size})"
        if (agenda.isEmpty()) holder.addView(tv("등록된 안건 없음", 13f, C.DIM))
        agenda.forEachIndexed { i, a ->
            val row = hbox().apply { setPadding(dp(6), dp(6), dp(6), dp(6)) }
            val mark = when (a.state) { 2 -> "☑"; 1 -> "▶"; else -> "☐" }
            val t = tv("$mark ${i + 1}. ${a.title}", 14f, when (a.state) { 2 -> C.DIM; 1 -> C.TEXT; else -> C.SUB }, a.state == 1)
            if (a.state == 2) t.paintFlags = t.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            if (a.state == 1) row.background = box(C.ACCENT_BG, 6)
            row.addView(t, lp(0, WRAP, 1f))
            if (a.suggested && a.state != 2) {
                row.addView(tv("완료?", 12f, C.WARN, true).apply {
                    background = box(C.PANEL, 6, 1, C.WARN); setPadding(dp(6), dp(2), dp(6), dp(2))
                    setOnClickListener { a.state = 2; a.suggested = false; renderAgenda() }
                })
            }
            row.setOnClickListener { a.state = (a.state + 1) % 3; a.suggested = false; renderAgenda() }
            holder.addView(row)
        }
    }

    // ---------- 추천 카드 ----------
    private fun renderCards() {
        val holder = cardsPanel.content; holder.removeAllViews()
        if (cards.isEmpty()) holder.addView(tv("대화가 쌓이면 관련 자료를 찾아 보여 드립니다.", 13f, C.DIM))
        val sel = selectedKey ?: cards.firstOrNull()?.key
        cards.take(6).forEachIndexed { i, c ->
            val row = hbox().apply {
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = box(if (c.key == sel) C.ACCENT_BG else C.PANEL, 6, if (i == 0) 2 else 0, C.ACCENT)
            }
            row.addView(tv("${i + 1}", 16f, if (i == 0) C.ACCENT else C.SUB, true), lp(dp(24), WRAP))
            row.addView(tv("[${c.badge}]", 13f, C.WARN, true), lp(WRAP, WRAP).apply { rightMargin = dp(6) })
            row.addView(tv(c.title, 15f, C.TEXT, c.key == sel).apply { maxLines = 2 }, lp(0, WRAP, 1f))
            row.setOnClickListener { selectedKey = c.key; renderCards(); renderDetail() }
            holder.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(4) })
        }
    }

    private fun renderDetail() {
        val holder = detailPanel.content; holder.removeAllViews()
        val c = cards.firstOrNull { it.key == (selectedKey ?: cards.firstOrNull()?.key) }
        if (c == null) { holder.addView(tv("선택한 자료가 없습니다.", 13f, C.DIM)); return }
        c.opened = true
        holder.addView(tv(c.title, 18f, C.TEXT, true))
        holder.addView(tv("${c.noteTitle}  ·  ${c.path}", 12f, C.DIM).apply { setPadding(0, dp(4), 0, dp(10)) })
        fun section(h: String, items: List<String>, color: Int) {
            if (items.isEmpty()) return
            holder.addView(tv(h, 13f, C.SUB, true).apply { setPadding(0, dp(8), 0, dp(2)) })
            items.forEach { holder.addView(tv("• $it", 16f, color)) }
        }
        section("합의 · 핵심", c.points, C.TEXT)
        if (c.quote.isNotBlank()) {
            holder.addView(tv("근거 발췌", 13f, C.SUB, true).apply { setPadding(0, dp(10), 0, dp(2)) })
            holder.addView(tv("“${c.quote}”", 15f, C.SUB).apply { background = box(C.BG, 6); setPadding(dp(10), dp(8), dp(10), dp(8)) })
        }
        section("예외 · 예상 쟁점", c.issues, C.WARN)
        val chunk = index?.chunks?.getOrNull(c.chunkId)
        if (chunk != null) {
            val more = tv("원문 조각 보기 ▾", 13f, C.ACCENT).apply { setPadding(0, dp(12), 0, dp(4)) }
            val raw = tv(chunk.text, 14f, C.SUB).apply { visibility = View.GONE }
            more.setOnClickListener { raw.visibility = if (raw.visibility == View.GONE) View.VISIBLE else View.GONE }
            holder.addView(more); holder.addView(raw)
        }
    }

    // ---------- Claude 분석 ----------
    private fun maybeAnalyze() {
        val now = System.currentTimeMillis()
        if (inFlight || now - lastCallAt < 12000) return
        val text = liveText()
        if (text.length - lastSentLen < 25) return
        val idx = index ?: return
        inFlight = true; lastCallAt = now; lastSentLen = text.length
        renderFooter()
        val window = text.takeLast(900)
        val query = text.takeLast(350) + " " + nextQueries.joinToString(" ")
        val agendaState = agenda.mapIndexed { i, a -> "${i + 1}. ${a.title} (${listOf("대기", "진행 중", "완료")[a.state]})" }.joinToString("\n")
        val current = cards.take(6).joinToString("\n") { "- ${it.title} (C${it.chunkId})" }.ifEmpty { "(없음)" }
        thread {
            try {
                val hits = idx.search(query, 8, scope)
                if (hits.isEmpty()) { ui.post { inFlight = false; renderFooter() }; return@thread }
                val cand = hits.joinToString("\n\n") { h ->
                    "C${h.chunk.id} | ${h.note.path} | ${h.note.title}${if (h.chunk.head.isNotEmpty()) " > " + h.chunk.head else ""}${if (h.note.date.isNotEmpty()) " | " + h.note.date else ""}\n${h.chunk.text.take(800)}"
                }
                val user = "[안건 상태]\n${agendaState.ifEmpty { "(없음)" }}\n\n[현재 카드]\n$current\n\n" +
                    "[최근 대화 — 실시간 음성인식이라 오인식·띄어쓰기 오류가 많음. 끝부분이 가장 최근]\n$window\n\n[후보 근거 조각]\n$cand"
                val res = Claude(Prefs.get(this, Prefs.CLAUDE_KEY)).let { cl -> cl.analyzeTurn(systemPrompt(), user).also { statusUsage = cl.lastUsage } }
                ui.post { applyResult(res, hits.map { it.chunk.id }.toSet()); inFlight = false; calls++; renderFooter() }
            } catch (e: Exception) {
                ui.post { inFlight = false; statusText = "분석 오류: ${e.message?.take(80)}"; renderFooter() }
            }
        }
    }

    private var statusUsage = ""

    private fun systemPrompt(): String = """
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
- 음성인식 오인식(예: 결제→결재, 이엠에스→EAMS, 포스트→호스트)은 문맥으로 해석한다.

회의 정보:
- 회의 이름: $meetingName
- 회의 범위(우선 폴더): ${scope.ifEmpty { "전체" }}
- 안건:
${agenda.mapIndexed { i, a -> "  ${i + 1}. ${a.title}" }.joinToString("\n").ifEmpty { "  (없음)" }}
- 참석자:
${participants.lines().joinToString("\n") { "  - $it" }.ifBlank { "  (미입력)" }}

볼트 구조 참고: 모두잇/SI/EA시스템 = IBK기업은행 EAMS(전사 자산관리시스템) 프로젝트. 회의록·요구사항·질문 원장·데모 변경이력·이슈관리대장이 있다. 라이언은 수행사 KSA의 PM/기획PL이다.
""".trimIndent()

    private fun applyResult(res: JSONObject, allowed: Set<Int>) {
        val idx = index ?: return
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
        sb.append("source: 회의 비서 앱 실시간 인식(안드로이드 시스템 인텔리전스), 화자 미구분, 오인식 포함\n---\n\n")
        sb.append("# $meetingName — 실시간 기록 ($date)\n\n")
        for (l in lines) sb.append("[${msLabel(l.ms)}]${if (l.filled) " (임시 글자로 보완)" else ""} ${l.text}\n\n")
        return sb.toString()
    }

    private fun endMeeting() {
        recognizer?.stop()
        // 마지막으로 남은 임시 글자도 기록에 넣는다
        val tail = (pending.toString() + lastPartial).trim()
        if (tail.isNotEmpty()) lines.add(Line(System.currentTimeMillis() - meetingStart, tail, true))
        pending.setLength(0); lastPartial = ""
        inMeeting = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showMinutes()
    }

    private fun showMinutes() {
        val date = fmt.format(Date(meetingStart))
        val root = vbox(16).apply { setBackgroundColor(C.BG) }
        root.addView(tv("회의록", 22f, C.TEXT, true))
        val status = tv("회의록을 작성하는 중입니다 (1~2분)…", 14f, C.SUB)
        root.addView(status)
        val scroll = ScrollView(this)
        val body = tv("", 15f, C.TEXT).apply { setTextIsSelectable(true) }
        scroll.addView(body)
        root.addView(scroll, lp(MATCH, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })
        val row = hbox()
        var minutesMd = ""
        val saveBtn = btn("볼트에 저장", primary = true) {}
        saveBtn.isEnabled = false
        saveBtn.setOnClickListener {
            saveBtn.isEnabled = false; status.text = "볼트에 저장하는 중…"
            thread {
                try {
                    val gh = GitHub(Prefs.get(this, Prefs.GH_TOKEN), Prefs.repo(this))
                    val ymd = date.replace("-", "")
                    val safe = meetingName.replace(Regex("[\\\\/:*?\"<>|]"), "").replace(' ', '_')
                    val folder = index?.minutesFolder(scope) ?: "대화/회의"
                    val p1 = gh.createFile("$folder/${ymd}_${safe}_회의록.md", minutesMd, "회의록: $meetingName ($date) — 회의 비서 앱")
                    val p2 = gh.createFile("대화/회의/${date}_${safe}_실시간기록.md", transcriptMd(date), "회의 실시간 기록: $meetingName ($date)")
                    ui.post { status.text = "저장했습니다:\n$p1\n$p2" }
                } catch (e: Exception) { ui.post { status.text = "저장 실패: ${e.message}"; saveBtn.isEnabled = true } }
            }
        }
        row.addView(saveBtn)
        row.addView(View(this), lp(dp(8), 1))
        row.addView(btn("처음으로") { showHome(); if (indexFile.exists()) loadIndex() })
        root.addView(row)
        setContentView(root)

        if (lines.isEmpty()) { status.text = "받아 적은 내용이 없어 회의록을 만들지 않았습니다."; return }
        val opened = cards.filter { it.opened }.joinToString("\n") { "- ${it.title} — ${it.path}" }.ifEmpty { "(없음)" }
        val agendaState = agenda.mapIndexed { i, a -> "${i + 1}. ${a.title} (${listOf("대기", "진행 중", "완료")[a.state]})" }.joinToString("\n")
        val sys = """
너는 라이언(유인우, 수행사 KSA의 PM·기획PL)의 회의록 작성 보조다. 회의 비서 앱이 실시간 음성인식으로 받아 적은 기록을 바탕으로 회의록을 마크다운으로 쓴다.

규칙:
- 기록에 없는 결정·담당자·수치·일정은 만들지 않는다. 모르면 '미정'으로 쓴다.
- 음성인식 오인식(결제→결재, 이엠에스→EAMS, 포스트→호스트 등)은 문맥과 참고 자료로 바로잡는다.
- 기록에는 화자 표시가 없다. 발언 주체가 맥락상 분명할 때만 [수행사]/[현업]처럼 적고, 아니면 주체 없이 쓴다.
- 형식 (기존 EAMS 회의록과 같게):
  1) 머리말: type: 회의록 / project / date / attendees / source: 회의 비서 앱 실시간 기록(화자 미구분) / tags
  2) # 제목 (날짜 + 회의명 — 핵심 주제)
  3) 인용 블록: 일시, 참석, 안건
  4) 안건·주제별 '질문형 소제목 + 개조식 내용'
  5) ## 확정된 결정
  6) ## 후속 조치 (담당·기한, 모르면 미정)
  7) ## 근거 자료 (회의 중 열어 본 볼트 노트 경로)
- 마크다운 본문만 출력한다. 앞뒤 설명을 붙이지 않는다.
""".trimIndent()
        val user = "회의 이름: $meetingName\n날짜: $date\n회의 범위: ${scope.ifEmpty { "전체" }}\n참석자:\n${participants.ifBlank { "(미입력)" }}\n\n" +
            "안건과 상태:\n${agendaState.ifEmpty { "(없음)" }}\n\n회의 중 열어 본 자료:\n$opened\n\n실시간 기록:\n" +
            lines.joinToString("\n") { "[${msLabel(it.ms)}] ${it.text}" }
        thread {
            try {
                val md = Claude(Prefs.get(this, Prefs.CLAUDE_KEY)).minutes(sys, user)
                ui.post { minutesMd = md; body.text = md; status.text = "검토 후 [볼트에 저장]을 눌러 주세요."; saveBtn.isEnabled = true }
            } catch (e: Exception) {
                ui.post {
                    status.text = "회의록 작성 실패: ${e.message}\n실시간 기록만 저장할 수 있습니다."
                    minutesMd = transcriptMd(date); body.text = minutesMd; saveBtn.isEnabled = true
                }
            }
        }
    }

    override fun onDestroy() {
        recognizer?.stop()
        super.onDestroy()
    }
}
