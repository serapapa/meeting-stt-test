package kr.moduit.meetingapp

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Claude API 호출 (회의 중 카드 갱신: Haiku 5.5 / 회의록: Sonnet 5.5). */
class Claude(private val key: String) {

    var lastUsage: String = ""; private set

    private fun post(body: JSONObject, readTimeoutMs: Int): JSONObject {
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000
        c.readTimeout = readTimeoutMs
        c.doOutput = true
        c.setRequestProperty("x-api-key", key)
        c.setRequestProperty("anthropic-version", "2023-06-01")
        c.setRequestProperty("content-type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val ok = c.responseCode in 200..299
        val s = (if (ok) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
        if (!ok) throw IOException("Claude 응답 ${c.responseCode}: ${s.take(300)}")
        val j = JSONObject(s)
        j.optJSONObject("usage")?.let { u ->
            lastUsage = "입력 ${u.optInt("input_tokens")} · 캐시읽기 ${u.optInt("cache_read_input_tokens")} · 캐시쓰기 ${u.optInt("cache_creation_input_tokens")} · 출력 ${u.optInt("output_tokens")}"
        }
        return j
    }

    private fun cachedSystem(text: String) = JSONArray().put(
        JSONObject().put("type", "text").put("text", text)
            .put("cache_control", JSONObject().put("type", "ephemeral").put("ttl", "1h"))
    )

    private val boardTool = JSONObject("""
    {"name":"update_board","description":"회의 대화에 맞춰 추천 카드 목록과 안건 완료 제안을 갱신한다.",
     "input_schema":{"type":"object","properties":{
       "cards":{"type":"array","maxItems":5,"items":{"type":"object","properties":{
          "chunk":{"type":"integer","description":"근거 조각 번호 (C123 이면 123)"},
          "badge":{"type":"string","enum":["최다매칭","합의","비교","예외","참고"]},
          "title":{"type":"string","description":"한 줄 핵심 요약, 30자 이내"},
          "points":{"type":"array","items":{"type":"string"},"description":"합의·핵심 사항 개조식 1~4개"},
          "quote":{"type":"string","description":"근거 조각에서 그대로 옮긴 발췌, 150자 이내"},
          "issues":{"type":"array","items":{"type":"string"},"description":"예외 사항·예상 쟁점 0~3개"}},
          "required":["chunk","badge","title","points","quote"]}},
       "agenda_done":{"type":"array","items":{"type":"integer"},"description":"대화상 마무리된 것으로 보이는 안건 번호"},
       "next_queries":{"type":"array","items":{"type":"string"},"description":"다음 검색에 보탤 짧은 검색어 0~3개"},
       "terms":{"type":"array","maxItems":3,"description":"대화에 새로 나온 특별한 용어·개념(전문용어, 기술 개념, 약어). 흔한 말은 넣지 않는다.","items":{"type":"object","properties":{
          "term":{"type":"string","description":"대화에 나온 용어"},
          "en_query":{"type":"string","description":"영어 웹 검색에 바로 쓸 검색어"},
          "why":{"type":"string","description":"무엇을 찾아보면 좋은지 한 줄"}},
          "required":["term","en_query"]}}},
      "required":["cards"]}}
    """.trimIndent())

    /** 회의 중 한 차례 분석. 반환: update_board 도구 입력. */
    fun analyzeTurn(system: String, user: String): JSONObject {
        val body = JSONObject()
            .put("model", "claude-haiku-5-5")
            .put("max_tokens", 1500)
            .put("system", cachedSystem(system))
            .put("tools", JSONArray().put(boardTool))
            .put("tool_choice", JSONObject().put("type", "tool").put("name", "update_board"))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        val r = post(body, 45000)
        val content = r.getJSONArray("content")
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            if (b.optString("type") == "tool_use") return b.getJSONObject("input")
        }
        return JSONObject()
    }

    private val fillTool = JSONObject("""
    {"name":"fill_meeting","description":"회의 준비·정리 정보를 채운다.",
     "input_schema":{"type":"object","properties":{
       "name":{"type":"string","description":"회의 이름. 공백 대신 밑줄, 예: EAMS_기술협상2차"},
       "scope":{"type":"string","description":"관련 프로젝트 폴더. 주어진 목록 중 하나를 그대로, 모르면 빈 문자열"},
       "scope_reason":{"type":"string","description":"그 폴더를 고른 근거 한 줄"},
       "agenda":{"type":"array","items":{"type":"string"},"description":"안건, 짧게"},
       "people":{"type":"array","items":{"type":"string"},"description":"참석자. '이름 직급 소속/역할' 형식, 모르는 부분은 빼기"}},
      "required":["name","scope","agenda","people"]}}
    """.trimIndent())

    /** 회의 정보 채우기 (캘린더 메모 풀기 / 신규 회의 대화에서 추정). Haiku 사용. */
    fun fillMeeting(system: String, user: String): JSONObject {
        val body = JSONObject()
            .put("model", "claude-haiku-5-5")
            .put("max_tokens", 1200)
            .put("system", system)
            .put("tools", JSONArray().put(fillTool))
            .put("tool_choice", JSONObject().put("type", "tool").put("name", "fill_meeting"))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        val r = post(body, 60000)
        val content = r.getJSONArray("content")
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            if (b.optString("type") == "tool_use") return b.getJSONObject("input")
        }
        return JSONObject()
    }

    /** 회의록 작성 (마크다운 반환). */
    fun minutes(system: String, user: String): String {
        val body = JSONObject()
            .put("model", "claude-sonnet-5-5")
            .put("max_tokens", 12000)
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        val r = post(body, 300000)
        val content = r.getJSONArray("content")
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            if (b.optString("type") == "text") sb.append(b.getString("text"))
        }
        return sb.toString().trim()
    }
}
