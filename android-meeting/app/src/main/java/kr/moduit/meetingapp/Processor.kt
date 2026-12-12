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
    /** 같은 프로젝트 최근 회의록 3건 본문 (볼트 색인에서 — MainActivity 가 채워 줌) */
    var priorMinutes: ((Meeting) -> String)? = null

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
                m.utts = ArrayList(merge(Speakers.assign(m.lines, segs)))
                m.progress = 82; changed(c, m)
                // HUBIT 과 연결돼 있으면 화자 이름 추천은 HUBIT 회의록 작성 화면이 한다 → 바로 보낸다
                if (Hubit.ready(c)) { m.status = "mapping"; m.progress = 100; m.stage = ""; changed(c, m) } else mapNow(c, m)
                Hubit.autoSend(c, m)
                MinutesService.finish(c, "화자별 텍스트 완성", "${m.name} — 화자 매핑을 확인하고 회의록 초안을 만드세요", m.id, 0)
            } catch (e: Throwable) {
                pcm.delete()
                m.status = "mapping"; m.progress = 100; m.stage = ""
                m.note = "화자 구분 실패: ${e.message?.take(300)} — 받아 적은 그대로 보여 드려요"
                changed(c, m)
                Hubit.autoSend(c, m)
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

    /** 삼성 녹음기에서 가져온 회의: 바로 화자 매핑 추천. */
    fun map(ctx: Context, m: Meeting) {
        val c = ctx.applicationContext
        synchronized(running) { running.add(m.id) }
        m.status = "converting"; m.progress = 85; changed(c, m)
        MinutesService.start(c, "${m.name} — 화자 매핑 추천 중")
        thread {
            try { mapNow(c, m); Hubit.autoSend(c, m); MinutesService.finish(c, "화자 매핑 추천 완료", "${m.name} — 확인하고 회의록 초안을 만드세요", m.id, 0) }
            catch (e: Throwable) { m.status = "mapping"; m.note = "매핑 추천 실패: ${e.message?.take(200)}"; changed(c, m); MinutesService.finish(c, "화자 매핑 실패", m.name, m.id, 0) }
            finally { synchronized(running) { running.remove(m.id) } }
        }
    }

    /**
     * 화자 매핑 추천: 이번 대화 맥락 + 같은 프로젝트 최근 회의록 3건을 대조해 "화자 N → 소속 : 이름 직급".
     * 확실하지 않은 것은 추측하지 않고 질문으로 남긴다.
     */
    private fun mapNow(c: Context, m: Meeting) {
        m.stage = "이전 회의록과 대조해 화자 추천 중"; m.progress = 88; changed(c, m)
        val key = Hubit.aiKey(c)
        val u = m.utts
        if (key.isEmpty() || u == null || u.isEmpty()) { m.status = "mapping"; m.progress = 100; m.stage = ""; changed(c, m); return }
        val all = u.mapIndexed { i, x -> "[$i] S${x.spk + 1} ${msLabel(x.ms)}: ${x.text}" }
        val body = if (all.sumOf { it.length } > 60000) all.take(250) + listOf("…(중략)…") + all.takeLast(250) else all
        val prior = priorMinutes?.invoke(m).orEmpty()
        val sys = """
너는 라이언(유인우, 수행사 KSA의 PM·기획PL)의 회의록 보조다. 화자 번호(S1, S2 …)로만 나뉜 회의 기록을 받아, 각 화자가 누구인지 추천한다.
- 근거: 이번 대화의 맥락(호칭·자기소개·역할·누가 질문하고 누가 답하는지), 참석자 목록, 같은 프로젝트의 이전 회의록(사람마다 맡은 역할·주제·말투).
- 표기: '소속 : 이름 직급' (예: 'EAMS 현업 : 최영민 차장', '수행사 : 유인우 부장'). 이름을 모르면 팀 이름만(예: 'AS보안팀').
- conf: 확실(호칭·자기소개 등 분명한 근거) / 높음(역할·주제가 이전 회의록과 일치) / 확인 필요.
- 확실하지 않으면 추측하지 말고 questions 로 라이언에게 묻는다. 화자 전체가 불분명하면 spk 에 그 번호, 특정 발언의 화자가 이상하면 spk=0 과 발언 번호 i.
- 이 회의에서 'PL'은 현업 PM을 뜻한다. '이해'는 EA(EAMS)를 잘못 받아 적은 것이다.
""".trimIndent()
        val user = "회의: ${m.name} ${m.round}\n참석자(준비 때 입력):\n${m.participants.ifBlank { "(미입력)" }}\n\n" +
            "같은 프로젝트 최근 회의록:\n${prior.ifBlank { "(없음)" }}\n\n화자 번호로 나뉜 이번 대화:\n" + body.joinToString("\n")
        val res = Claude(key, "map", m.id).mapSpeakers(sys, user)
        m.mapping.clear(); m.questions.clear()
        res.optJSONArray("mapping")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
            val id = o.optInt("id") - 1; val who = o.optString("who"); val conf = o.optString("conf")
            m.mapping.add(Meeting.SpkMap(id, who, o.optString("why"), conf))
            if (who.isNotBlank() && conf != "확인 필요") m.names[id] = who } }
        res.optJSONArray("questions")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
            val ops = o.optJSONArray("options"); val sp = o.optInt("spk", 0)
            m.questions.add(Meeting.Question(if (sp > 0) -sp else o.optInt("i"), o.optString("ask"), (0 until (ops?.length() ?: 0)).map { ops!!.optString(it) })) } }
        m.status = "mapping"; m.progress = 100; m.stage = ""
        changed(c, m)
    }

    // ---------- ② 주제별 회의록 정리 (EAMS 회의록 양식) ----------
    fun dialogue(m: Meeting): String {
        val u = m.utts
        return if (u != null) u.joinToString("\n") { "[${msLabel(it.ms)}] ${m.label(it.spk)}: ${it.text}" }
        else m.lines.joinToString("\n") { "[${msLabel(it.ms)}] ${it.text}" }
    }

    fun write(ctx: Context, m: Meeting) {
        val c = ctx.applicationContext
        val key = Hubit.aiKey(c)
        if (key.isEmpty()) { m.minutes = transcriptMd(m); m.status = "draft"; m.note = "Claude 키가 없어 실시간 기록만 넣었어요"; changed(c, m); return }
        synchronized(running) { running.add(m.id) }
        m.status = "writing"; m.progress = 0; m.stage = "EAMS 회의록 규칙으로 초안 쓰는 중"; m.minutes = ""
        changed(c, m)
        MinutesService.start(c, "${m.name} — 회의록 정리 중")
        val dlg = dialogue(m)
        val expected = (dlg.length * 0.55).toInt().coerceIn(2500, 14000)
        thread {
            try {
                var lastSave = 0L
                val md = Claude(key, "minutes", m.id).minutesStream(minutesSystem(m), minutesUser(m, dlg)) { txt ->
                    m.minutes = txt
                    m.progress = (txt.length * 95 / expected).coerceAtMost(95)
                    val now = System.currentTimeMillis()
                    changed(c, m, save = now - lastSave > 3000).also { if (now - lastSave > 3000) lastSave = now }
                }
                m.minutes = md; m.status = "draft"; m.progress = 100; m.stage = ""
                changed(c, m)
                MinutesService.finish(c, "회의록 초안 완성", "${m.name} — 눌러서 확인하고 다듬으세요", m.id, 1)
            } catch (e: Exception) {
                m.status = "mapping"; m.progress = 0; m.stage = ""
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

    /** 라이언의 EAMS 회의록 작성 규칙 (2026-12-05 라이언 지정). 채팅 다듬기에서도 같이 쓴다. */
    val RULES = """
[머리 부분]
- 제목: '# EAMS {차수} 회의록 — 핵심 주제' (예: # EAMS 기술협상 6차 회의록 — 정보보호 자산 수집·성능 테스트)
- 회의일시는 30분 단위로 적는다. 예: 2026-12-02(수) 10:00~11:30
- 회의장소는 실제 장소. 예: IBK기업은행 IFT 8층(을지로). 모르면 '미기재'.
- 참석자는 소속별로 묶는다. 'EAMS 현업 : 부서 이름 직급 / 수행사 : 회사 이름 직급(역할)'. 외부 참석자(정보보호그룹, 아이티메시지 등)는 줄을 따로 만든다.
[본문]
- 안건마다 회의록ID 'M-EMS-{차수 두 자리}{안건 번호 두 자리}' (예: 6차 1번 안건 → M-EMS-0601)를 앞에 붙인다.
- 안건 제목은 질문형. 예: 'M-EMS-0601 정보보호 자산은 어떤 방식으로 수집합니까?'
- 발화자는 [EAMS 현업 : 최영민 차장]처럼 소속·이름·직급. 이름을 모르면 [AS보안팀]처럼 팀 이름만.
- 누가 한 말인지 확실하지 않으면 추측하지 않고 [화자 확인 필요]로 적는다(라이언에게 물을 것).
- 질문과 답변은 공손한 완결 문장으로 다듬고, 잡담은 뺀다. 분량은 녹취 전체보다 20~30% 줄인다.
- 각 안건의 마지막 발언이 결론이다. 결론 문장은 **굵게**.
- 약어와 코드값은 한국어 뜻을 같이 쓴다. 예: ISMS(정보보호 관리체계)
- 이 회의에서 'PL'은 현업 PM을 뜻한다. 녹취의 '이해'는 EA(EAMS)를 잘못 받아 적은 것이다.
- 음성인식 오인식(결제→결재, 이엠에스/EMS→EAMS, 포스트→호스트, 대본→DevOn, 플래타→Fleta, 타듬→TADDM 등)은 문맥으로 바로잡는다.
- 기록에 없는 결정·담당자·수치·일정은 만들지 않는다.
[첨부 (후속 조치)]
- '## 첨부 — 현업 후속 조치' 와 '## 첨부 — 수행사 후속 조치' 두 묶음, 번호 목록, 명사형으로 끝낸다.
- 은행이 할 일은 '필요', 수행사가 할 일은 '예정', 정해진 일은 '확정'으로 끝낸다. 은행에서 받아야 하는 자료는 '수령 필요'.
- '고객사'라는 말은 쓰지 않는다. 솔루션사가 맡는 일은 끝에 '(솔루션사)'.
- 결론에 적힌 담당자와 첨부의 담당자가 서로 맞아야 한다.
""".trimIndent()

    private fun minutesSystem(m: Meeting): String = """
너는 라이언(유인우, 수행사 KSA의 PM·기획PL)의 회의록 작성 보조다. 화자가 정리된 회의 기록으로 라이언의 규칙 그대로 회의록 초안을 마크다운으로 쓴다.
주제(안건)별로 묶어 정리하고, 같은 주제가 여러 번 나오면 한 안건 아래로 모은다.

$RULES

[형식]
---
type: 회의록
project: EAMS
date: YYYY-MM-DD
round: ${m.round.ifBlank { "(차수)" }}
attendees: [이름, …]
source: 회의 비서 앱(${if (m.source == "samsung") "삼성 녹음기 텍스트" else "앱 녹음"}, 화자 확인)
tags: [EAMS, 회의록, 핵심 주제어 …]
---

# EAMS {차수} 회의록 — 핵심 주제

> **회의일시** …
> **회의장소** …
> **참석자** EAMS 현업 : … / 수행사 : …
> (외부 참석자 줄)

## M-EMS-0601 질문형 안건 제목?
- [소속 : 이름 직급] 발언(공손한 완결 문장)
- **[소속 : 이름 직급] 결론 발언**

## 첨부 — 현업 후속 조치
1. … 필요

## 첨부 — 수행사 후속 조치
1. … 예정

- 마크다운 본문만 출력한다. 앞뒤 설명을 붙이지 않는다.
""".trimIndent()

    private fun minutesUser(m: Meeting, dlg: String): String {
        val agendaState = m.agenda.mapIndexed { i, a -> "${i + 1}. $a${if (i in m.agendaDone) " (완료)" else ""}" }.joinToString("\n")
        val opened = m.refs.filter { it.opened && it.kind == "card" }.joinToString("\n") { "- ${it.title} — ${it.sub}" }.ifEmpty { "(없음)" }
        return "회의 이름: ${m.name}\n차수: ${m.round.ifBlank { "(미입력 — 회의록ID는 M-EMS-00NN)" }}\n일시: ${dayKo.format(Date(m.start))} ${hm.format(Date(m.start))}~${hm.format(Date(m.end))}\n" +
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
