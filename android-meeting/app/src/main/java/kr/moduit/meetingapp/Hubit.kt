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
    const val URL_KEY = "hubit_url"
    const val TOKEN_KEY = "hubit_key"
    const val AUTO_KEY = "hubit_auto"
    private const val CH = "hubit_sent"
    /** 클로드 호출에 쓰는 HUBIT 주소 (aiKey 를 부를 때 채움) */
    @Volatile var base = ""

    /** 클로드 호출용 키: HUBIT 과 연결돼 있으면 연결 키, 아니면 "" (자료 추천·화자 추천이 꺼짐) */
    fun aiKey(c: Context): String { if (!ready(c)) return ""; base = url(c); return token(c) }

    /** 연결 확인: "라이언 · 공간 이름" */
    fun check(c: Context): String {
        if (!ready(c)) throw IOException("HUBIT 주소와 연결 키가 없어요. HUBIT에서 '녹음 시작'을 누르면 연결돼요")
        val conn = URL("${url(c)}/api/app/me").openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 20000; conn.instanceFollowRedirects = false
        conn.setRequestProperty("Authorization", "Bearer ${token(c)}")
        if (conn.responseCode == 401) throw IOException("연결 키가 꺼졌어요. HUBIT에서 '녹음 시작'을 다시 누르면 새로 연결돼요")
        if (conn.responseCode !in 200..299) throw IOException("HUBIT 응답 ${conn.responseCode}")
        val j = JSONObject(conn.inputStream.bufferedReader().readText())
        return "${j.optString("user")} · ${j.optString("archive")}"
    }

    /** HUBIT 주소: 설정에서 바꾼 값, 없으면 앱에 기본으로 넣어 만든 주소 (빌드할 때 GitHub 변수 HUBIT_URL) */
    fun url(c: Context) = Prefs.get(c, URL_KEY).trim().ifEmpty { BuildConfig.HUBIT_URL }.trimEnd('/').removeSuffix("/api/intake").trimEnd('/')
    /** 자동으로 보낸 뒤 (회의 id, HUBIT 에서 열 주소) — 화면이 보고 있으면 바로 연다 */
    @Volatile var onSent: ((Long, String) -> Unit)? = null

    /** 회의 중 자료 추천 색인을 HUBIT 에서 받는다. 새로 받았으면 새 표시(etag), 그대로면 null */
    fun downloadIndex(c: Context, dest: java.io.File, etag: String): String? {
        if (!ready(c)) throw IOException("HUBIT과 연결 전이에요")
        val conn = URL("${url(c)}/api/app/index").openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 120000; conn.instanceFollowRedirects = false
        conn.setRequestProperty("Authorization", "Bearer ${token(c)}")
        if (etag.isNotEmpty()) conn.setRequestProperty("If-None-Match", etag)
        if (conn.responseCode == 304) return null
        if (conn.responseCode !in 200..299) throw IOException("HUBIT 응답 ${conn.responseCode}")
        conn.inputStream.use { inp -> dest.outputStream().use { inp.copyTo(it) } }
        return conn.getHeaderField("ETag") ?: System.currentTimeMillis().toString()
    }
    fun token(c: Context) = Prefs.get(c, TOKEN_KEY).trim()
    fun ready(c: Context) = url(c).startsWith("https://") && token(c).startsWith("hbt_")
    fun auto(c: Context) = Prefs.get(c, AUTO_KEY, "1") == "1"
    /** 이미 보낸 회의면 HUBIT 에서 열 주소 */
    fun sentUrl(c: Context, id: Long) = Prefs.get(c, "hubit_sent_$id")

    /** 'https://주소:8443 hbt_…' 처럼 주소와 키를 한 번에 붙여 넣어도 나눠 준다. */
    fun splitPaste(s: String): Pair<String, String>? {
        val u = Regex("https://\\S+").find(s)?.value?.trimEnd('/', ',') ?: return null
        val k = Regex("hbt_[\\w-]{20,}").find(s)?.value ?: return null
        return u to k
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
        if (!ready(c)) throw IOException("설정에 HUBIT 주소와 연결 키를 넣어 주세요")
        val conn = URL("${url(c)}/api/intake").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"; conn.connectTimeout = 15000; conn.readTimeout = 60000
        conn.instanceFollowRedirects = false; conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer ${token(c)}")
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        val body = JSONObject().put("text", Processor.transcriptMd(m)).put("title", m.name).put("memo", memo(m))
            .put("source", "회의 비서 앱").put("agenda", JSONArray(m.agenda))
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val ok = conn.responseCode in 200..299
        val s = (if (ok) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
        if (!ok) {
            val msg = try { JSONObject(s).optString("error") } catch (_: Exception) { "" }
            throw IOException(when (conn.responseCode) {
                401 -> { Prefs.set(c, TOKEN_KEY, ""); "연결이 끊겼어요. HUBIT에서 '녹음 시작'을 한 번 누르면 다시 연결돼요" }
                429 -> "잠시 뒤 다시 보내 주세요 (요청이 잦아요)"
                else -> "HUBIT 응답 ${conn.responseCode} ${msg.ifBlank { s.take(120) }}"
            })
        }
        val link = JSONObject(s).optString("url").ifBlank { url(c) }
        Prefs.set(c, "hubit_sent_${m.id}", link)
        return link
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
                .setContentIntent(pi).setAutoCancel(true).build())
        } catch (_: Exception) {}
    }
}
