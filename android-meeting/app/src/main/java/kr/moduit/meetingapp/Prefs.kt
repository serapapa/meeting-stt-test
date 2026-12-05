package kr.moduit.meetingapp

import android.content.Context

/** 기기 안에만 저장되는 설정값 (API 키, 깃허브 토큰, 회의 준비 내용). */
object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("meeting", Context.MODE_PRIVATE)
    fun get(c: Context, k: String, d: String = ""): String = sp(c).getString(k, d) ?: d
    fun set(c: Context, k: String, v: String) { sp(c).edit().putString(k, v).apply() }

    const val CLAUDE_KEY = "claude_key"
    const val GH_TOKEN = "gh_token"
    const val GH_REPO = "gh_repo"
    const val INDEX_STAMP = "index_stamp"
    const val LAST_SCOPE = "last_scope"

    fun repo(c: Context) = get(c, GH_REPO, "serapapa/ryan-archive")
}
