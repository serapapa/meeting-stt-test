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
        Usage.init(this)
        Processor.priorMinutes = { m -> priorMinutesText(m) }
        C.apply(this)
        setTheme(if (C.dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        applyBars()
        val need = listOf(Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 2)
        // 자동으로 보냈을 때 그 회의를 보고 있으면 바로 HUBIT 회의록 작성 화면으로
        Hubit.onSent = { id, url -> ui.post { if (resumed && !inMeeting && screen == "home" && currentId == id) HubitLauncher.open(this, url) } }
        // 회의 후 처리 진행 → 열려 있는 화면에 반영
        Processor.listener = { id, big ->
            if (screen == "home") {
                if (big) showHome(currentId, if (currentId == id && MeetingStore.get(this, id)?.status == "draft") 1 else detailTab)
                else if (currentId == id) MeetingStore.get(this, id)?.let { updateProgress(it) }
            }
        }
        showHome(null, 0)
        if (indexFile.exists()) loadIndex { if (screen == "home") indexStatus?.text = indexLabel() }
        autoIndex()
        // 오늘 일정 미리 읽기 (목록 위 '오늘 일정' 줄)
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) thread {
            val ev = try { CalendarRepo.day(this, 0) } catch (_: Exception) { null }
            ui.post { todayEvents = ev; if (screen == "home" && currentId != null) showHome(currentId, detailTab) }
        }
        openFromIntent(intent)
        if (crashFile.exists()) {
            val txt = crashFile.readText(); crashFile.delete()
            android.app.AlertDialog.Builder(this, dialogTheme()).setTitle("지난번에 앱이 멈췄어요")
                .setMessage("이 내용을 복사해서 보내 주세요.\n\n" + txt.take(3000))
                .setPositiveButton("복사") { _, _ ->
                    (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("crash", txt))
                }.setNegativeButton("닫기", null).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent); openFromIntent(intent)
    }

    /** 푸시를 누르면 그 회의의 해당 탭으로 (회의 중이면 방해하지 않음). */
    private fun openFromIntent(i: Intent?) {
        if (i == null || inMeeting) return
        if (i.action == Intent.ACTION_SEND || i.action == Intent.ACTION_SEND_MULTIPLE) {
            // 삼성 녹음기 등에서 공유받은 화자별 텍스트 — 글, .txt, .docx 모두 받는다
            var text = i.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val uris = ArrayList<Uri>()
            @Suppress("DEPRECATION") (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.add(it) }
            @Suppress("DEPRECATION") i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            var audioOnly = false
            if (Import.parse(text) == null) for (u in uris) {
                val type = contentResolver.getType(u).orEmpty(); val name = u.lastPathSegment.orEmpty().lowercase()
                val t = try { readShared(u, type, name) } catch (_: Exception) { null }
                if (t == null && type.startsWith("audio")) audioOnly = true
                if (t != null && Import.parse(t) != null) { text = t; break }
                if (t != null && text.isBlank()) text = t
            }
            i.action = Intent.ACTION_MAIN; i.removeExtra(Intent.EXTRA_TEXT); i.removeExtra(Intent.EXTRA_STREAM)
            when {
                text.isNotBlank() -> showImport(text)
                audioOnly -> toast("녹음 파일만 왔어요. 삼성 녹음기의 '텍스트 변환' 화면에서 공유 → 텍스트(또는 문서)로 보내 주세요")
                else -> toast("받은 내용에서 글을 찾지 못했어요")
            }
            return
        }
        if (i.getBooleanExtra("setup", false)) {
            i.removeExtra("setup"); setupMode = true; showSettings(); toast("HUBIT 주소를 넣고 저장해 주세요"); return
        }
        val d = i.data
        if (i.action == Intent.ACTION_VIEW && d != null && d.scheme == "hubit") {
            i.data = null
            val url = d.getQueryParameter("url"); val key = d.getQueryParameter("key")
            if (!url.isNullOrBlank() && url.startsWith("https://")) Prefs.set(this, Hubit.URL_KEY, url)
            if (!key.isNullOrBlank()) { Prefs.set(this, Hubit.TOKEN_KEY, key); toast("HUBIT과 연결됐어요 · ${d.getQueryParameter("archive").orEmpty()}"); autoIndex(force = true) }
            when (d.host) {
                "record" -> startNewMeeting()
                "link" -> sendPendingOrBack()     // 연결만: 못 보낸 녹음이 있으면 보내고 HUBIT 으로
                else -> showHome(null, 0)         // recordings: 폰 녹음 목록
            }
            return
        }
        val id = i.getLongExtra("meetingId", 0L)
        if (id > 0) { i.removeExtra("meetingId"); showHome(id, i.getIntExtra("tab", 0)) }
    }

    /** 공유받은 파일에서 글 꺼내기: .txt 는 그대로, .docx 는 문단별로. 그 밖(소리 등)은 null. */
    private fun readShared(u: Uri, type: String, name: String): String? {
        val bytes = contentResolver.openInputStream(u)?.use { it.readBytes() } ?: return null
        val isZip = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        if (isZip || type.contains("wordprocessingml") || name.endsWith(".docx")) {
            java.util.zip.ZipInputStream(bytes.inputStream()).use { z ->
                var e = z.nextEntry
                while (e != null) {
                    if (e.name == "word/document.xml") {
                        val xml = z.readBytes().toString(Charsets.UTF_8)
                        return xml.replace(Regex("</w:p>"), "\n").replace(Regex("<w:tab/>"), " ").replace(Regex("<w:br/>"), "\n")
                            .replace(Regex("<[^>]+>"), "").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("&quot;", "\"")
                    }
                    e = z.nextEntry
                }
            }
            return null
        }
        if (type.startsWith("audio") || type.startsWith("video") || type.startsWith("image")) return null
        return decodeText(bytes)
    }

    /** 글자 인코딩 알아내기: UTF-16(삼성 녹음기 .txt), UTF-8, 옛 한글(MS949) */
    private fun decodeText(b: ByteArray): String {
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return String(b, 3, b.size - 3, Charsets.UTF_8)
        // BOM 없는 UTF-16: 짝수/홀수 자리에 0 바이트가 많음
        val n = minOf(b.size, 4000); var evenZero = 0; var oddZero = 0
        for (i in 0 until n) if (b[i] == 0.toByte()) { if (i % 2 == 0) evenZero++ else oddZero++ }
        if (oddZero > n / 10) return String(b, Charsets.UTF_16LE)
        if (evenZero > n / 10) return String(b, Charsets.UTF_16BE)
        val t = b.toString(Charsets.UTF_8)
        return if (t.count { it == '\uFFFD' } > t.length / 20) String(b, charset("MS949")) else t
    }

    /** 같은 프로젝트 최근 회의록 3건 (볼트 색인의 '회의록' 폴더) — 화자 매핑 근거. */
    private fun priorMinutesText(m: Meeting): String {
        val idx = index ?: return ""
        val notes = idx.notes.filter { n -> n.path.contains("회의록") && !n.path.contains("_원문_") && (m.scope.isEmpty() || n.path.startsWith(m.scope + "/")) }
            .sortedByDescending { it.date.ifEmpty { it.path } }.take(3)
        return notes.joinToString("\n\n") { n ->
            "### ${n.path}\n" + idx.chunks.filter { it.note == n.id }.joinToString("\n") { it.text }.take(7000)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && wantRecord) { wantRecord = false; startNewMeeting(); return }
        if (requestCode == 1 && wantRecord) { wantRecord = false; toast("마이크 권한이 있어야 녹음할 수 있어요") }
        if (screen == "home") showHome(currentId, detailTab)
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
        if (inMeeting) layoutMeeting() else if (screen == "home") showHome(currentId, detailTab) else if (screen == "settings") showSettings()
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
        val idx = index ?: return if (indexFile.exists()) "색인 여는 중…" else "색인 없음 — HUBIT과 연결되면 자동으로 받아요"
        return "HUBIT 문서 ${"%,d".format(idx.notes.size)}개 · 조각 ${"%,d".format(idx.chunks.size)}개 · ${idx.built.take(16).replace('T', ' ')} 기준"
    }

    private fun loadIndex(then: (() -> Unit)? = null) {
        thread {
            try {
                val idx = VaultIndex.load(indexFile)
                ui.post { index = idx; indexStatus?.text = indexLabel(); then?.invoke() }
            } catch (e: Exception) { ui.post { indexStatus?.text = "색인 열기 실패: ${e.message}" } }
        }
    }

    /** 새 색인이 있으면 조용히 받아서 바꾼다 (HUBIT 문서·지식에서, 바뀐 게 없으면 그대로). */
    private fun autoIndex(force: Boolean = false) {
        if (!Hubit.ready(this)) return
        thread {
            try {
                val tmp = File(filesDir, "meeting-index.tmp")
                val tag = Hubit.downloadIndex(this, tmp, if (force || !indexFile.exists()) "" else Prefs.get(this, Prefs.INDEX_STAMP))
                if (tag == null) { ui.post { indexStatus?.text = indexLabel() }; return@thread }
                indexFile.delete(); tmp.renameTo(indexFile)
                Prefs.set(this, Prefs.INDEX_STAMP, tag)
                loadIndex()
            } catch (e: Exception) { ui.post { indexStatus?.text = indexLabel() + " (새 색인 확인 실패: ${e.message?.take(60)})" } }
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

    // ---------- 1. 홈: 왼쪽 회의 목록 + 오른쪽 (새 회의 캘린더 / 회의 상세) ----------
    private var currentId: Long? = null      // 오른쪽에 열린 회의
    private var detailTab = 0                // 0 대화, 1 회의록, 2 추천 자료
    private var todayEvents: List<CalendarRepo.Event>? = null

    private fun wide() = resources.configuration.screenWidthDp >= 480

    /** 넓으면 [목록 | 오른쪽], 좁으면(커버) 오른쪽이 있을 때 오른쪽만. */
    private fun split(right: View?): View {
        val listView = listPane()
        if (!wide()) {
            val root = vbox(12).apply { setBackgroundColor(C.BG) }
            if (right == null) root.addView(listView, lp(MATCH, 0, 1f))
            else {
                root.addView(tv("‹ 회의 목록", 14f, C.ACCTX, true).apply { setPadding(dp(4), 0, 0, dp(8)); setOnClickListener { currentId = null; showList() } })
                right.background = box(C.PANEL, 16, 1); right.setPadding(dp(14), dp(12), dp(14), dp(12))
                root.addView(right, lp(MATCH, 0, 1f))
            }
            return root
        }
        val root = hbox().apply { gravity = Gravity.TOP; setPadding(dp(12), dp(12), dp(12), dp(12)); setBackgroundColor(C.BG) }
        root.addView(listView, lp(0, MATCH, 1f).apply { rightMargin = dp(12) })
        val r = right ?: tv("", 14f)
        r.background = box(C.PANEL, 16, 1); r.setPadding(dp(16), dp(14), dp(16), dp(14))
        root.addView(r, lp(0, MATCH, 2f))
        return root
    }

    private fun showList() { screen = "home"; setContentView(split(null)) }

    /** id 가 있으면 그 회의 상세(탭), 없으면 새 회의(캘린더). */
    private fun showHome(id: Long? = currentId, tab: Int = detailTab) {
        screen = "home"; inMeeting = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        currentId = id; detailTab = tab
        val m = id?.let { MeetingStore.get(this, it) }
        if (m == null) { currentId = null; if (wide()) setContentView(split(calendarPane())) else showList(); return }
        renderedStatus = m.status
        setContentView(split(detailPane(m)))
    }

    private fun showCalendar() { currentId = null; screen = "home"; setContentView(split(calendarPane())) }

    private fun statusChip(m: Meeting): TextView = if (m.status != "converting" && Hubit.sentUrl(this, m.id).isNotEmpty()) chip("HUBIT으로 보냄", "ok") else when (m.status) {
        "converting" -> chip("텍스트로 바꾸는 중 ${m.progress}%", "acc")
        "writing" -> chip("회의록 정리 중 ${m.progress}%", "acc")
        "draft" -> chip("초안 — 다듬는 중", "warn")
        "final" -> chip("워드 완성", "ok")
        "mapping" -> chip("HUBIT으로 보내기 전", "yel")
        else -> chip("받아 적기 끝")
    }

    private fun listPane(): View {
        val p = Panel(this, "폰 녹음")
        val all = MeetingStore.all(this)
        p.right.addView(chip("${all.size}"))
        p.right.addView(tv("  ⚙", 20f, C.SUB).apply { setPadding(dp(8), dp(8), dp(4), dp(8)); setOnClickListener { showSettings() } })
        val h = p.content
        // 오늘 일정 줄: 지금 이후 첫 일정 → 누르면 회의 준비
        val next = todayEvents?.firstOrNull { !it.allDay && it.end > System.currentTimeMillis() }
        if (next != null) {
            val row = hbox().apply { background = box(C.ACCENT_BG, 10); setPadding(dp(12), dp(8), dp(10), dp(8)) }
            row.addView(tv("오늘 일정", 12f, C.ACCTX, true), lp(WRAP, WRAP).apply { rightMargin = dp(8) })
            row.addView(tv("${hm.format(Date(next.begin))} ${next.title}", 13f, C.TEXT).apply { maxLines = 1 }, lp(0, WRAP, 1f))
            row.addView(chip("시작 ›", "acc"))
            row.setOnClickListener { showSetup(next) }
            h.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
        }
        if (all.isEmpty()) h.addView(tv("아직 녹음이 없어요. 아래 [● 녹음 시작]을 누르세요.\n끝나면 텍스트로 바꿔 HUBIT 회의록 작성으로 넘어가요.", 13f, C.DIM))
        all.forEach { m ->
            val on = m.id == currentId
            val row = vbox().apply { background = rowBg(on); setPadding(dp(12), dp(10), dp(12), dp(10)) }
            val top = hbox()
            top.addView(tv(MeetingStore.dateLabel(m.start), 12f, C.SUB), lp(0, WRAP, 1f))
            top.addView(tv("${m.durationMin()}분", 12f, C.SUB))
            row.addView(top)
            row.addView(tv(m.name, 15f, C.TEXT, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(3), 0, dp(5)) })
            val chips = hbox()
            chips.addView(statusChip(m))

            row.addView(chips)
            row.setOnClickListener { showHome(m.id, if (m.status in listOf("draft", "final", "writing")) 1 else 0) }
            row.setOnLongClickListener {
                android.app.AlertDialog.Builder(this, dialogTheme()).setTitle("이 회의를 목록에서 지울까요?")
                    .setMessage("${m.name}\n폰 안의 기록만 지워요. HUBIT으로 보낸 내용은 그대로예요. 지우면 되돌릴 수 없어요.")
                    .setNegativeButton("취소", null)
                    .setPositiveButton("지우기") { _, _ -> MeetingStore.delete(this, m.id); if (currentId == m.id) currentId = null; showHome(currentId, detailTab) }.show()
                true
            }
            h.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
        val wrap = vbox()
        // 맨 위: HUBIT 으로 돌아가기 (앱의 첫 화면은 HUBIT)
        val back = hbox().apply { setPadding(dp(4), 0, 0, dp(10)) }
        back.addView(tv("‹ HUBIT", 16f, C.ACCTX, true).apply { setPadding(0, dp(6), dp(12), dp(6)); setOnClickListener { HubitLauncher.open(this@MainActivity, null); finish() } })
        back.addView(View(this), lp(0, 1, 1f))
        if (todayEvents != null || checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED)
            back.addView(tv("일정에서 고르기", 13f, C.SUB, true).apply { setPadding(dp(10), dp(6), dp(4), dp(6)); setOnClickListener { showCalendar() } })
        wrap.addView(back)
        wrap.addView(p.root, lp(MATCH, 0, 1f))
        wrap.addView(btn("● 녹음 시작", primary = true) { startNewMeeting() }, lp(MATCH, dp(56)).apply { topMargin = dp(12) })
        indexStatus = tv(indexLabel(), 11f, C.DIM).apply { setPadding(dp(6), dp(6), 0, 0); maxLines = 1 }
        wrap.addView(indexStatus)
        return wrap
    }

    // ---------- 회의 상세: 대화 · 회의록 · 추천 자료 ----------
    private var renderedStatus = ""
    private var progBar: ProgressBar? = null
    private var progPct: TextView? = null
    private var progStage: TextView? = null
    private var preview: TextView? = null
    private var previewScroll: ScrollView? = null
    private val SPK_COLORS = listOf("#4C8DFF", "#2FBF71", "#E8A317", "#A970F0", "#E8618C", "#26A6A6").map { android.graphics.Color.parseColor(it) }
    private fun spkColor(i: Int) = SPK_COLORS[((i % SPK_COLORS.size) + SPK_COLORS.size) % SPK_COLORS.size]

    private fun detailPane(m: Meeting): View {
        // 앱이 꺼져 전환이 중단된 회의는 받아 적은 그대로 이어 가게 한다
        if ((m.status == "converting" || m.status == "writing") && !Processor.isRunning(m.id)) {
            m.note = if (m.status == "converting") "화자 전환이 중단됐어요 — 받아 적은 그대로 회의록을 만들 수 있어요" else "회의록 정리가 중단됐어요 — 다시 눌러 주세요"
            m.status = "mapping"; MeetingStore.save(this, m)
        }
        progBar = null; progPct = null; progStage = null; preview = null
        val pane = vbox()
        val h1 = hbox()
        h1.addView(tv(m.name, 17f, C.TEXT, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, lp(0, WRAP, 1f))
        h1.addView(statusChip(m))
        pane.addView(h1)
        val h2 = hbox()
        // HUBIT 과 연결되면 회의록은 HUBIT 에서 쓴다 → [대화 | 추천 자료] 만 (옛 회의록이 있으면 그대로 보여 준다)
        val oldMinutes = !Hubit.ready(this) || m.minutes.isNotBlank()
        if (!oldMinutes && detailTab == 1) detailTab = 2
        val tabIds = if (oldMinutes) listOf(0, 1, 2) else listOf(0, 2)
        val tabNames = tabIds.map { listOf("대화", "회의록", "추천 자료 ${m.refs.size}")[it] }
        h2.addView(tabs(tabNames, tabIds.indexOf(detailTab).coerceAtLeast(0)) { detailTab = tabIds[it]; showHome(m.id, tabIds[it]) })
        h2.addView(View(this), lp(0, 1, 1f))
        if (wide()) h2.addView(tv("${MeetingStore.dateLabel(m.start)} · ${m.durationMin()}분" + (if (m.round.isNotEmpty()) " · ${m.round}" else "") +
            (if (m.scope.isNotEmpty()) " · 📁 ${m.scope.substringAfterLast('/')}" else ""), 12f, C.SUB))
        pane.addView(h2, lp(MATCH, WRAP).apply { topMargin = dp(10) })
        pane.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(steps(m)) }, lp(MATCH, WRAP).apply { topMargin = dp(10) })
        if (m.note.isNotEmpty()) pane.addView(tv(m.note, 12f, C.WARN).apply { setPadding(dp(2), dp(6), 0, 0) })
        val body = vbox()
        pane.addView(body, lp(MATCH, 0, 1f).apply { topMargin = dp(10) })
        when (detailTab) { 0 -> talkTab(m, body); 1 -> minutesTab(m, body); else -> refsTab(m, body) }
        if (oldMinutes && detailTab < 2 && m.status in listOf("mapping", "draft", "final")) pane.addView(chatPanel(m), lp(MATCH, WRAP).apply { topMargin = dp(8) })
        return pane
    }

    private fun steps(m: Meeting): View {
        val cur = if (m.status == "converting" || m.status == "recorded") 1 else if (Hubit.sentUrl(this, m.id).isEmpty()) 2 else 3
        val row = hbox()
        listOf("녹음", "텍스트로 바꾸기", "HUBIT으로 보내기", "HUBIT 회의록 작성").forEachIndexed { i, n ->
            val done = i < cur; val on = i == cur
            val r = hbox().apply { background = rowBg(on); setPadding(dp(8), dp(5), dp(12), dp(5)) }
            r.addView(num(if (done) "✓" else "${i + 1}", done || on))
            r.addView(tv(n, 13f, if (done || on) C.TEXT else C.DIM, on))
            row.addView(r, lp(WRAP, WRAP).apply { rightMargin = dp(6) })
        }
        return row
    }

    private fun progressBlock(holder: LinearLayout, title: String, m: Meeting, sub: String) {
        val head = hbox()
        head.addView(tv(title, 15f, C.TEXT, true), lp(0, WRAP, 1f))
        progPct = tv("${m.progress}%", 15f, C.ACCTX, true); head.addView(progPct)
        holder.addView(head)
        progBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = m.progress
            progressTintList = android.content.res.ColorStateList.valueOf(C.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(C.SUNK)
        }
        holder.addView(progBar, lp(MATCH, dp(12)).apply { topMargin = dp(8) })
        progStage = tv("${m.stage} — $sub", 12f, C.SUB).apply { setPadding(0, dp(6), 0, 0) }
        holder.addView(progStage)
    }

    private fun updateProgress(m: Meeting) {
        progBar?.progress = m.progress; progPct?.text = "${m.progress}%"
        preview?.let { p -> p.text = m.minutes; previewScroll?.post { previewScroll?.fullScroll(View.FOCUS_DOWN) } }
    }

    // ----- 대화 탭: 화자별 텍스트 -----
    private fun talkTab(m: Meeting, body: LinearLayout) {
        if (m.status == "converting") {
            progressBlock(body, "텍스트로 바꾸는 중", m, "이 화면을 두면 끝나자마자 HUBIT 회의록 작성이 열려요")
            body.addView(kv("다른 일 해도 돼요", tv("다른 앱을 써도 계속 바꿔요. 끝나면 알림이 오고, 알림을 누르면 HUBIT 회의록 작성으로 가요.", 14f)), lp(MATCH, WRAP).apply { topMargin = dp(14) })
            body.addView(View(this), lp(MATCH, 0, 1f))
            val row = hbox()
            row.addView(btn("원문 공유") { share(Processor.transcriptText(m), "${m.name} 실시간 기록") })
            row.addView(View(this), lp(0, 1, 1f))
            row.addView(btn("HUBIT으로 돌아가기", primary = true) { HubitLauncher.open(this, null); finish() })
            body.addView(row)
            return
        }
        val u = m.utts
        if (m.status == "mapping" && (m.mapping.isNotEmpty() || m.questions.any { !it.answered })) mappingBlock(m, body)
        if (u != null) {
            val ids = u.map { it.spk }.distinct().sorted()
            val chips = hbox()
            chips.addView(tv("화자", 12f, C.SUB), lp(WRAP, WRAP).apply { rightMargin = dp(6) })
            ids.forEach { id ->
                val named = !m.names[id].isNullOrBlank()
                chips.addView(chip("${id + 1}  ${m.label(id)}" + if (named) "" else " — 눌러서 지정", if (named) "" else "warn").apply {
                    if (named) setTextColor(spkColor(id))
                    setOnClickListener { speakerSheet(m, id) }
                }, lp(WRAP, WRAP).apply { rightMargin = dp(6) })
            }
            body.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
        }
        val list = vbox()
        body.addView(ScrollView(this).apply { addView(list) }, lp(MATCH, 0, 1f).apply { topMargin = dp(10) })
        if (u != null) u.forEachIndexed { i, x ->
            val row = hbox().apply { gravity = Gravity.TOP; setPadding(0, dp(6), 0, dp(6)) }
            row.addView(tv("${x.spk + 1}", 13f, spkColor(x.spk), true).apply {
                gravity = Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(C.alpha(spkColor(x.spk), 0x40)) }
            }, lp(dp(30), dp(30)).apply { rightMargin = dp(10) })
            val col = vbox()
            val nm = hbox()
            nm.addView(tv(m.label(x.spk) + " ▾", 13f, spkColor(x.spk), true).apply { setOnClickListener { speakerSheet(m, x.spk) } })
            nm.addView(tv("  " + msLabel(x.ms), 12f, C.DIM))
            col.addView(nm)
            col.addView(tv(x.text, 14f, C.TEXT))
            row.addView(col, lp(0, WRAP, 1f))
            row.setOnLongClickListener { reassign(m, i); true }
            list.addView(row)
        } else m.lines.forEach { l ->
            list.addView(tv("[${msLabel(l.ms)}] ${l.text}", 14f, C.TEXT).apply { setPadding(0, dp(4), 0, dp(4)) })
        }
        if (u != null) body.addView(tv("화자 이름을 누르면 그 화자 문장 전체에, 문장을 길게 누르면 그 문장만 바꿔요", 11f, C.DIM).apply { setPadding(0, dp(6), 0, 0) })
        val row = hbox().apply { setPadding(0, dp(8), 0, 0) }
        row.addView(btn("원문 공유") { share(Processor.transcriptText(m), "${m.name} 실시간 기록") })
        row.addView(View(this), lp(0, 1, 1f))
        row.addView(hubitButton(m))
        body.addView(row)
    }

    /** HUBIT 으로 보내기 (보낸 뒤에는 HUBIT 에서 열기, 길게 누르면 다시 보내기) */
    private fun hubitButton(m: Meeting): android.widget.Button {
        val sent = Hubit.sentUrl(this, m.id)
        val b = btn(if (sent.isNotEmpty()) "HUBIT에서 회의록 만들기 ↗" else "HUBIT으로 보내 회의록 만들기", primary = true) {}
        fun open(u: String) = try { HubitLauncher.open(this, u) } catch (_: Exception) {}
        fun send() {
            if (!Hubit.ready(this)) {
                val u = Hubit.url(this)
                if (u.startsWith("https://")) { toast("HUBIT에서 '이 공간과 연결하기'를 눌러 주세요"); open("$u/#/app-link") }
                else { toast("설정에 HUBIT 주소를 넣어 주세요"); showSettings() }
                return
            }
            b.isEnabled = false; b.text = "보내는 중…"
            thread {
                try { val u = Hubit.send(this, m); ui.post { toast("HUBIT으로 보냈어요"); b.isEnabled = true; b.text = "HUBIT에서 회의록 만들기 ↗"; open(u) } }
                catch (e: Exception) { ui.post { toast("못 보냈어요: ${e.message}"); b.isEnabled = true; b.text = "HUBIT으로 보내 회의록 만들기" } }
            }
        }
        b.setOnClickListener { val u = Hubit.sentUrl(this, m.id); if (u.isNotEmpty()) open(u) else send() }
        b.setOnLongClickListener { if (Hubit.sentUrl(this, m.id).isNotEmpty()) { toast("HUBIT으로 다시 보내요"); send() }; true }
        b.isEnabled = m.status != "converting" && (m.lines.isNotEmpty() || !m.utts.isNullOrEmpty())
        return b
    }

    private fun startWrite(m: Meeting) {
        fun go() { mergeUtts(m); MeetingStore.save(this, m); Processor.write(this, m); detailTab = 1; showHome(m.id, 1) }
        val open = m.questions.count { !it.answered }
        if (open > 0 && m.minutes.isBlank()) android.app.AlertDialog.Builder(this, dialogTheme()).setTitle("확인 안 한 질문이 ${open}개 있어요")
            .setMessage("그대로 진행하면 그 부분은 초안에 [화자 확인 필요]로 남아요.")
            .setNegativeButton("확인하러 가기", null).setPositiveButton("그대로 초안 작성") { _, _ -> go() }.show()
        else if (m.minutes.isNotBlank()) android.app.AlertDialog.Builder(this, dialogTheme()).setTitle("회의록을 다시 쓸까요?")
            .setMessage("지금 회의록(직접 고친 내용 포함)은 새로 쓴 회의록으로 바뀌어요.")
            .setNegativeButton("취소", null).setPositiveButton("다시 쓰기") { _, _ -> go() }.show()
        else go()
    }

    /** 참석자 후보(준비 때 입력한 참석자 + 이미 붙인 이름). */
    private fun candidates(m: Meeting): List<String> =
        (m.participants.split(Regex("[\n,，]")).map { it.trim() } + m.names.values).filter { it.isNotBlank() }.distinct()

    /** 화자 한 명 전체에 이름 붙이기 (시트). */
    private fun speakerSheet(m: Meeting, spk: Int) {
        val u = m.utts ?: return
        val box = vbox(16)
        box.addView(tv("이 화자의 문장 ${u.count { it.spk == spk }}개에 모두 적용해요", 12f, C.SUB))
        val input = input("직접 입력 (예: 이광진 팀장 · 현업)", value = m.names[spk] ?: "")
        val flow = vbox().apply { setPadding(0, dp(8), 0, dp(8)) }
        var row = hbox(); var count = 0
        candidates(m).forEach { c ->
            if (count == 2) { flow.addView(row); row = hbox(); count = 0 }
            row.addView(chip(c, "acc").apply { setOnClickListener { input.setText(c) } }, lp(WRAP, WRAP).apply { rightMargin = dp(6); bottomMargin = dp(6) })
            count++
        }
        if (count > 0) flow.addView(row)
        box.addView(flow); box.addView(input)
        android.app.AlertDialog.Builder(this, dialogTheme()).setTitle("화자${spk + 1}은 누구인가요?").setView(box)
            .setNegativeButton("취소", null)
            .setPositiveButton("적용") { _, _ ->
                val name = input.text.toString().trim()
                val other = m.names.entries.firstOrNull { it.key != spk && it.value == name && name.isNotEmpty() }?.key
                if (other != null) { u.forEach { if (it.spk == spk) it.spk = other }; m.names.remove(spk) }   // 같은 사람 → 합치기
                else if (name.isEmpty()) m.names.remove(spk) else m.names[spk] = name
                MeetingStore.save(this, m); showHome(m.id, 0)
            }.show()
    }

    /** 문장 하나만 다른 화자로. */
    private fun reassign(m: Meeting, i: Int) {
        val u = m.utts ?: return
        val ids = u.map { it.spk }.distinct().sorted()
        val labels = ids.map { "${it + 1}. ${m.label(it)}" } + "＋ 새 화자"
        android.app.AlertDialog.Builder(this, dialogTheme()).setTitle("이 문장의 화자")
            .setItems(labels.toTypedArray()) { _, w ->
                val target = if (w < ids.size) ids[w] else (ids.maxOrNull() ?: -1) + 1
                u[i].spk = target
                MeetingStore.save(this, m)
                if (w >= ids.size) speakerSheet(m, target) else showHome(m.id, 0)
            }.setNegativeButton("취소", null).show()
    }

    private fun mergeUtts(m: Meeting) {
        val u = m.utts ?: return
        val out = ArrayList<Speakers.Utt>()
        for (x in u) if (out.isNotEmpty() && out.last().spk == x.spk) {
            val l = out.removeAt(out.size - 1); out.add(Speakers.Utt(l.ms, l.spk, l.text + " " + x.text))
        } else out.add(x)
        m.utts = out
    }

    // ----- 회의록 탭 -----
    private val saveMinutes = Runnable { currentId?.let { id -> MeetingStore.get(this, id)?.let { MeetingStore.save(this, it) } } }

    private fun minutesTab(m: Meeting, body: LinearLayout) {
        if (m.status == "writing") {
            progressBlock(body, "주제별 회의록 정리", m, "EAMS 회의록 양식 · 끝나면 푸시로 알려 드려요")
            val p = tv(m.minutes, 13f, C.SUB)
            preview = p
            previewScroll = ScrollView(this).apply { background = box(C.SUNK, 12); setPadding(dp(14), dp(12), dp(14), dp(12)); addView(p) }
            body.addView(previewScroll, lp(MATCH, 0, 1f).apply { topMargin = dp(12) })
            return
        }
        if (m.minutes.isBlank()) {
            body.addView(tv(if (m.status == "converting") "화자별 텍스트 전환이 끝나면 HUBIT으로 보내요." else "회의록은 HUBIT에서 만들어요. 화자 이름을 확인한 뒤 아래 버튼을 누르세요.", 14f, C.SUB))
            body.addView(View(this), lp(MATCH, 0, 1f))
            body.addView(hubitButton(m), lp(WRAP, dp(48)))
            return
        }
        val head = hbox()
        head.addView(chip(if (m.status == "final") "워드 완성 · ${m.wordName}" else "초안 — 라이언 수정 중", if (m.status == "final") "ok" else "warn"))
        head.addView(View(this), lp(0, 1, 1f))
        head.addView(chip("✎ 눌러서 바로 수정", "acc"))
        body.addView(head)
        val edit = android.widget.EditText(this).apply {
            setText(m.minutes); setTextColor(C.TEXT); textSize = 14f; background = null; gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { m.minutes = e.toString(); ui.removeCallbacks(saveMinutes); ui.postDelayed(saveMinutes, 1000) }
            })
        }
        body.addView(ScrollView(this).apply { background = box(C.SUNK, 12); setPadding(dp(12), dp(8), dp(12), dp(8)); addView(edit) }, lp(MATCH, 0, 1f).apply { topMargin = dp(10) })
        val status = tv("", 12f, C.SUB)
        val row = hbox().apply { setPadding(0, dp(10), 0, 0) }
        fun gap() = row.addView(View(this), lp(dp(8), 1))
        row.addView(btn("회의록 공유") { share(m.minutes, "${m.name} 회의록") }); gap()
        row.addView(btn("원문 공유") { share(Processor.transcriptText(m), "${m.name} 실시간 기록") }); gap()
        row.addView(hubitButton(m))

        body.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) })
        body.addView(status)
    }

    // ----- 화자 매핑 추천 + 라이언에게 확인할 것 -----
    private fun mappingBlock(m: Meeting, body: LinearLayout) {
        val box = vbox().apply { background = box(C.ROW, 12); setPadding(dp(12), dp(10), dp(12), dp(10)) }
        box.addView(tv("화자 매핑 추천 — 이번 맥락 + 같은 프로젝트 최근 회의록 3건 대조", 13f, C.TEXT, true))
        m.mapping.sortedBy { it.id }.forEach { mp ->
            val r = hbox().apply { setPadding(0, dp(6), 0, 0) }
            r.addView(tv("${mp.id + 1}", 12f, spkColor(mp.id), true).apply { gravity = Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(C.alpha(spkColor(mp.id), 0x40)) } },
                lp(dp(24), dp(24)).apply { rightMargin = dp(8) })
            r.addView(chip(m.label(mp.id) + " ▾", if (m.names[mp.id].isNullOrBlank()) "warn" else "acc").apply { setOnClickListener { speakerSheet(m, mp.id) } })
            r.addView(tv("  " + mp.why, 12f, C.SUB).apply { maxLines = 2 }, lp(0, WRAP, 1f))
            r.addView(chip(mp.conf, when (mp.conf) { "확실" -> "ok"; "높음" -> "acc"; else -> "warn" }))
            box.addView(r)
        }
        val qs = m.questions.filter { !it.answered }
        if (qs.isNotEmpty()) {
            box.addView(tv("✦ 라이언에게 확인할 것 — 추측하지 않고 여쭤요", 13f, C.WARN, true).apply { setPadding(0, dp(10), 0, dp(2)) })
            qs.forEach { q ->
                box.addView(tv("• " + q.ask, 13f, C.TEXT).apply { setPadding(0, dp(4), 0, dp(4)) })
                val ops = hbox()
                q.options.forEach { o -> ops.addView(chip(o, "acc").apply { setOnClickListener { answer(m, q, o) } }, lp(WRAP, WRAP).apply { rightMargin = dp(6) }) }
                ops.addView(chip("직접 입력").apply { setOnClickListener {
                    val e = input("소속 : 이름 직급 또는 팀 이름")
                    android.app.AlertDialog.Builder(this@MainActivity, dialogTheme()).setTitle("누구인가요?").setView(vbox(16).apply { addView(e) })
                        .setNegativeButton("취소", null).setPositiveButton("적용") { _, _ -> if (e.text.isNotBlank()) answer(m, q, e.text.toString().trim()) }.show() } })
                box.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(ops) })
            }
        }
        body.addView(ScrollView(this).apply { addView(box) }, lp(MATCH, WRAP).apply { bottomMargin = dp(8) })
    }

    /** 질문 답: 'S3' → 화자 3, 그 밖의 글 → 그 이름(이미 있는 이름이면 그 화자). q.i < 0 이면 화자 전체 질문. */
    private fun answer(m: Meeting, q: Meeting.Question, opt: String) {
        val u = m.utts ?: return
        val sNo = Regex("^S\\s*(\\d+)").find(opt.trim())?.groupValues?.get(1)?.toIntOrNull()?.minus(1)
        fun target(): Int = sNo ?: m.names.entries.firstOrNull { it.value == opt }?.key
            ?: ((u.map { it.spk } + m.names.keys).maxOrNull() ?: -1).plus(1).also { m.names[it] = opt }
        if (q.i < 0) {
            val spk = -q.i - 1
            if (sNo != null && sNo != spk) u.forEach { if (it.spk == spk) it.spk = sNo }
            else if (sNo == null) { val other = m.names.entries.firstOrNull { it.key != spk && it.value == opt }?.key
                if (other != null) u.forEach { if (it.spk == spk) it.spk = other } else m.names[spk] = opt }
        } else u.getOrNull(q.i)?.spk = target()
        q.answered = true
        MeetingStore.save(this, m); showHome(m.id, 0)
    }

    // ----- Claude 와 다듬기 채팅 (제안 → [적용]) -----
    private var chatOpen = false

    private fun chatPanel(m: Meeting): View {
        val p = vbox().apply { background = box(C.SUNK, 14); setPadding(dp(12), dp(8), dp(12), dp(10)) }
        val head = hbox()
        head.addView(tv("✦ Claude와 정리하기", 13f, C.TEXT, true))
        head.addView(tv("  이 회의 대화·회의록을 보고 답해요", 11f, C.SUB), lp(0, WRAP, 1f))
        head.addView(tv(if (chatOpen) "접기 ▾" else "펼치기 ▴", 12f, C.ACCTX, true))
        head.setOnClickListener { chatOpen = !chatOpen; showHome(m.id, detailTab) }
        p.addView(head)
        if (!chatOpen) return p
        val list = vbox()
        val sc = ScrollView(this).apply { addView(list) }
        p.addView(sc, lp(MATCH, dp(if (wide()) 210 else 260)).apply { topMargin = dp(6) })
        if (m.chat.isEmpty()) list.addView(tv("예: \"화자 추천해 줘\", \"2번 안건 결론은 미정이야\", \"0601 결론 담당자가 첨부랑 맞는지 봐 줘\"", 12f, C.DIM))
        m.chat.takeLast(20).forEach { c -> list.addView(bubble(m, c), lp(MATCH, WRAP).apply { bottomMargin = dp(6) }) }
        sc.post { sc.fullScroll(View.FOCUS_DOWN) }
        val quick = hbox()
        val qs = if (detailTab == 0) listOf("화자 추천해 줘", "[화자 확인 필요] 남은 곳 알려 줘") else listOf("결론 빠진 안건 찾아 줘", "후속 조치만 정리해 줘", "규칙대로 점검해 줘")
        qs.forEach { q -> quick.addView(chip(q).apply { setOnClickListener { sendChat(m, q) } }, lp(WRAP, WRAP).apply { rightMargin = dp(6) }) }
        p.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(quick) }, lp(MATCH, WRAP).apply { topMargin = dp(6) })
        val inRow = hbox().apply { setPadding(0, dp(6), 0, 0) }
        val e = input("예: 2번 안건 결론을 '미정'으로 바꿔 줘")
        inRow.addView(e, lp(0, WRAP, 1f))
        inRow.addView(btn("보내기", primary = true) { val t = e.text.toString().trim(); if (t.isNotEmpty()) sendChat(m, t) }, lp(WRAP, dp(44)).apply { leftMargin = dp(8) })
        p.addView(inRow)
        return p
    }

    private fun bubble(m: Meeting, c: Meeting.Chat): View {
        val me = c.role == "user"
        val b = vbox().apply {
            background = if (me) box(C.ACCENT, 14) else box(C.PANEL, 14, 1)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        b.addView(tv(c.text, 13f, if (me) android.graphics.Color.WHITE else C.TEXT))
        c.edits.forEach { (f, r) ->
            b.addView(tv("− " + f.take(200), 12f, C.REC).apply { setPadding(0, dp(4), 0, 0) })
            b.addView(tv("+ " + r.take(200), 12f, C.OK))
        }
        c.spk.forEach { (i, id) -> b.addView(tv("화자: [$i] ${m.utts?.getOrNull(i)?.text?.take(40) ?: ""}… → ${m.label(id - 1)}", 12f, C.ACCTX)) }
        if (c.state == "pending") {
            val r = hbox().apply { setPadding(0, dp(6), 0, 0) }
            r.addView(chip("적용", "acc").apply { setOnClickListener { applyChat(m, c) } })
            r.addView(chip("취소").apply { setOnClickListener { c.state = "cancelled"; MeetingStore.save(this@MainActivity, m); showHome(m.id, detailTab) } }, lp(WRAP, WRAP).apply { leftMargin = dp(6) })
            b.addView(r)
        } else if (c.state.isNotEmpty()) b.addView(tv(if (c.state == "applied") "✓ 적용함" else "취소함", 11f, C.SUB))
        val wrap = hbox().apply { gravity = if (me) Gravity.END else Gravity.START }
        wrap.addView(b, lp(WRAP, WRAP).apply { if (me) leftMargin = dp(48) else rightMargin = dp(24) })
        return wrap
    }

    private fun applyChat(m: Meeting, c: Meeting.Chat) {
        var miss = 0
        c.edits.forEach { (f, r) -> if (f.isNotEmpty() && m.minutes.contains(f)) m.minutes = m.minutes.replaceFirst(f, r) else miss++ }
        c.spk.forEach { (i, id) -> m.utts?.getOrNull(i)?.spk = id - 1 }
        c.state = "applied"
        MeetingStore.save(this, m)
        if (miss > 0) toast("${miss}곳은 회의록에서 찾지 못해 바꾸지 못했어요")
        showHome(m.id, detailTab)
    }

    private fun sendChat(m: Meeting, text: String) {
        val key = Hubit.aiKey(this)
        if (key.isEmpty()) { toast("설정에서 Claude 키를 넣어 주세요"); return }
        m.chat.add(Meeting.Chat("user", text)); m.chat.add(Meeting.Chat("assistant", "…생각하는 중"))
        MeetingStore.save(this, m); chatOpen = true; showHome(m.id, detailTab)
        val dlg = m.utts?.mapIndexed { i, x -> "[$i] S${x.spk + 1}(${m.label(x.spk)}) ${msLabel(x.ms)}: ${x.text}" }?.joinToString("\n") ?: Processor.dialogue(m)
        val sys = """
너는 라이언(유인우, 수행사 KSA의 PM·기획PL)과 함께 회의록을 다듬는 보조다. 라이언과 대화하면서 회의록을 고치고, 발언별 화자를 추천한다.
- 고칠 것은 edits(찾을 글 → 바꿀 글)로 제안만 한다. 라이언이 [적용]을 눌러야 반영된다. find 는 지금 회의록에 그대로 있는 글이어야 한다.
- 라이언이 질문만 하면 고치지 말고 답만 한다(edits 빈 목록). 확인이 필요한 것은 먼저 묻는다.
- 화자를 바꿀 발언은 speakers(발언 번호 i, 화자 번호 id)로 제안한다. 누가 한 말인지 확실하지 않으면 추측하지 말고 묻는다.
- 답(message)은 짧게, 근거가 된 발언 시각을 함께.

${Processor.RULES}

[화자]
${m.names.entries.sortedBy { it.key }.joinToString("\n") { "S${it.key + 1} = ${it.value}" }.ifBlank { "(이름 없음)" }}

[대화 — 발언 번호와 화자]
${if (dlg.length > 60000) dlg.take(30000) + "\n…(중략)…\n" + dlg.takeLast(30000) else dlg}
""".trimIndent()
        val history = m.chat.dropLast(1).takeLast(12).map { (if (it.role == "user") "user" else "assistant") to it.text }.toMutableList()
        // 마지막 질문에 지금 회의록을 붙인다 (매번 최신본 기준)
        history[history.size - 1] = "user" to "[지금 회의록]\n${m.minutes.ifBlank { "(아직 없음)" }}\n\n[라이언] $text"
        while (history.isNotEmpty() && history.first().first != "user") history.removeAt(0)
        thread {
            val res = try { Claude(key, "chat", m.id).reply(sys, history) } catch (e: Exception) { org.json.JSONObject().put("message", "오류: ${e.message?.take(200)}") }
            val edits = res.optJSONArray("edits")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { it.optString("find") to it.optString("replace") }.filter { it.first.isNotEmpty() } } ?: emptyList()
            val spk = res.optJSONArray("speakers")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { it.optInt("i") to it.optInt("id") } } ?: emptyList()
            ui.post {
                m.chat.removeAt(m.chat.size - 1)
                m.chat.add(Meeting.Chat("assistant", res.optString("message"), edits, spk, if (edits.isNotEmpty() || spk.isNotEmpty()) "pending" else ""))
                MeetingStore.save(this, m)
                if (screen == "home" && currentId == m.id) showHome(m.id, detailTab)
            }
        }
    }

    // ----- 다듬기 끝 → 성과관리 양식 워드 -----
    private fun makeWord(m: Meeting) {
        MeetingStore.save(this, m)
        val ymd = fmt.format(Date(m.start)).replace("-", "")
        val topic = Regex("^#\\s.*?—\\s*(.+)$", RegexOption.MULTILINE).find(m.minutes)?.groupValues?.get(1)
            ?.split("·", ",")?.firstOrNull()?.replace(Regex("[^0-9A-Za-z가-힣]"), "")?.take(15).orEmpty()
        val def = "EAMS_회의록_${ymd}_${m.round.replace(" ", "").ifEmpty { "회의" }}${if (topic.isNotEmpty()) "_$topic" else ""}.docx"
        val box = vbox(16)
        box.addView(tv("파일 이름", 12f, C.SUB, true))
        val nameIn = input("", value = m.wordName.ifBlank { def })
        box.addView(nameIn)
        box.addView(tv("규칙 점검", 12f, C.SUB, true).apply { setPadding(0, dp(12), 0, dp(4)) })
        Word.checks(m.minutes).forEach { (ok, t) -> box.addView(tv((if (ok) "✓ " else "✗ ") + t, 13f, if (ok) C.OK else C.WARN)) }
        box.addView(tv("결론(굵게 쓴 문장)은 워드에서 빨간 글자로 들어가요. [드라이브에 저장]을 누르고 드라이브 앱에서 회의록 폴더를 고르세요.", 12f, C.SUB).apply { setPadding(0, dp(10), 0, 0) })
        fun file(): android.net.Uri {
            var n = nameIn.text.toString().trim().ifEmpty { def }; if (!n.endsWith(".docx")) n += ".docx"
            m.wordName = n; m.status = "final"; MeetingStore.save(this, m)
            val f = Word.build(File(cacheDir, "word"), n, m.minutes)
            return androidx.core.content.FileProvider.getUriForFile(this, "kr.moduit.meetingapp.files", f)
        }
        fun send(drive: Boolean) {
            val uri = file()
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_SUBJECT, m.wordName); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                if (drive) startActivity(Intent(i).setPackage("com.google.android.apps.docs")) else startActivity(Intent.createChooser(i, "워드 공유"))
            } catch (_: Exception) { startActivity(Intent.createChooser(i, "워드 저장·공유")) }
            showHome(m.id, 1)
        }
        android.app.AlertDialog.Builder(this, dialogTheme()).setTitle("성과관리 양식 워드 만들기").setView(ScrollView(this).apply { addView(box) })
            .setNeutralButton("취소", null)
            .setNegativeButton("워드 공유") { _, _ -> send(false) }
            .setPositiveButton("드라이브에 저장") { _, _ -> send(true) }.show()
    }

    // ----- 삼성 녹음기에서 가져오기 -----
    private fun showImport(text: String) {
        val p = Import.parse(text)
        if (p == null) {
            // 못 읽은 모양을 보여 주고 복사할 수 있게 (보내 주면 읽는 규칙을 고칠 수 있게)
            android.app.AlertDialog.Builder(this, dialogTheme()).setTitle("화자별 텍스트를 읽지 못했어요")
                .setMessage("받은 글 앞부분이에요. [복사]해서 Claude 채팅에 보내 주면 이 모양도 읽게 고칠게요.\n\n" + text.take(700))
                .setPositiveButton("복사") { _, _ -> (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("import", text.take(3000))); toast("복사했어요") }
                .setNegativeButton("닫기", null).show()
            return
        }
        screen = "import"; currentId = null
        val pane = vbox()
        val head = hbox()
        head.addView(tv("삼성 녹음기에서 가져오기", 16f, C.TEXT, true), lp(0, WRAP, 1f))
        head.addView(chip("공유받은 텍스트", "acc"))
        pane.addView(head)
        val form = vbox()
        pane.addView(ScrollView(this).apply { addView(form) }, lp(MATCH, 0, 1f).apply { topMargin = dp(8) })
        fun row(k: String, v: View) = form.addView(kv(k, v), lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        row("받은 내용", tv("화자 ${p.speakers}명 · 발언 ${p.utts.size}개 · 약 ${p.durationMs / 60000}분 · ${text.length}자", 14f))
        val evSp = Spinner(themed()).apply { background = box(C.PANEL, 8, 1) }
        val matchNote = tv("", 12f, C.WARN)
        row("맞는 일정", vbox().apply { addView(evSp, lp(MATCH, dp(48))); addView(matchNote) })
        val nameIn = input("회의 이름", value = p.title.replace(' ', '_'))
        row("회의 이름", nameIn)
        val sp = scopeSpinner(guessScope(p.title + " " + p.utts.take(30).joinToString(" ") { it.text }))
        row("프로젝트", sp)
        val roundIn = input("예: 기술협상 6차", value = Regex("[가-힣A-Za-z]+\\s*\\d+\\s*차").find(p.title)?.value.orEmpty())
        row("차수", roundIn)
        val peopleIn = input("참석자 (한 줄에 한 명)", multi = true)
        row("참석자", peopleIn)
        val placeIn = input("회의장소", value = "")
        row("장소", placeIn)
        form.addView(tv("미리 보기", 12f, C.SUB, true).apply { setPadding(0, dp(6), 0, dp(4)) })
        form.addView(tv(p.utts.take(6).joinToString("\n") { "화자 ${it.spk + 1} ${msLabel(it.ms)}  ${it.text.take(80)}" }, 12f, C.SUB).apply { background = box(C.SUNK, 10); setPadding(dp(12), dp(10), dp(12), dp(10)) })
        // 일정: 어제·오늘 일정 중 받은 시점과 가까운 것을 자동 선택
        var events: List<CalendarRepo.Event> = emptyList()
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) thread {
            val ev = try { CalendarRepo.day(this, -1) + CalendarRepo.day(this, 0) } catch (_: Exception) { emptyList() }
            ui.post {
                events = ev.filter { !it.allDay }
                val labels = listOf("(일정 없음)") + events.map { "${SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date(it.begin))} ${it.title}" }
                evSp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
                // 녹음 시각을 모르므로 확실할 때만 고른다: '지금 - 녹음 길이'가 일정 시작과 20분 안, 길이도 일정과 비슷할 때
                val now = System.currentTimeMillis(); val guessStart = now - p.durationMs
                val best = events.indices.filter { val e = events[it]
                    kotlin.math.abs(e.begin - guessStart) <= 20 * 60_000L && kotlin.math.abs((e.end - e.begin) - p.durationMs) <= 30 * 60_000L
                }.minByOrNull { kotlin.math.abs(events[it].begin - guessStart) }
                if (best != null) { evSp.setSelection(best + 1); matchNote.text = "녹음 길이와 시각이 맞는 일정을 골랐어요. 다르면 바꿔 주세요." }
                else matchNote.text = "맞는 일정을 확실히 못 찾아 비워 뒀어요. 맞는 일정을 고르면 정보가 채워져요."
            }
        }
        evSp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(a: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val ev = events.getOrNull(pos - 1) ?: return
                val lab = Memo.parse(ev.memo)
                nameIn.setText((lab.name ?: ev.title).trim().replace(' ', '_'))
                setSpinner(sp, lab.project?.let { pr -> (index?.scopes() ?: emptyList()).firstOrNull { it.endsWith("/$pr") } ?: guessScope(pr) } ?: guessScope(ev.title + " " + ev.memo))
                Regex("[가-힣A-Za-z]+\\s*\\d+\\s*차").find(ev.title + " " + ev.memo)?.let { roundIn.setText(it.value) }
                peopleIn.setText(((lab.people ?: emptyList()) + ev.attendees).distinct().joinToString("\n"))
                placeIn.setText(ev.location)
            }
            override fun onNothingSelected(a: android.widget.AdapterView<*>?) {}
        }
        pane.addView(btn("화자 매핑 추천 받기 — 이전 회의록 3건과 대조", primary = true) {
            val ev = events.getOrNull(evSp.selectedItemPosition - 1)
            val start = ev?.begin ?: (System.currentTimeMillis() - p.durationMs)
            val m = Meeting(start).apply {
                name = nameIn.text.toString().trim().ifEmpty { "가져온 회의" }; scope = spinnerScope(sp); round = roundIn.text.toString().trim()
                participants = peopleIn.text.toString().trim(); place = placeIn.text.toString().trim(); source = "samsung"
                end = start + p.durationMs
                agenda = ArrayList(ev?.let { Memo.parse(it.memo).agenda } ?: emptyList())
                utts = ArrayList(p.utts); lines = ArrayList(p.utts.map { Line(it.ms, it.text, false) })
                Import.lastNames.forEach { (k, v) -> names[k] = v }
            }
            MeetingStore.save(this, m)
            Processor.map(this, m)
            showHome(m.id, 0)
        }, lp(MATCH, dp(52)).apply { topMargin = dp(10) })
        setContentView(split(pane))
    }

    // ----- 추천 자료 탭 -----
    private fun refsTab(m: Meeting, body: LinearLayout) {
        body.addView(tv("회의 중 추천됐던 자료 — 연 자료는 회의록 '근거 자료'에 들어가요", 12f, C.SUB))
        val list = vbox()
        body.addView(ScrollView(this).apply { addView(list) }, lp(MATCH, 0, 1f).apply { topMargin = dp(8) })
        if (m.refs.isEmpty()) list.addView(tv("추천된 자료가 없어요.", 13f, C.DIM))
        m.refs.forEach { r ->
            val row = hbox().apply { background = rowBg(); setPadding(dp(12), dp(9), dp(12), dp(9)) }
            row.addView(tv(when (r.kind) { "drive" -> "📄"; "web" -> "🔍"; else -> "📝" }, 15f), lp(WRAP, WRAP).apply { rightMargin = dp(8) })
            val col = vbox()
            col.addView(tv(r.title, 14f, C.TEXT, r.opened).apply { maxLines = 2 })
            col.addView(tv(r.sub, 12f, C.SUB).apply { maxLines = 1 })
            row.addView(col, lp(0, WRAP, 1f))
            if (r.opened) row.addView(chip("열어 봄", "acc"))
            if (r.link.isNotEmpty()) row.setOnClickListener { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.link))) } catch (_: Exception) {} }
            list.addView(row, lp(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
    }

    // ---------- 새 회의: 캘린더 일정 고르기 ----------

    private fun calendarPane(): View {
        val pane = vbox()
        val head = hbox()
        head.addView(tv("새 회의 — 캘린더에서 고르기", 16f, C.TEXT, true), lp(0, WRAP, 1f))
        head.addView(tabs(listOf("오늘", "내일"), dayOffset) { dayOffset = it; showCalendar() })
        pane.addView(head)
        val day = Date(System.currentTimeMillis() + dayOffset * 86400000L)
        val sub = tv("${dayFmt.format(day)} · 일정을 고르면 메모에서 회의 이름·프로젝트·안건·참석자를 채워요", 12f, C.SUB).apply { setPadding(0, dp(6), 0, dp(8)) }
        pane.addView(sub)
        val list = vbox()
        pane.addView(ScrollView(this).apply { addView(list) }, lp(MATCH, 0, 1f))
        pane.addView(btn("＋ 일정 없이 신규 회의 — 바로 시작 (정보는 끝날 때 입력)") { startNewMeeting() }, lp(MATCH, dp(52)).apply { topMargin = dp(10) })
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            list.addView(tv("캘린더 일정을 보려면 권한이 필요해요.", 14f, C.SUB))
            list.addView(btn("캘린더 권한 허용") { requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), 2) }, lp(WRAP, dp(44)).apply { topMargin = dp(8) })
        } else {
            list.addView(tv("일정 불러오는 중…", 13f, C.DIM))
            val off = dayOffset
            thread {
                val events = try { CalendarRepo.day(this, off) } catch (e: Exception) { null }
                ui.post {
                    if (off == 0 && events != null) todayEvents = events
                    list.removeAllViews()
                    if (events == null) { list.addView(tv("일정을 읽지 못했어요", 13f, C.WARN)); return@post }
                    if (events.isEmpty()) list.addView(tv("일정이 없어요. 아래 [일정 없이 신규 회의]로 시작하세요.", 14f, C.DIM))
                    events.forEach { ev -> list.addView(eventRow(ev), lp(MATCH, WRAP).apply { bottomMargin = dp(6) }) }
                }
            }
        }
        return pane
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
        left.addView(tv("‹ 일정", 14f, C.ACCTX).apply { setPadding(0, 0, 0, dp(10)); setOnClickListener { showHome(null, 0) } })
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
        // 메모 머리말(회의명:·프로젝트:·안건:·참석:)은 그대로 쓰고, 없는 칸만 Claude 추정으로 채운다
        val labeled = Memo.parse(ev.memo)
        fun applyLabels(): Int {
            var n = 0
            labeled.name?.let { nameIn.setText(it.replace(' ', '_')); n++ }
            labeled.project?.let { p -> setSpinner(sp, (index?.scopes() ?: emptyList()).firstOrNull { it == p || it.endsWith("/$p") } ?: guessScope(p).ifEmpty { p }); n++ }
            labeled.agenda?.let { if (it.isNotEmpty()) { agendaIn.setText(it.joinToString("\n")); n++ } }
            labeled.people?.let { if (it.isNotEmpty()) { peopleIn.setText((it + ev.attendees.filter { a -> it.none { p -> p.contains(a) } }).joinToString("\n")); n++ } }
            return n
        }
        fun apply(o: JSONObject, note: String) {
            o.optString("name").takeIf { it.isNotBlank() }?.let { nameIn.setText(it) }
            setSpinner(sp, o.optString("scope"))
            o.optJSONArray("agenda")?.let { a -> if (a.length() > 0) agendaIn.setText((0 until a.length()).joinToString("\n") { a.optString(it) }) }
            o.optJSONArray("people")?.let { a -> if (a.length() > 0) peopleIn.setText((0 until a.length()).joinToString("\n") { a.optString(it) }) }
            val n = applyLabels()
            status.text = if (n > 0) "메모 머리말 ${n}칸은 그대로, 나머지는 메모에서 추정해 채웠어요." else note
        }
        val cached = Prefs.get(this, cacheKey)
        val key = Hubit.aiKey(this)
        when {
            labeled.name != null && labeled.project != null && labeled.agenda != null && labeled.people != null ->
                { applyLabels(); status.text = "메모 머리말에서 모두 채웠어요." }
            cached.isNotEmpty() -> apply(JSONObject(cached), "캘린더 메모에서 채웠어요. 고칠 곳만 고치세요.")
            key.isEmpty() -> { agendaIn.setText(ev.memo.trim()); val n = applyLabels(); status.text = if (n > 0) "메모 머리말 ${n}칸을 채웠어요 (Claude 키가 없어 나머지는 메모 그대로)." else "Claude 키가 없어 메모를 그대로 넣었어요." }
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
                        val o = Claude(key, "fill").fillMeeting(sys, user)
                        Prefs.set(this, cacheKey, o.toString())
                        ui.post { if (screen == "setup") apply(o, "캘린더 메모에서 채웠어요. 고칠 곳만 고치세요.") }
                    } catch (e: Exception) {
                        ui.post { if (screen == "setup") { if (agendaIn.text.isEmpty()) agendaIn.setText(ev.memo.trim()); applyLabels(); status.text = "자동 채우기 실패 — 머리말과 메모를 그대로 넣었어요 (${e.message?.take(60)})" } }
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
        // v3: 왼쪽 회의 목록 + 오른쪽 칸 안에 [일정·메모 | 준비 입력]
        val pane = hbox().apply { gravity = Gravity.TOP }
        pane.addView(left, lp(0, MATCH, 1f).apply { rightMargin = dp(14) })
        pane.addView(right, lp(0, MATCH, 1.4f))
        setContentView(split(pane))
    }

    private fun readyToRecord(): Boolean {
        if (Hubit.aiKey(this).isEmpty()) toast("HUBIT과 연결 전이라 받아 적기만 해요 (HUBIT에서 '녹음 시작'을 누르면 연결돼요)")
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            wantRecord = true; requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return false
        }
        return true
    }

    private fun startNewMeeting() {
        if (!readyToRecord()) return
        isNew = true
        meetingName = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA).format(Date()) + " 회의"; scope = ""; participants = ""; meetingPlace = ""; agenda.clear()
        startMeeting()
    }

    private var setupMode = false
    private var wantRecord = false   // 마이크 권한을 받으면 바로 녹음 시작
    private var resumed = false
    override fun onResume() { super.onResume(); resumed = true }
    override fun onPause() { resumed = false; super.onPause() }

    /** 연결 직후: 하루 안에 끝났는데 아직 못 보낸 녹음이 있으면 보내고 HUBIT 회의록 작성으로, 없으면 HUBIT 으로 돌아간다. */
    private fun sendPendingOrBack() {
        val m = MeetingStore.all(this).filter { it.status != "converting" && Hubit.sentUrl(this, it.id).isEmpty() && System.currentTimeMillis() - it.end < 86400000 && (it.lines.isNotEmpty() || !it.utts.isNullOrEmpty()) }.maxByOrNull { it.end }
        if (m == null) { finish(); return }
        toast("못 보낸 녹음을 HUBIT으로 보내요")
        thread {
            try { val u = Hubit.send(this, m); ui.post { HubitLauncher.open(this, u); finish() } }
            catch (e: Exception) { ui.post { toast("못 보냈어요: ${e.message}"); showHome(m.id, 0) } }
        }
    }

    private fun showSettings() {
        screen = "settings"
        val root = vbox(20).apply { setBackgroundColor(C.BG) }
        val scroll = ScrollView(this).apply { setBackgroundColor(C.BG); addView(root) }
        root.addView(tv("설정", 22f, C.TEXT, true))
        // HUBIT 연결: 연결 키는 HUBIT 에서 '녹음 시작'을 누르면 자동으로 들어온다
        val hb = vbox().apply { background = box(C.PANEL, 14, 1); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        hb.addView(tv("HUBIT 연결", 15f, C.TEXT, true))
        val state = tv(if (Hubit.ready(this)) "확인 중…" else "아직 연결 전이에요. HUBIT 메인에서 '녹음 시작'을 한 번 누르면 자동으로 연결돼요.", 13f, C.SUB).apply { setPadding(0, dp(6), 0, dp(6)) }
        hb.addView(state)
        if (Hubit.ready(this)) thread { val r = try { "연결됨 · " + Hubit.check(this) } catch (e: Exception) { "연결 안 됨 · ${e.message}" }; ui.post { state.text = r } }
        val hr = hbox()
        hr.addView(btn("다시 연결") { val u = Hubit.url(this); if (u.startsWith("https://")) HubitLauncher.open(this, "$u/#/app-link") })
        hr.addView(View(this), lp(dp(8), 1))
        hr.addView(btn("HUBIT 열기") { HubitLauncher.open(this, null) })
        hb.addView(hr)
        hb.addView(tv("회의 중 자료 추천·화자 이름 추천은 HUBIT의 클로드와 HUBIT 문서를 써요. 폰에는 클로드 키·깃허브 토큰이 필요 없어요. AI 비용은 HUBIT에 기록돼요.", 11f, C.DIM).apply { setPadding(0, dp(8), 0, 0) })
        root.addView(hb, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        // 회의 중 자료 추천 색인 (HUBIT 문서)
        val ib = vbox().apply { background = box(C.PANEL, 14, 1); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        ib.addView(tv("회의 중 자료 추천 색인", 15f, C.TEXT, true))
        val idxTv = tv(indexLabel(), 13f, C.SUB).apply { setPadding(0, dp(6), 0, dp(6)) }
        indexStatus = idxTv
        ib.addView(idxTv)
        ib.addView(btn("지금 다시 받기") { toast("HUBIT에서 새 색인을 받아요"); autoIndex(force = true) }, lp(WRAP, WRAP))
        ib.addView(tv("앱을 열 때와 연결될 때 HUBIT에서 자동으로 받아요. 보통은 누를 필요 없어요.", 11f, C.DIM).apply { setPadding(0, dp(6), 0, 0) })
        root.addView(ib, lp(MATCH, WRAP).apply { topMargin = dp(12) })
        // 녹음 끝난 뒤
        root.addView(tv("녹음이 끝나고 화자 나누기가 끝나면", 14f, C.SUB, true), lp(MATCH, WRAP).apply { topMargin = dp(16); bottomMargin = dp(6) })
        val autoModes = listOf("1", "0")
        root.addView(tabs(listOf("HUBIT 회의록 작성으로 바로", "직접 보낼게요"), autoModes.indexOf(Prefs.get(this, Hubit.AUTO_KEY, "1")).coerceAtLeast(0)) {
            Prefs.set(this, Hubit.AUTO_KEY, autoModes[it])
        }, lp(WRAP, WRAP))
        root.addView(tv("화면 밝기", 14f, C.SUB, true), lp(MATCH, WRAP).apply { topMargin = dp(16); bottomMargin = dp(6) })
        val modes = listOf("auto", "dark", "light")
        root.addView(tabs(listOf("폰 설정 따라", "항상 어둡게", "항상 밝게"), modes.indexOf(Prefs.get(this, "theme", "light")).coerceAtLeast(0)) {
            Prefs.set(this, "theme", modes[it]); C.apply(this); applyBars(); showSettings()
        }, lp(WRAP, WRAP))
        // 주소는 앱에 기본으로 들어 있다. 바꿀 때만 (고급)
        root.addView(tv("고급 — HUBIT 주소", 14f, C.SUB, true), lp(MATCH, WRAP).apply { topMargin = dp(20) })
        val hu = input("https://…:8443", value = Hubit.url(this))
        root.addView(hu)
        val row = hbox()
        row.addView(btn("저장", primary = true) {
            val u = hu.text.toString().trim().trimEnd('/')
            if (u.startsWith("https://") && u != Hubit.url(this)) { Prefs.set(this, Hubit.URL_KEY, u); Prefs.set(this, Hubit.TOKEN_KEY, "") }
            toast("저장했습니다")
            if (setupMode && Hubit.url(this).startsWith("https://")) { setupMode = false; HubitLauncher.open(this, null); finish(); return@btn }
            showHome()
        })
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
        pcmFile.delete()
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
        endBtn = btn("■ 녹음 끝내기", danger = true) { confirmEnd() }.apply { textSize = 14f; setPadding(dp(16), 0, dp(16), 0) }
    }

    private fun renderAll() { renderAgenda(); renderCards(); renderDetail(); renderLog(); renderFooter() }

    /** 회의 종료: 확인창으로 한 번 더 묻는다. */
    private fun confirmEnd() {
        android.app.AlertDialog.Builder(this, dialogTheme())
            .setTitle("회의를 끝낼까요?")
            .setMessage(if (Hubit.ready(this)) "녹음을 멈추고 텍스트로 바꿔요. 끝나면 HUBIT 회의록 작성 화면으로 넘어가요." else "받아 적기를 멈춰요.")
            .setNegativeButton("계속하기", null)
            .setPositiveButton("회의 종료") { _, _ -> if (inMeeting) endMeeting() }
            .show()
    }

    private fun layoutMeeting() {
        listOf(agendaPanel.root, logPanel.root, cardsPanel.root, detailPanel.root, recView, levelBar, footer, endBtn, statChips).forEach { it.detach() }
        val w = resources.configuration.screenWidthDp
        val root = vbox(12).apply { setBackgroundColor(C.BG) }
        // 위쪽 막대 카드: REC · 소리 · 회의 이름 · 프로젝트 · 숫자 칩 · 종료
        val top = hbox().apply { background = box(C.PANEL, 24, 1); setPadding(dp(14), 0, dp(10), 0) }
        top.addView(recView)
        top.addView(levelBar, lp(dp(64), dp(8)).apply { leftMargin = dp(10); rightMargin = dp(10) })
        if (w >= 480) top.addView(tv(if (isNew) "신규 회의" else meetingName, 15f, C.TEXT, true).apply { maxLines = 1 }, lp(WRAP, WRAP).apply { rightMargin = dp(8) })
        val badge = if (isNew) chip(if (Hubit.ready(this)) "제목·참석자는 HUBIT에서" else "받아 적기만", "acc") else chip("📁 " + (if (scope.isEmpty()) "전체" else scope.substringAfterLast('/')), "ok")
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
        } else { // 폰(좁은 화면): 지금 받아 적는 말 + 추천 자료 + 선택한 내용
            body = vbox()
            body.addView(logPanel.root, lp(MATCH, 0, 38f).apply { bottomMargin = dp(10) })
            body.addView(cardsPanel.root, lp(MATCH, 0, 30f).apply { bottomMargin = dp(10) })
            body.addView(detailPanel.root, lp(MATCH, 0, 32f))
        }
        root.addView(body, lp(MATCH, 0, 1f).apply { topMargin = dp(12) })
        root.addView(footer, lp(MATCH, WRAP).apply { topMargin = dp(6) })
        if (w < 480) root.addView(endBtn, lp(MATCH, dp(56)).apply { topMargin = dp(8) })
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
        if (Hubit.aiKey(this).isEmpty()) return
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
                val cl = Claude(Hubit.aiKey(this), "live")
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
    private fun msLabel(ms: Long) = Processor.msLabel(ms)

    /** 안드로이드 공유창 (카톡·메일·메모 등). */
    private fun share(text: String, subject: String) {
        if (text.isBlank()) { toast("공유할 내용이 없어요"); return }
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_SUBJECT, subject); putExtra(Intent.EXTRA_TEXT, text)
        }
        try { startActivity(Intent.createChooser(i, "공유하기")) } catch (_: Exception) { toast("공유하지 못했어요") }
    }

    private val pcmFile by lazy { File(cacheDir, "meeting.pcm") }   // 화자 분리용 임시 소리 — 분석 뒤 바로 지움

    /** 회의 종료 → 회의 기록을 저장하고, 바로 화자별 텍스트 전환을 시작한다. */
    private fun endMeeting() {
        webView?.destroy(); webView = null; webLoaded = ""; selectedWeb = null
        recognizer?.stop()
        // 마지막으로 남은 임시 글자도 기록에 넣는다
        val tail = (pending.toString() + lastPartial).trim()
        val endMs = System.currentTimeMillis() - meetingStart
        if (tail.isNotEmpty()) lines.add(Line(endMs, tail, true, takeTimes(tail, endMs)))
        pending.setLength(0); lastPartial = ""
        inMeeting = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val m = Meeting(meetingStart).apply {
            name = meetingName; scope = this@MainActivity.scope; participants = this@MainActivity.participants; place = meetingPlace
            isNew = this@MainActivity.isNew; end = System.currentTimeMillis()
            agenda = ArrayList(this@MainActivity.agenda.map { it.title })
            agendaDone = HashSet(this@MainActivity.agenda.indices.filter { this@MainActivity.agenda[it].state == 2 })
            lines = ArrayList(this@MainActivity.lines)
            cards.forEach { c -> refs.add(Meeting.Ref("card", c.title, c.path, "", c.opened)) }
            driveRecs.forEach { f -> refs.add(Meeting.Ref("drive", f.name, f.folder, f.url, false)) }
            terms.forEach { t -> refs.add(Meeting.Ref("web", t.term, t.query, searchUrl(t.query), false)) }
        }
        MeetingStore.save(this, m)
        if (m.lines.isEmpty()) { m.status = "mapping"; m.note = "받아 적은 내용이 없어요"; MeetingStore.save(this, m); pcmFile.delete() }
        else Processor.convert(this, m, pcmFile)
        // 회의 정보(이름·참석자·안건)는 HUBIT 회의록 작성 화면에서 채운다 → 여기서는 변환 진행만 보여 준다
        if (isNew && !Hubit.ready(this)) showEndNew(m) else showHome(m.id, 0)
    }

    // ---------- 4. 신규 회의 종료: 대화에서 정보 추정 → 확인·수정 ----------
    private fun showEndNew(m: Meeting) {
        screen = "endnew"; currentId = m.id
        val endAt = meetingStart + (lines.lastOrNull()?.ms ?: 0L)
        val mins = ((System.currentTimeMillis() - meetingStart) / 60000).coerceAtLeast(1)
        val left = vbox(0)
        left.addView(chip("신규 회의 · 종료", "warn"), lp(WRAP, WRAP))
        left.addView(tv("이 회의의 정보를 확인해 주세요", 19f, C.TEXT, true).apply { setPadding(0, dp(6), 0, dp(10)) })
        left.addView(tv("${dayFmt.format(Date(meetingStart))} ${hm.format(Date(meetingStart))} ~ ${hm.format(Date(maxOf(endAt, System.currentTimeMillis())))} (${mins}분)", 14f, C.SUB))
        left.addView(tv("받아 적은 문장 ${lines.size}개 · 열어 본 자료 ${cards.count { it.opened }}건", 14f, C.SUB).apply { setPadding(0, dp(4), 0, 0) })
        left.addView(View(this), lp(MATCH, 0, 1f))
        val makeBtn = btn("확인 — 화자별 텍스트 보기", primary = true) {}
        left.addView(makeBtn, lp(MATCH, dp(56)))
        val rawBtn = btn("입력 없이 HUBIT으로 바로 보내기") {}
        left.addView(rawBtn, lp(MATCH, dp(48)).apply { topMargin = dp(8) })
        left.addView(btn("원문 공유") { share(Processor.transcriptText(m), "실시간 기록 (${fmt.format(Date(meetingStart))})") }, lp(MATCH, dp(48)).apply { topMargin = dp(8) })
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

        val key = Hubit.aiKey(this)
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
                    val o = Claude(key, "fill").fillMeeting(sys, "실시간 기록:\n$text")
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
            m.name = nameIn.text.toString().trim().ifEmpty { "신규회의" }; meetingName = m.name
            m.scope = spinnerScope(sp); scope = m.scope
            m.participants = peopleIn.text.toString().trim()
            m.agenda = ArrayList(agendaIn.text.toString().lines().map { it.trim().trimStart('-', '•', '·', ' ') }.filter { it.isNotEmpty() })
            m.agendaDone = HashSet(m.agenda.indices.toList())
            MeetingStore.save(this, m)
        }
        makeBtn.setOnClickListener { takeForm(); showHome(m.id, 0) }
        rawBtn.setOnClickListener {
            if (lines.isEmpty()) { toast("받아 적은 내용이 없어요"); return@setOnClickListener }
            takeForm(); rawBtn.isEnabled = false; saveStatus.text = "HUBIT으로 보내는 중…"
            thread {
                try { val u = Hubit.send(this, m); ui.post { saveStatus.text = "보냈어요"; HubitLauncher.open(this, u) } }
                catch (e: Exception) { ui.post { saveStatus.text = "못 보냈어요: ${e.message}"; rawBtn.isEnabled = true } }
            }
        }
        setContentView(twoColumns(left, right))
    }


    override fun onDestroy() {
        recognizer?.stop()
        super.onDestroy()
    }
}
