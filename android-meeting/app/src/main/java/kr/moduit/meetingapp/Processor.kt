package kr.moduit.meetingapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 회의가 끝난 뒤 처리: ① 화자별 텍스트 전환(기기 안 목소리 분리 + Claude 이름 붙이기) ② 주제별 회의록 정리.
 * 화면과 떨어져 돌고, 진행 상황은 회의 기록(Meeting)에 적고 listener 로 알린다. 끝나면 푸시.
 */
object Processor {
    /** (회의 id, 단계가 바뀌었나) */
    var listener: ((Long, Boolean) -> Unit)? = null
    private val lastStatus = HashMap<Long, String>()
    private val ui = Handler(Looper.getMainLooper())
    private val running = HashSet<Long>()

    private fun changed(c: Context, m: Meeting, save: Boolean = true) {
        if (save) MeetingStore.save(c, m)
        val big = synchronized(lastStatus) { (lastStatus.put(m.id, m.status) != m.status) }
        ui.post { listener?.invoke(m.id, big) }
    }

    fun isRunning(id: Long) = synchronized(running) { id in running }

    fun msLabel(ms: Long): String { val s = ms / 1000; return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) }

    // ---------- ① 화자별 텍스트 전환 ----------
    fun convert(ctx: Context, m: Meeting, pcm: File) {
        val c = ctx.applicationContext
        synchronized(running) { running.add(m.id) }
        m.status = "converting"; m.progress = 0; m.stage = "목소리로 화자 나누는 중"; m.note = ""
        changed(c, m)
        MinutesService.start(c, "${m.name} — 화자별 텍스트로 바꾸는 중")
        thread {
            try {
                if (m.lines.isEmpty() || !pcm.exists()) throw IllegalStateException("받아 적은 내용이나 소리가 없어요")
                var lastPct = -1
                val segs = Speakers.diarize(c, pcm) { p ->
                    val pct = (p * 0.8).toInt()          // 목소리 분리 0~80%
                    if (pct != lastPct) { lastPct = pct; m.progress = pct; changed(c, m, save = false) }
                }
                pcm.delete()
                if (segs.isEmpty()) throw IllegalStateException("나눌 목소리 구간이 없어요")
                val u = Speakers.assign(m.lines, segs).toMutableList()
                m.progress = 82; m.stage = "대화 맥락으로 화자 이름 붙이는 중"; changed(c, m)
                nameSpeakers(c, m, u)
                m.utts = ArrayList(merge(u))
                m.status = "speakers"; m.progress = 100; m.stage = ""
                changed(c, m)
                MinutesService.finish(c, "화자별 텍스트 완성", "${m.name} — 화자를 확인하고 [회의록 작성]을 누르세요", m.id, 0)
            } catch (e: Throwable) {
                pcm.delete()
                m.status = "speakers"; m.progress = 100; m.stage = ""
                m.note = "화자 구분 실패: ${e.message?.take(300)} — 받아 적은 그대로 보여 드려요"
                changed(c, m)
                MinutesService.finish(c, "텍스트 전환 끝 (화자 구분 실패)", "${m.name} — 받아 적은 그대로 회의록을 만들 수 있어요", m.id, 0)
            } finally { synchronized(running) { running.remove(m.id) } }
        }
    }

    private fun merge(u: List<Speakers.Utt>): List<Speakers.Utt> {
        val out = ArrayList<Speakers.Utt>()
        for (x in u) if (out.isNotEmpty() && out.last().spk == x.spk) {
            val l = out.removeAt(out.size - 1); out.add(Speakers.Utt(l.ms, l.spk, l.text + " " + x.text))
        } else out.add(x)
        return out
    }

    private fun nameSpeakers(c: Context, m: Meeting, u: MutableList<Speakers.Utt>) {
        val key = Prefs.get(c, Prefs.CLAUDE_KEY)
        if (key.isEmpty() || u.size < 2) return
        val all = u.mapIndexed { i, x -> "[$i] S${x.spk + 1}: ${x.text}" }
        val body = if (all.sumOf { it.length } > 60000) all.take(250) + listOf("…(중략)…") + all.takeLast(250) else all
        val sys = """
너는 라이언(유인우, 수행사 KSA의 PM·기획PL)의 회의록 보조다. 회의 녹음을 목소리로 화자를 나눈 결과(S1, S2 …)와 음성인식 글자를 받는다.
- 목소리 구분은 대체로 맞지만, 짧은 맞장구·말 겹침·화자 바뀌는 경계에서 틀린다.
- names: 참석자 목록·호칭(예: "김팀장님")·자기소개·역할에 맞는 발언으로 확신할 때만 '이름 직함'을 붙인다. 모르면 빈 문자열.
- 같은 사람이 두 번호로 나뉜 것이 분명하면 same_as 로 묶는다.
- fixes: 질문과 답이 같은 화자로 붙는 등 맥락상 분명히 틀린 문장만 고친다. 애매하면 고치지 않는다.
""".trimIndent()
        val user = "회의: ${m.name}\n참석자:\n${m.participants.ifBlank { "(미입력)" }}\n\n화자 나눈 대화:\n" + body.joinToString("\n")
        val res = try { Claude(key).labelSpeakers(sys, user) } catch (e: Exception) {
            val first = e.message?.take(200)
            try { Claude(key).labelSpeakers(sys, user, "claude-haiku-5-5") } catch (e2: Exception) {
                m.note = "화자 이름은 못 붙였어요 ($first / ${e2.message?.take(150)}) — 화자를 눌러 직접 지정해 주세요"; JSONObject()
            }
        }
        val same = HashMap<Int, Int>()
        res.optJSONArray("names")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
            val id = o.optInt("id") - 1; val n = o.optString("name"); if (n.isNotBlank()) m.names[id] = n
            val sa = o.optInt("same_as", 0); if (sa > 0) same[id] = sa - 1 } }
        res.optJSONArray("fixes")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
            u.getOrNull(o.optInt("i", -1))?.spk = o.optInt("id") - 1 } }
        for (x in u) same[x.spk]?.let { x.spk = it }
    }

    // ---------- ② 주제별 회의록 정리 (EAMS 회의록 양식) ----------
    fun dialogue(m: Meeting): String {
        val u = m.utts
        return if (u != null) u.joinToString("\n") { "[${msLabel(it.ms)}] ${m.label(it.spk)}: ${it.text}" }
        else m.lines.joinToString("\n") { "[${msLabel(it.ms)}] ${it.text}" }
    }

    fun write(ctx: Context, m: Meeting) {
        val c = ctx.applicationContext
        val key = Prefs.get(c, Prefs.CLAUDE_KEY)
        if (key.isEmpty()) { m.minutes = transcriptMd(m); m.status = "done"; m.note = "Claude 키가 없어 실시간 기록만 넣었어요"; changed(c, m); return }
        synchronized(running) { running.add(m.id) }
        m.status = "writing"; m.progress = 0; m.stage = "EAMS 회의록 양식으로 주제별 정리 중"; m.minutes = ""
        changed(c, m)
        MinutesService.start(c, "${m.name} — 회의록 정리 중")
        val dlg = dialogue(m)
        val expected = (dlg.length * 0.55).toInt().coerceIn(2500, 14000)
        thread {
            try {
                var lastSave = 0L
                val md = Claude(key).minutesStream(minutesSystem(m), minutesUser(m, dlg)) { txt ->
                    m.minutes = txt
                    m.progress = (txt.length * 95 / expected).coerceAtMost(95)
                    val now = System.currentTimeMillis()
                    changed(c, m, save = now - lastSave > 3000).also { if (now - lastSave > 3000) lastSave = now }
                }
                m.minutes = md; m.status = "done"; m.progress = 100; m.stage = ""
                changed(c, m)
                MinutesService.finish(c, "회의록 완성", "${m.name} — 눌러서 확인·공유하세요", m.id, 1)
            } catch (e: Exception) {
                m.status = "speakers"; m.progress = 0; m.stage = ""
                m.note = "회의록 작성 실패: ${e.message?.take(300)}"
                if (m.minutes.isBlank()) m.minutes = ""
                changed(c, m)
                MinutesService.finish(c, "회의록 작성 실패", "${m.name} — 다시 시도해 주세요", m.id, 1)
            } finally { synchronized(running) { running.remove(m.id) } }
        }
    }

    private val dayKo = SimpleDateFormat("yyyy-MM-dd(E)", Locale.KOREA)
    private val hm = SimpleDateFormat("HH:mm", Locale.KOREA)
    private val ymd = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)

    private fun minutesSystem(m: Meeting): String {
        val hasSpk = m.utts != null
        return """
너는 라이언(유인우, 수행사 KSA의 PM·기획PL)의 회의록 작성 보조다. 회의 비서 앱이 받아 적은 기록으로, 라이언이 EAMS 회의록을 쓰는 방식 그대로 주제별 마크다운 회의록을 쓴다.

원칙:
- 원문에 충실하게. 기록에 없는 결정·담당자·수치·일정은 만들지 않는다(모르면 '미정'). 추정은 하지 않는다.
- 시간 순서가 아니라 주제(안건)별로 묶어 정리한다. 같은 주제가 여러 번 나오면 한 질문 아래로 모은다.
- 음성인식 오인식(결제→결재, 이엠에스/EMS→EAMS, 포스트→호스트, 대본→DevOn, 플래타→Fleta, 타듬→TADDM 등)은 문맥으로 바로잡는다.
- 인사말·여담·잡담은 뺀다.
- ${if (hasSpk) "화자는 목소리로 나누고 라이언이 확인한 것이다. 이름이 '화자3'처럼 남은 화자는 맥락상 분명할 때만 소속·이름을 붙이고, 아니면 [소속 미상]으로 쓴다." else "기록에는 화자 표시가 없다. 참석자 목록과 발언 내용(질문·답·호칭·역할)으로 화자가 분명할 때만 적고, 애매하면 [소속 미상]으로 쓴다."}

형식 (반드시 이 구조):
---
type: 회의록
project: (프로젝트, 예: EAMS)
date: YYYY-MM-DD
attendees: [이름, 이름, …]
source: 회의 비서 앱 실시간 기록(${if (hasSpk) "화자 구분·확인" else "화자 미구분"})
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
    }

    private fun minutesUser(m: Meeting, dlg: String): String {
        val agendaState = m.agenda.mapIndexed { i, a -> "${i + 1}. $a${if (i in m.agendaDone) " (완료)" else ""}" }.joinToString("\n")
        val opened = m.refs.filter { it.opened && it.kind == "card" }.joinToString("\n") { "- ${it.title} — ${it.sub}" }.ifEmpty { "(없음)" }
        return "회의 이름: ${m.name}\n일시: ${dayKo.format(Date(m.start))} ${hm.format(Date(m.start))}~${hm.format(Date(m.end))}\n" +
            "장소: ${m.place.ifBlank { "(미기재)" }}\n회의 범위: ${m.scope.ifEmpty { "전체" }}\n참석자:\n${m.participants.ifBlank { "(미입력)" }}\n\n" +
            "안건:\n${agendaState.ifEmpty { "(없음)" }}\n\n회의 중 열어 본 자료:\n$opened\n\n실시간 기록${if (m.utts != null) "(화자 구분)" else ""}:\n$dlg"
    }

    // ---------- 원문 ----------
    fun transcriptMd(m: Meeting): String {
        val date = ymd.format(Date(m.start))
        val sb = StringBuilder()
        sb.append("---\ntype: 회의기록\ndate: $date\nmeeting: ${m.name}\nscope: ${m.scope.ifEmpty { "전체" }}\n")
        sb.append("source: 회의 비서 앱 실시간 인식(안드로이드 시스템 인텔리전스), ${if (m.utts != null) "화자는 기기에서 목소리로 나눈 뒤 확인" else "화자 미구분"}, 오인식 포함\n---\n\n")
        sb.append("# ${m.name} — 실시간 기록 ($date)\n\n")
        val u = m.utts
        if (u != null) for (x in u) sb.append("[${msLabel(x.ms)}] **${m.label(x.spk)}**: ${x.text}\n\n")
        else for (l in m.lines) sb.append("[${msLabel(l.ms)}]${if (l.filled) " (임시 글자로 보완)" else ""} ${l.text}\n\n")
        return sb.toString()
    }

    fun transcriptText(m: Meeting): String =
        "${m.name} — 실시간 기록 (${ymd.format(Date(m.start))})\n(음성인식 원문${if (m.utts != null) ", 화자 구분" else ", 화자 미구분"}·오인식 포함)\n\n" + dialogue(m)
}
