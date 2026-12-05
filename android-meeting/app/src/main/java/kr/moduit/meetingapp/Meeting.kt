package kr.moduit.meetingapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 끝난 회의 한 건 (폰 안 meetings/ 폴더에 JSON 으로 저장). 녹음 소리는 저장하지 않는다. */
class Meeting(val id: Long) {
    var name = ""; var scope = ""; var participants = ""; var place = ""; var isNew = false
    var start = id; var end = id
    var agenda = ArrayList<String>()
    var agendaDone = HashSet<Int>()
    var lines = ArrayList<MainActivity.Line>()
    var utts: ArrayList<Speakers.Utt>? = null
    var names = HashMap<Int, String>()          // 화자 번호 → 이름
    /** recorded → converting → speakers(화자 확인) → writing → done / failed */
    var status = "recorded"
    var progress = 0
    var stage = ""                               // 진행 문구
    var note = ""                                // 화자 구분 메모·오류
    var minutes = ""
    var refs = ArrayList<Ref>()                  // 회의 중 추천 자료(카드·드라이브·웹 검색)

    class Ref(val kind: String, val title: String, val sub: String, val link: String, val opened: Boolean)

    fun label(spk: Int) = names[spk]?.takeIf { it.isNotBlank() } ?: "화자${spk + 1}"
    fun durationMin() = ((end - start) / 60000).coerceAtLeast(1)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("scope", scope); put("participants", participants); put("place", place)
        put("isNew", isNew); put("start", start); put("end", end)
        put("agenda", JSONArray(agenda)); put("agendaDone", JSONArray(agendaDone.toList()))
        put("lines", JSONArray().also { a -> lines.forEach { l ->
            a.put(JSONObject().put("ms", l.ms).put("t", l.text).put("f", l.filled).put("wt", JSONArray(l.wt.toList()))) } })
        utts?.let { u -> put("utts", JSONArray().also { a -> u.forEach { a.put(JSONObject().put("ms", it.ms).put("s", it.spk).put("t", it.text)) } }) }
        put("names", JSONObject().also { o -> names.forEach { (k, v) -> o.put(k.toString(), v) } })
        put("status", status); put("progress", progress); put("stage", stage); put("note", note); put("minutes", minutes)
        put("refs", JSONArray().also { a -> refs.forEach { a.put(JSONObject().put("k", it.kind).put("t", it.title).put("s", it.sub).put("l", it.link).put("o", it.opened)) } })
    }

    companion object {
        fun fromJson(o: JSONObject): Meeting = Meeting(o.getLong("id")).apply {
            name = o.optString("name"); scope = o.optString("scope"); participants = o.optString("participants"); place = o.optString("place")
            isNew = o.optBoolean("isNew"); start = o.optLong("start", id); end = o.optLong("end", id)
            o.optJSONArray("agenda")?.let { a -> for (i in 0 until a.length()) agenda.add(a.optString(i)) }
            o.optJSONArray("agendaDone")?.let { a -> for (i in 0 until a.length()) agendaDone.add(a.optInt(i)) }
            o.optJSONArray("lines")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { l ->
                val wa = l.optJSONArray("wt"); val wt = LongArray(wa?.length() ?: 0) { wa!!.optLong(it) }
                lines.add(MainActivity.Line(l.optLong("ms"), l.optString("t"), l.optBoolean("f"), wt)) } }
            o.optJSONArray("utts")?.let { a -> utts = ArrayList<Speakers.Utt>().also { u -> for (i in 0 until a.length()) a.optJSONObject(i)?.let {
                u.add(Speakers.Utt(it.optLong("ms"), it.optInt("s"), it.optString("t"))) } } }
            o.optJSONObject("names")?.let { n -> n.keys().forEach { k -> names[k.toInt()] = n.optString(k) } }
            status = o.optString("status", "recorded"); progress = o.optInt("progress"); stage = o.optString("stage")
            note = o.optString("note"); minutes = o.optString("minutes")
            o.optJSONArray("refs")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let {
                refs.add(Ref(it.optString("k"), it.optString("t"), it.optString("s"), it.optString("l"), it.optBoolean("o"))) } }
        }
    }
}

/** 회의 목록 저장소. */
object MeetingStore {
    private fun dir(c: Context) = File(c.filesDir, "meetings").also { it.mkdirs() }
    private val cache = HashMap<Long, Meeting>()

    @Synchronized fun save(c: Context, m: Meeting) {
        cache[m.id] = m
        val f = File(dir(c), "${m.id}.json"); val tmp = File(dir(c), "${m.id}.tmp")
        tmp.writeText(m.toJson().toString()); tmp.renameTo(f)
    }

    @Synchronized fun get(c: Context, id: Long): Meeting? = cache[id] ?: File(dir(c), "$id.json").takeIf { it.exists() }?.let {
        try { Meeting.fromJson(JSONObject(it.readText())).also { m -> cache[id] = m } } catch (_: Exception) { null }
    }

    @Synchronized fun all(c: Context): List<Meeting> =
        (dir(c).listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
            .mapNotNull { it.name.removeSuffix(".json").toLongOrNull() }.mapNotNull { get(c, it) }.sortedByDescending { it.start }

    @Synchronized fun delete(c: Context, id: Long) { cache.remove(id); File(dir(c), "$id.json").delete() }

    fun dateLabel(ms: Long): String = SimpleDateFormat("MM.dd (E) HH:mm", Locale.KOREA).format(Date(ms))
}
