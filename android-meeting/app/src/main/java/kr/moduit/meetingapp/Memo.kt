package kr.moduit.meetingapp

/**
 * 캘린더 메모의 머리말 줄을 먼저 그대로 읽는다 (Claude 추정보다 우선).
 *   회의명: EAMS_기술협상2차      (또는 회의 이름:, 회의:)
 *   프로젝트: EAMS               (또는 범위:)
 *   안건: 인터페이스 대상 확정      ← 같은 줄에 쓰거나, 다음 줄부터 '- 항목' 으로
 *   - 성능 테스트 범위
 *   참석: 홍길동 과장(고객사), 김철수 과장   (또는 참석자:) — 쉼표·줄바꿈으로 구분
 */
object Memo {
    data class Parsed(val name: String?, val project: String?, val agenda: List<String>?, val people: List<String>?)

    private val HEAD = Regex("^\\s*(회의\\s*이름|회의명|회의|프로젝트|범위|안건|참석자|참석)\\s*[:：]\\s*(.*)$")

    fun parse(memo: String): Parsed {
        var name: String? = null; var project: String? = null
        var agenda: ArrayList<String>? = null; var people: ArrayList<String>? = null
        var cur: ArrayList<String>? = null
        for (raw in memo.replace("<br>", "\n").replace(Regex("<[^>]+>"), "").lines()) {
            val m = HEAD.find(raw)
            if (m != null) {
                val key = m.groupValues[1].replace(" ", ""); val v = m.groupValues[2].trim()
                cur = null
                when (key) {
                    "회의이름", "회의명", "회의" -> if (v.isNotEmpty()) name = v
                    "프로젝트", "범위" -> if (v.isNotEmpty()) project = v
                    "안건" -> { agenda = ArrayList(); if (v.isNotEmpty()) agenda!!.addAll(split(v)); cur = agenda }
                    "참석자", "참석" -> { people = ArrayList(); if (v.isNotEmpty()) people!!.addAll(split(v)); cur = people }
                }
                continue
            }
            val line = raw.trim()
            if (line.isEmpty()) { cur = null; continue }
            // 머리말 아래 '- 항목', '1. 항목', '• 항목' 줄은 앞 머리말에 붙인다
            val item = Regex("^(?:[-•·*]|\\d+[.)])\\s*(.+)$").find(line)?.groupValues?.get(1)
            if (cur != null && item != null) cur.addAll(split(item)) else if (cur != null && cur === people) cur.addAll(split(line)) else cur = null
        }
        return Parsed(name, project, agenda?.filter { it.isNotBlank() }, people?.filter { it.isNotBlank() })
    }

    private fun split(s: String) = s.split(Regex("[,，、/]|\\s{2,}")).map { it.trim().trimStart('-', '•', '·', ' ') }.filter { it.isNotEmpty() }
}
