package kr.moduit.meetingapp

/**
 * 삼성 녹음기 '텍스트 변환' 공유 글 읽기.
 * 보통 모양:  "화자 1 00:12" (또는 "화자 1 (00:00:12)", "참석자 1  0:12", "Speaker 1 00:12") 다음 줄부터 발언.
 * 한 줄에 "화자 1: 발언" 으로 오는 경우도 읽는다.
 */
object Import {
    data class Parsed(val utts: List<Speakers.Utt>, val speakers: Int, val durationMs: Long, val title: String)

    private val HEAD = Regex("^\\s*(?:화자|참석자|Speaker|speaker|발화자)\\s*(\\d+)\\s*[(\\[]?\\s*((?:\\d{1,2}:)?\\d{1,2}:\\d{2})?\\s*[)\\]]?\\s*$")
    private val INLINE = Regex("^\\s*(?:화자|참석자|Speaker|speaker|발화자)\\s*(\\d+)\\s*[(\\[]?\\s*((?:\\d{1,2}:)?\\d{1,2}:\\d{2})?\\s*[)\\]]?\\s*[:：]\\s*(.+)$")

    private fun ms(t: String?): Long? {
        if (t.isNullOrBlank()) return null
        val p = t.split(":").map { it.toLongOrNull() ?: 0 }
        return when (p.size) { 3 -> (p[0] * 3600 + p[1] * 60 + p[2]) * 1000; 2 -> (p[0] * 60 + p[1]) * 1000; else -> null }
    }

    fun parse(text: String): Parsed? {
        val out = ArrayList<Speakers.Utt>()
        var spk = -1; var at = 0L; val buf = StringBuilder(); var title = ""
        fun flush() { if (spk >= 0 && buf.isNotBlank()) out.add(Speakers.Utt(at, spk, buf.toString().trim().replace(Regex("\\s+"), " "))); buf.setLength(0) }
        for (raw in text.lines()) {
            val h = HEAD.find(raw)
            if (h != null) { flush(); spk = h.groupValues[1].toInt() - 1; at = ms(h.groupValues[2]) ?: at; continue }
            val il = INLINE.find(raw)
            if (il != null) { flush(); spk = il.groupValues[1].toInt() - 1; at = ms(il.groupValues[2]) ?: at; buf.append(il.groupValues[3]); continue }
            if (spk < 0) { if (title.isEmpty() && raw.isNotBlank()) title = raw.trim(); continue }
            if (raw.isNotBlank()) buf.append(' ').append(raw.trim())
        }
        flush()
        if (out.size < 2) return null
        // 같은 화자 연속 발언 합치기
        val merged = ArrayList<Speakers.Utt>()
        for (x in out) if (merged.isNotEmpty() && merged.last().spk == x.spk) { val l = merged.removeAt(merged.size - 1); merged.add(Speakers.Utt(l.ms, l.spk, l.text + " " + x.text)) } else merged.add(x)
        return Parsed(merged, out.map { it.spk }.distinct().size, out.maxOf { it.ms } + 30_000, title)
    }
}
