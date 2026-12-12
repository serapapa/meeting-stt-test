package kr.moduit.meetingapp

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.google.androidbrowserhelper.trusted.TwaLauncher

/**
 * 앱 아이콘을 누르면 여기: HUBIT 화면을 주소창 없이(크롬 TWA) 연다.
 * 녹음은 HUBIT 의 '녹음 시작'이 hubit://record 로 MainActivity 를 부른다.
 * HUBIT 주소가 아직 없으면 설정 화면부터.
 */
class HubitLauncher : Activity() {
    private var launcher: TwaLauncher? = null
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val base = Hubit.url(this)
        if (!base.startsWith("https://")) {
            startActivity(Intent(this, MainActivity::class.java).putExtra("setup", true)); finish(); return
        }
        launcher = TwaLauncher(this)
        launcher?.launch(target(base, intent?.data))
        launched = true
    }

    /** 알림에서 온 HUBIT 주소(#/new-meeting/…)는 그 화면으로, 아니면 첫 화면. ?src=app 으로 앱 안임을 알린다. */
    private fun target(base: String, d: Uri?): Uri {
        val frag = d?.takeIf { it.toString().startsWith(base) }?.fragment
        return Uri.parse("$base/?src=app&cap=update" + if (frag.isNullOrEmpty()) "" else "#$frag")   // cap=update: hubit://update 를 아는 앱
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val base = Hubit.url(this)
        if (base.startsWith("https://")) launcher?.launch(target(base, intent.data))
    }

    // HUBIT 화면에서 뒤로 나오면 이 빈 화면도 닫는다
    override fun onRestart() { super.onRestart(); if (launched) finish() }

    override fun onDestroy() { launcher?.destroy(); super.onDestroy() }

    companion object {
        fun open(a: Activity, url: String?) {
            a.startActivity(Intent(a, HubitLauncher::class.java).apply { if (!url.isNullOrBlank()) data = Uri.parse(url) })
        }
    }
}
