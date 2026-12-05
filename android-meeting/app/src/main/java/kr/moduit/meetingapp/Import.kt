package kr.moduit.meetingapp

/**
 * 삼성 녹음기 '텍스트 변환' 공유 글 읽기. 여러 모양을 받는다.
 *   "발화자 1 00:12" / "화자 1 (00:00:12)" / "[참석자 1] 0:12" / "00:12 발화자 1" 다음 줄부터 발언
 *   "발화자 1 00:12 발언…" / "화자 1: 발언" 처럼 한 줄에 발언
 *   "발화자 1" 줄과 "00:12" 줄이 따로 오는 경우(워드 문서)
 *   이름을 바꿔 둔 경우 "유인우 00:12" (이름 20자 이내 + 시각)
 */
object Import {
    data class Parsed(val utts: List<Speakers.Utt>, val speakers: Int, val durationMs: Long, val title: String)

    private const val T = "(\\d{1,2}:\\d{2}(?::\\d{2})?)"
    private val LABEL = Regex("^[\\[(]?\\s*(?:화자|발화자|참석자|말하는\\s*사람|Speaker|speaker)\\s*(\\d+)\\s*[\\])]?")
    private val TIME_ONLY = Regex("^[\\[(]?\\s*$T\\s*[\\])]?$")
    private val NAMED = Regex("^([^\\d:\\[\\]()]{1,20}?)\\s+[\\[(]?$T[\\])]?$")
    private val TIME_FIRST = Regex("^[\\[(]?$T[\\])]?\\s+(.{1,20})$")

    private fun ms(t: String?): Long? {
        if (t.isNullOrBlank()) return null
        val p = t.split(":").map { it.toLongOrNull() ?: 0 }
        return when (p.size) { 3 -> (p[0] * 3600 + p[1] * 60 + p[2]) * 1000; 2 -> (p[0] * 60 + p[1]) * 1000; else -> null }
    }

    fun parse(text: String): Parsed? {
        val out = ArrayList<Speakers.Utt>()
        val names = LinkedHashMap<String, Int>()            // 이름으로 온 화자 → 번호
        var spk = -1; var at = 0L; val buf = StringBuilder(); var title = ""
        fun flush() { if (spk >= 0 && buf.isNotBlank()) out.add(Speakers.Utt(at, spk, buf.toString().trim().replace(Regex("\\s+"), " "))); buf.setLength(0) }
        fun named(n: String): Int = names.getOrPut(n.trim()) { (names.values.maxOrNull() ?: 99) + 1 }
        for (raw0 in text.replace("\r", "").lines()) {
            val raw = raw0.trim().trimStart('\uFEFF')
            if (raw.isEmpty()) continue
            val lab = LABEL.find(raw)
            if (lab != null) {
                flush(); spk = lab.groupValues[1].toInt() - 1
                var rest = raw.substring(lab.range.last + 1).trim()
                Regex("^[\\[(]?$T[\\])]?").find(rest)?.let { at = ms(it.groupValues[1]) ?: at; rest = rest.substring(it.range.last + 1).trim() }
                rest = rest.trimStart(':', '：', '-', ' ')
                if (rest.isNotEmpty()) buf.append(rest)
                continue
            }
            val tf = TIME_FIRST.find(raw)?.takeIf { LABEL.containsMatchIn(it.groupValues[2]) }
            if (tf != null) { flush(); at = ms(tf.groupValues[1]) ?: at; spk = LABEL.find(tf.groupValues[2])!!.groupValues[1].toInt() - 1; continue }
            val to = TIME_ONLY.find(raw)
            if (to != null) { if (buf.isBlank()) at = ms(to.groupValues[1]) ?: at else { flush(); at = ms(to.groupValues[1]) ?: at }; continue }
            val nm = NAMED.find(raw)
            if (nm != null && (spk >= 0 || out.isNotEmpty() || names.isNotEmpty() || title.isNotEmpty())) {
                flush(); spk = named(nm.groupValues[1]); at = ms(nm.groupValues[2]) ?: at; continue
            }
            if (spk < 0) { if (title.isEmpty()) title = raw; continue }
            buf.append(' ').append(raw)
        }
        flush()
        if (out.size < 2) return null
        // 이름으로 온 화자 번호(100~)를 0부터 다시 매김
        val remap = out.map { it.spk }.distinct().sorted().withIndex().associate { it.value to it.index }
        val merged = ArrayList<Speakers.Utt>()
        for (x0 in out) { val x = Speakers.Utt(x0.ms, remap[x0.spk] ?: x0.spk, x0.text)
            if (merged.isNotEmpty() && merged.last().spk == x.spk) { val l = merged.removeAt(merged.size - 1); merged.add(Speakers.Utt(l.ms, l.spk, l.text + " " + x.text)) } else merged.add(x) }
        lastNames = names.entries.associate { (k, v) -> (remap[v] ?: v) to k }
        return Parsed(merged, merged.map { it.spk }.distinct().size, out.maxOf { it.ms } + 30_000, title)
    }

    /** 이름으로 온 화자가 있으면 번호 → 이름 (가져올 때 화자 이름으로 씀) */
    var lastNames: Map<Int, String> = emptyMap(); private set
}
