package kr.moduit.meetingapp

import android.util.JsonReader
import java.io.File
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream
import kotlin.math.ln

/** 볼트 검색 색인: 노트 목록 + 조각, 한글 두 글자 단위 BM25 검색. */
class VaultIndex private constructor(
    val notes: List<Note>,
    val chunks: List<Chunk>,
    val built: String
) {
    data class Note(val id: Int, val path: String, val title: String, val date: String, val summary: String)
    data class Chunk(val id: Int, val note: Int, val head: String, val text: String)
    data class Hit(val chunk: Chunk, val note: Note, val score: Float)
    /** 드라이브 'MODU it (원드라이브)' 아래 파일 (이름·폴더·날짜만). */
    data class DriveFile(val i: Int, val name: String, val folder: String, val kind: String, val date: String, val fid: String) {
        val url: String get() = "https://drive.google.com/open?id=$fid"
    }
    var drive: List<DriveFile> = emptyList(); private set
    var driveRoot = ""; private set

    private val vocab = HashMap<String, Int>()
    private lateinit var postStart: IntArray
    private lateinit var postDoc: IntArray
    private lateinit var postTf: IntArray
    private lateinit var docLen: IntArray
    private var avgLen = 1f

    companion object {
        private val WORD = Regex("[0-9a-z]+|[가-힣]+")

        fun tokens(s: String): List<String> {
            val out = ArrayList<String>()
            for (m in WORD.findAll(s.lowercase())) {
                val w = m.value
                if (w[0] in '가'..'힣') {
                    if (w.length == 1) out.add(w) else for (i in 0 until w.length - 1) out.add(w.substring(i, i + 2))
                } else if (w.length > 1) out.add(w)
            }
            return out
        }

        fun load(file: File): VaultIndex {
            val notes = ArrayList<Note>(); val chunks = ArrayList<Chunk>(); var built = ""
            val dFolders = ArrayList<String>(); val dFiles = ArrayList<DriveFile>(); var dRoot = ""
            JsonReader(InputStreamReader(GZIPInputStream(file.inputStream().buffered(1 shl 16)), Charsets.UTF_8)).use { r ->
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "built" -> built = r.nextString()
                        "notes" -> {
                            r.beginArray()
                            while (r.hasNext()) {
                                var i = 0; var p = ""; var t = ""; var d = ""; var s = ""
                                r.beginObject()
                                while (r.hasNext()) when (r.nextName()) {
                                    "i" -> i = r.nextInt(); "p" -> p = r.nextString(); "t" -> t = r.nextString()
                                    "d" -> d = r.nextString(); "s" -> s = r.nextString(); else -> r.skipValue()
                                }
                                r.endObject(); notes.add(Note(i, p, t, d, s))
                            }
                            r.endArray()
                        }
                        "chunks" -> {
                            r.beginArray()
                            while (r.hasNext()) {
                                var n = 0; var h = ""; var x = ""
                                r.beginObject()
                                while (r.hasNext()) when (r.nextName()) {
                                    "n" -> n = r.nextInt(); "h" -> h = r.nextString(); "x" -> x = r.nextString(); else -> r.skipValue()
                                }
                                r.endObject(); chunks.add(Chunk(chunks.size, n, h, x))
                            }
                            r.endArray()
                        }
                        "drive" -> {
                            r.beginObject()
                            while (r.hasNext()) when (r.nextName()) {
                                "root" -> dRoot = r.nextString()
                                "folders" -> { r.beginArray(); while (r.hasNext()) dFolders.add(r.nextString()); r.endArray() }
                                "files" -> {
                                    r.beginArray()
                                    while (r.hasNext()) {
                                        r.beginArray()
                                        val name = r.nextString(); val fi = r.nextInt(); val kind = r.nextString(); val date = r.nextString(); val fid = r.nextString()
                                        while (r.hasNext()) r.skipValue()
                                        r.endArray()
                                        dFiles.add(DriveFile(dFiles.size, name, dFolders.getOrElse(fi) { "" }, kind, date, fid))
                                    }
                                    r.endArray()
                                }
                                else -> r.skipValue()
                            }
                            r.endObject()
                        }
                        else -> r.skipValue()
                    }
                }
                r.endObject()
            }
            return VaultIndex(notes, chunks, built).also { it.build(); it.drive = dFiles; it.driveRoot = dRoot }
        }
    }

    private fun build() {
        val n = chunks.size
        docLen = IntArray(n)
        val perDoc = arrayOfNulls<IntArray>(n) // [termId, tf, termId, tf ...]
        val df = ArrayList<Int>()
        for (c in chunks) {
            val note = notes[c.note]
            val toks = tokens(note.title + " " + note.title + " " + c.head + " " + c.text)
            docLen[c.id] = toks.size
            val counts = HashMap<Int, Int>()
            for (t in toks) {
                val id = vocab.getOrPut(t) { df.add(0); vocab.size }
                counts[id] = (counts[id] ?: 0) + 1
            }
            val arr = IntArray(counts.size * 2); var k = 0
            for ((t, f) in counts) { arr[k++] = t; arr[k++] = f; df[t] = df[t] + 1 }
            perDoc[c.id] = arr
        }
        avgLen = docLen.average().toFloat().coerceAtLeast(1f)
        postStart = IntArray(vocab.size + 1)
        for (t in 0 until vocab.size) postStart[t + 1] = postStart[t] + df[t]
        postDoc = IntArray(postStart[vocab.size]); postTf = IntArray(postDoc.size)
        val fill = postStart.copyOf()
        for (d in 0 until n) {
            val arr = perDoc[d] ?: continue
            var k = 0
            while (k < arr.size) { val t = arr[k]; val p = fill[t]++; postDoc[p] = d; postTf[p] = arr[k + 1]; k += 2 }
            perDoc[d] = null
        }
    }

    /** 질의로 노트별 최고 조각을 찾는다. scope가 있으면 그 폴더 안에서만 찾는다. */
    fun search(query: String, limit: Int, scope: String = "", exclude: Set<Int> = emptySet()): List<Hit> {
        val n = chunks.size
        val score = FloatArray(n)
        val qt = tokens(query).groupingBy { it }.eachCount()
        for ((t, qf) in qt) {
            val id = vocab[t] ?: continue
            val s = postStart[id]; val e = postStart[id + 1]; val dfv = e - s
            val idf = ln(1.0 + (n - dfv + 0.5) / (dfv + 0.5)).toFloat()
            for (p in s until e) {
                val d = postDoc[p]; val f = postTf[p].toFloat()
                score[d] += qf.coerceAtMost(3) * idf * f * 2.2f / (f + 1.2f * (0.25f + 0.75f * docLen[d] / avgLen))
            }
        }
        // 프로젝트를 고르면 그 폴더 안 자료만 찾는다 (폴더 밖 자료는 제외)
        if (scope.isNotEmpty()) { val pre = "$scope/"; for (d in 0 until n) if (score[d] > 0 && !notes[chunks[d].note].path.startsWith(pre)) score[d] = 0f }
        val order = (0 until n).filter { score[it] > 0 && it !in exclude }.sortedByDescending { score[it] }
        val seen = HashSet<Int>(); val out = ArrayList<Hit>()
        for (d in order) {
            val c = chunks[d]
            if (!seen.add(c.note)) continue
            out.add(Hit(c, notes[c.note], score[d]))
            if (out.size >= limit) break
        }
        return out
    }

    /** 회의 범위로 고를 만한 폴더 목록 (노트 20개 이상인 3단계 폴더). */
    fun scopes(): List<String> {
        val cnt = HashMap<String, Int>()
        for (nt in notes) {
            val parts = nt.path.split("/")
            if (parts.size >= 4) { val k = parts.take(3).joinToString("/"); cnt[k] = (cnt[k] ?: 0) + 1 }
            if (parts.size >= 3) { val k = parts.take(2).joinToString("/"); cnt[k] = (cnt[k] ?: 0) + 1 }
        }
        return cnt.filter { it.value >= 20 }.keys.sorted()
    }

    fun minutesFolder(scope: String): String {
        if (scope.isNotEmpty() && notes.any { it.path.startsWith("$scope/회의록/") }) return "$scope/회의록"
        return "대화/회의"
    }

    // ---------- 드라이브 파일 검색 (이름·폴더 경로의 글자 단위 일치) ----------
    private var driveTok: Array<Set<String>>? = null
    private var driveDf: HashMap<String, Int>? = null

    fun searchDrive(queries: List<String>, limit: Int): List<DriveFile> {
        if (drive.isEmpty()) return emptyList()
        if (driveTok == null) {
            val df = HashMap<String, Int>()
            driveTok = Array(drive.size) { i ->
                val f = drive[i]
                tokens(f.name.substringBeforeLast('.') + " " + f.folder).toHashSet().also { set -> for (t in set) df[t] = (df[t] ?: 0) + 1 }
            }
            driveDf = df
        }
        val toks = driveTok!!; val df = driveDf!!; val n = drive.size.toDouble()
        val score = FloatArray(drive.size)
        for (q in queries) {
            val qt = tokens(q).toHashSet()
            if (qt.isEmpty()) continue
            for (i in drive.indices) {
                var sc = 0.0; var hit = 0
                for (t in qt) if (t in toks[i]) { sc += ln(1.0 + n / (df[t] ?: 1)); hit++ }
                if (hit * 2 >= qt.size) score[i] += sc.toFloat()   // 검색어 글자의 절반 이상이 맞을 때만
            }
        }
        // 같은 점수면 최근 파일 먼저
        return drive.indices.filter { score[it] > 0 }.sortedWith(compareByDescending<Int> { score[it] }.thenByDescending { drive[it].date }).take(limit).map { drive[it] }
    }
}
