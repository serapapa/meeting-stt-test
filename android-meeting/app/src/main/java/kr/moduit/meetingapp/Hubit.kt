package kr.moduit.meetingapp

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * HUBIT(회의록 웹)으로 녹취 보내기.
 * HUBIT 메뉴 '폰 앱 연결'에서 만든 연결 키로 /api/intake 에 보내면, HUBIT 첫 화면 '폰에서 받은 녹취'에 뜬다.
 * 주소·키는 이 폰 안에만 저장된다 (코드에 넣지 않음).
 */
object Hubit {
    const val AUTO_KEY = "hubit_auto"
    private const val TOKEN = "hubit_key"
    private const val CH = "hubit_sent"
    @Volatile var base = ""

    /** 예전 '클로드 대신 부르기'는 없어졌다 (서버가 정한 용도 = 회의 중 추천만). 옛 기능은 키가 없을 때처럼 꺼진다 */
    fun aiKey(c: Context): String = ""

    /** HUBIT 주소: 앱을 만들 때 넣는다(비공개 빌드). 링크·설정으로는 바뀌지 않는다 */
    fun url(@Suppress("UNUSED_PARAMETER") c: Context) = BuildConfig.HUBIT_URL.trim().trimEnd('/')
    fun token(c: Context) = Secure.get(c, TOKEN)
    fun ready(c: Context) = url(c).startsWith("https://") && token(c).startsWith("hbt_")
    fun auto(c: Context) = Prefs.get(c, AUTO_KEY, "1") == "1"
    /** 이미 보낸 회의면 HUBIT 에서 열 주소 */
    fun sentUrl(c: Context, id: Long) = Prefs.get(c, "hubit_sent_$id")
    /** 자동으로 보낸 뒤 (회의 id, HUBIT 에서 열 주소) — 화면이 보고 있으면 바로 연다 */
    @Volatile var onSent: ((Long, String) -> Unit)? = null

    /** 서버가 '키가 맞지 않다'고 하면: 그 요청에 쓴 키가 지금 키일 때만 지운다 (재연결 직후의 늦은 응답이 새 키를 지우지 않게) */
    private fun dropIf(c: Context, used: String) { if (used.isNotEmpty() && token(c) == used) Secure.put(c, TOKEN, "") }
    fun disconnect(c: Context) { Secure.put(c, TOKEN, "") }

    private fun open(c: Context, path: String, key: String): HttpURLConnection {
        val conn = URL("${url(c)}$path").openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 60000; conn.instanceFollowRedirects = false   // 키를 다른 곳으로 따라 보내지 않는다
        if (key.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $key")
        return conn
    }
    private fun body(conn: HttpURLConnection): Pair<Boolean, String> {
        val ok = conn.responseCode in 200..299
        return ok to ((if (ok) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty())
    }
    private fun err(s: String) = try { JSONObject(s).optString("error") } catch (_: Exception) { "" }

    // ---------- 연결: 앱이 시작하고 HUBIT 에서 승인 (일회용 코드 교환, PKCE S256) ----------
    private fun b64(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
    private fun rnd(n: Int) = ByteArray(n).also { java.security.SecureRandom().nextBytes(it) }
    private fun sha(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.US_ASCII))
    /** 확인 숫자: HUBIT 승인 화면과 같은 계산 (challenge 의 SHA-256 앞 8자리 → 6자리) */
    fun digits(challenge: String): String {
        val hex = sha(challenge).joinToString("") { "%02x".format(it) }
        return (java.lang.Long.parseLong(hex.take(8), 16) % 1000000).toString().padStart(6, '0')
    }
    class Pair2(val url: String, val digits: String)
    /** 연결 시작: 비밀값을 만들어 이 폰에만 두고, HUBIT 승인 화면 주소와 확인 숫자를 돌려준다 */
    fun startPair(c: Context): Pair2 {
        val verifier = b64(rnd(32)); val challenge = b64(sha(verifier)); val state = b64(rnd(16))
        Secure.put(c, "pair_verifier", verifier); Prefs.set(c, "pair_state", state); Prefs.set(c, "pair_at", System.currentTimeMillis().toString())
        val dev = Uri.encode((android.os.Build.MODEL ?: "폰").take(30))
        return Pair2("${url(c)}/#/app-pair/_/$challenge~$state~$dev", digits(challenge))
    }
    /** 승인 뒤 돌아온 링크(hubit://link?code&state): 내가 시작한 요청일 때만 키로 바꾼다. 돌려주는 값: "이름 · 공간" */
    fun finishPair(c: Context, code: String, state: String): String {
        val mine = Prefs.get(c, "pair_state"); val at = Prefs.get(c, "pair_at").toLongOrNull() ?: 0L
        val verifier = Secure.get(c, "pair_verifier")
        if (mine.isEmpty() || state != mine || verifier.isEmpty() || System.currentTimeMillis() - at > 10 * 60000) throw IOException("이 폰에서 시작한 연결이 아니에요. 앱 설정에서 '이 폰 연결'을 다시 눌러 주세요")
        Prefs.set(c, "pair_state", ""); Secure.put(c, "pair_verifier", "")
        val conn = open(c, "/api/app/pair/exchange", "")
        conn.requestMethod = "POST"; conn.doOutput = true; conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.outputStream.use { it.write(JSONObject().put("code", code).put("verifier", verifier).toString().toByteArray(Charsets.UTF_8)) }
        val (ok, s) = body(conn)
        if (!ok) throw IOException(err(s).ifBlank { "연결 실패 (${conn.responseCode})" })
        val j = JSONObject(s)
        if (!Secure.put(c, TOKEN, j.optString("token"))) throw IOException("이 폰의 열쇠 보관함을 쓸 수 없어 연결하지 못했어요")
        return "${j.optString("user")} · ${j.optString("archive")}"
    }

    /** 연결 확인: "라이언 · 공간 이름 · 언제까지" */
    fun check(c: Context): String {
        val key = token(c)
        if (!ready(c)) throw IOException("아직 연결 전이에요")
        val conn = open(c, "/api/app/me", key)
        val (ok, s) = body(conn)
        if (conn.responseCode == 401) { dropIf(c, key); throw IOException(err(s).ifBlank { "연결이 끊겼어요" }) }
        if (!ok) throw IOException("HUBIT 응답 ${conn.responseCode}")
        val j = JSONObject(s)
        return "${j.optString("user")} · ${j.optString("archive")}" + j.optString("expires_at").take(10).let { if (it.isNotEmpty()) " · $it 까지" else "" }
    }

    /** 회의 중 추천: 서버가 지시문·검색을 갖고, 앱은 최근 대화 일부만 보낸다 */
    fun assist(c: Context, req: JSONObject): JSONObject {
        val key = token(c)
        if (!ready(c)) throw IOException("HUBIT과 연결 전이에요")
        val conn = open(c, "/api/app/assist", key)
        conn.requestMethod = "POST"; conn.doOutput = true; conn.readTimeout = 90000
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.outputStream.use { it.write(req.toString().toByteArray(Charsets.UTF_8)) }
        val (ok, s) = body(conn)
        if (conn.responseCode == 401) dropIf(c, key)
        if (!ok) throw IOException(err(s).ifBlank { "HUBIT 응답 ${conn.responseCode}" })
        return JSONObject(s)
    }

    /** 앱 메모 머리말 형식(Memo.kt)으로 회의 정보: HUBIT 이 같은 규칙으로 읽는다. */
    private fun memo(m: Meeting): String {
        val sb = StringBuilder()
        if (m.name.isNotBlank()) sb.append("회의명: ${m.name}\n")
        if (m.scope.isNotBlank()) sb.append("프로젝트: ${m.scope}\n")
        if (m.agenda.isNotEmpty()) { sb.append("안건:\n"); m.agenda.forEach { sb.append("- $it\n") } }
        val people = m.participants.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (people.isNotEmpty()) sb.append("참석: ${people.joinToString(", ")}\n")
        return sb.toString()
    }

    /** 보내고 HUBIT 에서 열 주소를 돌려준다. 네트워크 일이라 화면 스레드에서 부르지 않는다. */
    fun send(c: Context, m: Meeting): String {
        val key = token(c)
        if (!ready(c)) throw IOException("HUBIT과 연결 전이에요. 설정에서 '이 폰 연결'을 눌러 주세요")
        val conn = open(c, "/api/intake", key)
        conn.requestMethod = "POST"; conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        val payload = JSONObject().put("text", Processor.transcriptMd(m)).put("title", m.name).put("memo", memo(m))
            .put("source", "HUBIT 앱").put("agenda", JSONArray(m.agenda))
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val (ok, s) = body(conn)
        if (!ok) {
            throw IOException(when (conn.responseCode) {
                401 -> { dropIf(c, key); "연결이 끊겼어요. 설정에서 '이 폰 연결'을 다시 눌러 주세요" }
                429 -> "잠시 뒤 다시 보내 주세요 (요청이 잦아요)"
                else -> "HUBIT 응답 ${conn.responseCode} ${err(s).ifBlank { s.take(120) }}"
            })
        }
        val link = JSONObject(s).optString("url").let { if (it.startsWith(url(c))) it else url(c) }
        Prefs.set(c, "hubit_sent_${m.id}", link)
        clearBody(c, m)
        return link
    }

    /** HUBIT 이 받았으면 녹취 본문은 폰에서 지운다 (제목·날짜·HUBIT 링크만 남김) */
    fun clearBody(c: Context, m: Meeting) {
        m.lines.clear(); m.utts = null; m.minutes = ""; m.chat.clear(); m.questions.clear(); m.mapping.clear(); m.refs.clear()
        m.note = "HUBIT으로 보냈어요. 내용은 HUBIT에서 볼 수 있어요"
        MeetingStore.save(c, m)
    }

    /** 자동 보내기: 켜져 있고 아직 안 보낸 회의만. 결과를 알림으로 알려 준다(누르면 HUBIT 에서 열림). */
    fun autoSend(c: Context, m: Meeting) {
        if (!auto(c) || !ready(c) || sentUrl(c, m.id).isNotEmpty()) return
        if (m.lines.isEmpty() && m.utts.isNullOrEmpty()) return
        try {
            val link = send(c, m)
            notify(c, m, "HUBIT으로 보냈어요", "${m.name} — 눌러서 HUBIT에서 회의록 만들기", link)
            onSent?.invoke(m.id, link)
        } catch (e: Exception) {
            notify(c, m, "HUBIT으로 못 보냈어요", "${m.name} — ${e.message?.take(80)} (앱에서 다시 보내기)", null)
        }
    }

    private fun notify(c: Context, m: Meeting, title: String, text: String, link: String?) {
        try {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH, "HUBIT 보내기", NotificationManager.IMPORTANCE_DEFAULT))
            val intent = if (link != null) Intent(c, HubitLauncher::class.java).setData(Uri.parse(link))
            else Intent(c, MainActivity::class.java).putExtra("meetingId", m.id).putExtra("tab", 0)
            val pi = PendingIntent.getActivity(c, (m.id % 100000).toInt() * 10 + 7, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify((m.id % 100000).toInt() + 77, android.app.Notification.Builder(c, CH)
                .setSmallIcon(android.R.drawable.ic_menu_upload).setContentTitle(title).setContentText(text)
                .setStyle(android.app.Notification.BigTextStyle().bigText(text))
                .setVisibility(android.app.Notification.VISIBILITY_PRIVATE)
                .setContentIntent(pi).setAutoCancel(true).build())
        } catch (_: Exception) {}
    }
}
