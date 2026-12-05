package kr.moduit.meetingapp

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Claude API 호출 (회의 중 카드 갱신: Haiku 5.5 / 회의록: Sonnet 5.5). */
class Claude(private val key: String, private val tag: String = "etc", private val meetingId: Long = 0) {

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
        if (!ok) {
            val msg = try { JSONObject(s).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
            throw IOException("Claude 응답 ${c.responseCode}: ${msg ?: s.take(300)}")
        }
        val j = JSONObject(s)
        j.optJSONObject("usage")?.let { u ->
            lastUsage = "입력 ${u.optInt("input_tokens")} · 캐시읽기 ${u.optInt("cache_read_input_tokens")} · 캐시쓰기 ${u.optInt("cache_creation_input_tokens")} · 출력 ${u.optInt("output_tokens")}"
            Usage.add(j.optString("model", body.optString("model")), tag, meetingId, u.optInt("input_tokens"), u.optInt("cache_read_input_tokens"), u.optInt("cache_creation_input_tokens"), u.optInt("output_tokens"))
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
       "drive":{"type":"array","items":{"type":"integer"},"description":"[드라이브 후보] 중 지금 쟁점과 확실히 관련 있는 파일 번호(D12면 12) 0~3개. 이름만 비슷한 건 넣지 않는다."}},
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

    private val contextTool = JSONObject("""
    {"name":"read_context","description":"지금 회의에서 논의 중인 맥락을 정리하고, 볼트 검색어와 웹 검색 추천을 만든다.",
     "input_schema":{"type":"object","properties":{
       "topic":{"type":"string","description":"지금 논의 중인 쟁점 한 줄"},
       "vault_queries":{"type":"array","items":{"type":"string"},"description":"볼트(회의록·요구사항·질문 원장·이슈 등)에서 찾을 검색어 2~4개. 대화 단어를 그대로 쓰지 말고 문서에 실제로 적혀 있을 법한 정식 명칭·동의어·풀어쓴 표현으로."},
       "web":{"type":"array","maxItems":3,"description":"지금 쟁점에 맞는 웹 검색 주제 1~3개(기술 개념·표준·제품·사례·규정·비교). 최근 웹 검색과 같은 검색어는 빼고 새 각도로.","items":{"type":"object","properties":{
          "title":{"type":"string","description":"무엇을 찾는지 한국어로 짧게"},
          "query":{"type":"string","description":"검색창에 그대로 넣을 검색어. 영어 자료가 나으면 영어로"},
          "why":{"type":"string","description":"지금 대화와 어떻게 이어지는지 한 줄"}},
          "required":["title","query","why"]}}},
      "required":["topic","vault_queries","web"]}}
    """.trimIndent())

    /** 회의 중 맥락 읽기 (Haiku). */
    fun readContext(system: String, user: String): JSONObject {
        val body = JSONObject()
            .put("model", "claude-haiku-5-5")
            .put("max_tokens", 800)
            .put("system", cachedSystem(system))
            .put("tools", JSONArray().put(contextTool))
            .put("tool_choice", JSONObject().put("type", "tool").put("name", "read_context"))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        val r = post(body, 30000)
        val content = r.getJSONArray("content")
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            if (b.optString("type") == "tool_use") return b.getJSONObject("input")
        }
        return JSONObject()
    }

    private val speakerTool = JSONObject("""
    {"name":"label_speakers","description":"목소리로 나눈 화자(S1, S2 …)에 이름을 붙이고, 맥락상 화자가 잘못 붙은 문장을 바로잡는다.",
     "input_schema":{"type":"object","properties":{
       "names":{"type":"array","items":{"type":"object","properties":{
          "id":{"type":"integer","description":"화자 번호 (S3 이면 3)"},
          "name":{"type":"string","description":"참석자 목록·호칭·발언 내용으로 확신할 때만 이름(예: '유인우 부장'), 아니면 역할(예: '현업 담당자') 또는 빈 문자열"},
          "same_as":{"type":"integer","description":"다른 화자와 같은 사람으로 보이면 그 번호, 아니면 0"}},
          "required":["id","name"]}},
       "fixes":{"type":"array","items":{"type":"object","properties":{
          "i":{"type":"integer","description":"문장 번호"},
          "id":{"type":"integer","description":"맞는 화자 번호"}},
          "required":["i","id"]},"description":"질문-답처럼 맥락상 화자가 분명히 틀린 문장만"}},
      "required":["names","fixes"]}}
    """.trimIndent())

    /** 화자 이름 붙이기·맥락 검증 (Sonnet: 긴 대화의 앞뒤 맥락을 봐야 해서). */
    fun labelSpeakers(system: String, user: String, model: String = "claude-sonnet-5-5"): JSONObject {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 4000)
            .put("system", system)
            .put("tools", JSONArray().put(speakerTool))
            .put("tool_choice", JSONObject().put("type", "tool").put("name", "label_speakers"))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        val r = post(body, 180000)
        val content = r.getJSONArray("content")
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            if (b.optString("type") == "tool_use") return b.getJSONObject("input")
        }
        return JSONObject()
    }

    private val mapTool = JSONObject("""
    {"name":"map_speakers","description":"화자 번호(S1, S2 …)마다 누구인지 추천하고, 확실하지 않은 것은 라이언에게 물을 질문으로 만든다.",
     "input_schema":{"type":"object","properties":{
       "mapping":{"type":"array","items":{"type":"object","properties":{
          "id":{"type":"integer","description":"화자 번호 (S3 이면 3)"},
          "who":{"type":"string","description":"'소속 : 이름 직급' 형식(예: 'EAMS 현업 : 최영민 차장', '수행사 : 유인우 부장'). 이름을 모르면 팀 이름만(예: 'AS보안팀'). 모르면 빈 문자열"},
          "why":{"type":"string","description":"근거 한 줄(이번 발언 내용·호칭·이전 회의록의 역할)"},
          "conf":{"type":"string","enum":["확실","높음","확인 필요"]}},
          "required":["id","who","why","conf"]}},
       "questions":{"type":"array","items":{"type":"object","properties":{
          "i":{"type":"integer","description":"문제의 발언 번호"},
          "spk":{"type":"integer","description":"화자 전체에 대한 질문이면 그 화자 번호, 발언 하나에 대한 질문이면 0"},
          "ask":{"type":"string","description":"라이언에게 물을 질문(발언 시각·내용을 짧게 인용)"},
          "options":{"type":"array","items":{"type":"string"},"description":"고를 답 2~4개 — 'S3' 처럼 화자 번호 또는 '소속 : 이름 직급'"}},
          "required":["i","spk","ask","options"]}}},
      "required":["mapping","questions"]}}
    """.trimIndent())

    fun mapSpeakers(system: String, user: String): JSONObject {
        val body = JSONObject().put("model", "claude-sonnet-5-5").put("max_tokens", 4000).put("system", system)
            .put("tools", JSONArray().put(mapTool)).put("tool_choice", JSONObject().put("type", "tool").put("name", "map_speakers"))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        val r = try { post(body, 180000) } catch (e: IOException) {
            body.put("model", "claude-haiku-5-5"); post(body, 180000)          // 거절되면 보조 모델로 한 번 더
        }
        val content = r.getJSONArray("content")
        for (i in 0 until content.length()) { val b = content.getJSONObject(i); if (b.optString("type") == "tool_use") return b.getJSONObject("input") }
        return JSONObject()
    }

    private val replyTool = JSONObject("""
    {"name":"reply","description":"라이언에게 답하고, 고칠 것이 있으면 제안한다(라이언이 [적용]을 눌러야 반영됨).",
     "input_schema":{"type":"object","properties":{
       "message":{"type":"string","description":"라이언에게 할 말. 짧게, 존댓말."},
       "edits":{"type":"array","items":{"type":"object","properties":{
          "find":{"type":"string","description":"회의록에서 그대로 찾을 글(정확히 한 군데만 맞도록 충분히 길게)"},
          "replace":{"type":"string","description":"바꿀 글"}},"required":["find","replace"]},
          "description":"회의록 수정 제안. 라이언이 질문만 했으면 빈 목록."},
       "speakers":{"type":"array","items":{"type":"object","properties":{
          "i":{"type":"integer","description":"발언 번호"},"id":{"type":"integer","description":"맞는 화자 번호(S3 이면 3)"}},"required":["i","id"]},
          "description":"발언별 화자 수정 제안"}},
      "required":["message"]}}
    """.trimIndent())

    /** 다듬기 채팅: history = [(role, text)] */
    fun reply(system: String, history: List<Pair<String, String>>): JSONObject {
        val msgs = JSONArray()
        history.forEach { (r, t) -> msgs.put(JSONObject().put("role", r).put("content", t)) }
        val body = JSONObject().put("model", "claude-sonnet-5-5").put("max_tokens", 4000).put("system", cachedSystem(system))
            .put("tools", JSONArray().put(replyTool)).put("tool_choice", JSONObject().put("type", "tool").put("name", "reply"))
            .put("messages", msgs)
        val r = try { post(body, 120000) } catch (e: IOException) { body.put("model", "claude-haiku-5-5"); post(body, 120000) }
        val content = r.getJSONArray("content")
        for (i in 0 until content.length()) { val b = content.getJSONObject(i); if (b.optString("type") == "tool_use") return b.getJSONObject("input") }
        return JSONObject().put("message", "답을 받지 못했어요")
    }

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

    /** 회의록 작성 — 글자가 나오는 대로 onText 로 넘긴다(진행 막대·미리 보기용). 다 쓴 마크다운을 돌려준다. */
    fun minutesStream(system: String, user: String, onText: (String) -> Unit): String {
        val body = JSONObject()
            .put("model", "claude-sonnet-5-5")
            .put("max_tokens", 16000)
            .put("stream", true)
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.connectTimeout = 15000; c.readTimeout = 120000; c.doOutput = true
        c.setRequestProperty("x-api-key", key)
        c.setRequestProperty("anthropic-version", "2023-06-01")
        c.setRequestProperty("content-type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        if (c.responseCode !in 200..299) {
            val s = c.errorStream?.bufferedReader()?.readText().orEmpty()
            val msg = try { JSONObject(s).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
            throw IOException("Claude 응답 ${c.responseCode}: ${msg ?: s.take(300)}")
        }
        val sb = StringBuilder()
        var uIn = 0; var uCr = 0; var uCw = 0; var uOut = 0
        c.inputStream.bufferedReader(Charsets.UTF_8).useLines { seq ->
            for (line in seq) {
                if (!line.startsWith("data:")) continue
                val j = try { JSONObject(line.substring(5).trim()) } catch (_: Exception) { continue }
                when (j.optString("type")) {
                    "message_start" -> j.optJSONObject("message")?.optJSONObject("usage")?.let { u ->
                        uIn = u.optInt("input_tokens"); uCr = u.optInt("cache_read_input_tokens"); uCw = u.optInt("cache_creation_input_tokens"); uOut = u.optInt("output_tokens") }
                    "message_delta" -> j.optJSONObject("usage")?.let { u -> uOut = u.optInt("output_tokens", uOut) }
                    "content_block_delta" -> j.optJSONObject("delta")?.takeIf { it.optString("type") == "text_delta" }?.let {
                        sb.append(it.optString("text")); onText(sb.toString()) }
                    "error" -> throw IOException("Claude 오류: ${j.optJSONObject("error")?.optString("message")}")
                }
            }
        }
        Usage.add("claude-sonnet-5-5", tag, meetingId, uIn, uCr, uCw, uOut)
        return sb.toString().trim()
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
