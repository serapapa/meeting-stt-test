package kr.moduit.meetingapp

import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 볼트(깃허브 비공개 저장소) 읽기·쓰기. */
class GitHub(private val token: String, private val repo: String) {

    private fun open(url: String, method: String = "GET", accept: String = "application/vnd.github+json"): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15000
        c.readTimeout = 60000
        c.instanceFollowRedirects = false
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", accept)
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        return c
    }

    private fun readBody(c: HttpURLConnection): String {
        val ok = c.responseCode in 200..299
        val s = (if (ok) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
        if (!ok) throw IOException("깃허브 응답 ${c.responseCode}: ${s.take(200)}")
        return s
    }

    /** 색인 릴리스 파일의 갱신 시각과 다운로드 주소. */
    fun indexAsset(): Pair<String, String> {
        val j = JSONObject(readBody(open("https://api.github.com/repos/$repo/releases/tags/meeting-index")))
        val assets = j.getJSONArray("assets")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.getString("name") == "meeting-index.json.gz") return a.getString("updated_at") to a.getString("url")
        }
        throw IOException("색인 파일이 아직 없습니다")
    }

    fun download(assetApiUrl: String, dest: File) {
        val c = open(assetApiUrl, accept = "application/octet-stream")
        var conn = c
        if (c.responseCode in 300..399) {
            val loc = c.getHeaderField("Location")
            conn = URL(loc).openConnection() as HttpURLConnection // 저장소 밖 주소로는 토큰을 보내지 않음
            conn.connectTimeout = 15000; conn.readTimeout = 120000
        }
        if (conn.responseCode !in 200..299) throw IOException("색인 내려받기 실패 ${conn.responseCode}")
        val tmp = File(dest.path + ".part")
        conn.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
        tmp.renameTo(dest)
    }

    private fun enc(path: String) = path.split("/").joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    /** 새 파일 만들기 (같은 이름이 있으면 덮어쓰지 않고 이름 끝에 시각을 붙임). */
    fun createFile(path: String, content: String, message: String): String {
        var p = path
        val exists = try { open("https://api.github.com/repos/$repo/contents/${enc(p)}").responseCode == 200 } catch (_: Exception) { false }
        if (exists) p = p.removeSuffix(".md") + "_" + (System.currentTimeMillis() / 1000 % 100000) + ".md"
        val c = open("https://api.github.com/repos/$repo/contents/${enc(p)}", "PUT")
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        val body = JSONObject()
            .put("message", message)
            .put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        readBody(c)
        return p
    }
}
