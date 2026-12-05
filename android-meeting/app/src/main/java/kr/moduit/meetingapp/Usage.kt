package kr.moduit.meetingapp

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 앱이 쓴 Claude API 비용을 직접 센다 (응답에 오는 토큰 수 × 요금표, 추정치).
 * 정확한 금액은 Claude Console(platform.claude.com/spending/cost)이 기준.
 */
object Usage {
    private var ctx: Context? = null
    fun init(c: Context) { ctx = c.applicationContext }

    // 백만 토큰당 달러: 입력, 캐시 읽기, 캐시 쓰기(1시간), 출력
    private fun price(model: String): DoubleArray = when {
        model.contains("haiku") -> doubleArrayOf(0.10, 0.01, 0.20, 0.50)
        model.contains("opus") -> doubleArrayOf(5.0, 0.5, 10.0, 25.0)
        else -> doubleArrayOf(2.0, 0.2, 4.0, 10.0)            // sonnet
    }

    val LABELS = linkedMapOf("live" to "회의 중 분석", "map" to "화자 매핑", "minutes" to "회의록", "chat" to "다듬기 채팅", "fill" to "일정·정보 채우기", "etc" to "기타")

    private fun month() = SimpleDateFormat("yyyy-MM", Locale.KOREA).format(Date())

    @Synchronized fun add(model: String, tag: String, meetingId: Long, input: Int, cacheRead: Int, cacheWrite: Int, output: Int) {
        val c = ctx ?: return
        val p = price(model)
        val usd = (input * p[0] + cacheRead * p[1] + cacheWrite * p[2] + output * p[3]) / 1_000_000.0
        val all = load(c)
        val m = all.optJSONObject(month()) ?: JSONObject().also { all.put(month(), it) }
        m.put("total", m.optDouble("total", 0.0) + usd)
        val cat = m.optJSONObject("cat") ?: JSONObject().also { m.put("cat", it) }
        val t = if (tag in LABELS) tag else "etc"
        cat.put(t, cat.optDouble(t, 0.0) + usd)
        if (meetingId > 0) {
            val mt = all.optJSONObject("meeting") ?: JSONObject().also { all.put("meeting", it) }
            mt.put(meetingId.toString(), mt.optDouble(meetingId.toString(), 0.0) + usd)
        }
        Prefs.set(c, "usage", all.toString())
    }

    private fun load(c: Context) = try { JSONObject(Prefs.get(c, "usage", "{}")) } catch (_: Exception) { JSONObject() }

    fun monthTotal(c: Context): Double = load(c).optJSONObject(month())?.optDouble("total", 0.0) ?: 0.0
    fun monthByTag(c: Context): Map<String, Double> {
        val cat = load(c).optJSONObject(month())?.optJSONObject("cat") ?: return emptyMap()
        return LABELS.keys.associateWith { cat.optDouble(it, 0.0) }.filterValues { it > 0 }
    }
    fun meeting(c: Context, id: Long): Double = load(c).optJSONObject("meeting")?.optDouble(id.toString(), 0.0) ?: 0.0
    fun budget(c: Context): Double = Prefs.get(c, "budget", "200").toDoubleOrNull() ?: 200.0
}
