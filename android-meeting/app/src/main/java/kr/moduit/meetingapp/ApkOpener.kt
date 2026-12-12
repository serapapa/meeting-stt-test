package kr.moduit.meetingapp

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle

/**
 * HUBIT 화면의 '설치 파일 받기'(hubit://update) → 크롬 일반 창으로 설치 파일 주소를 연다.
 * HUBIT 앱 화면(크롬 TWA) 안에서는 apk 내려받기 확인 창이 안 떠서 받을 수 없기 때문.
 * 크롬은 HUBIT 앱과 로그인을 같이 쓰므로 바로 받아진다. 주소는 빌드 때 넣은 HUBIT 주소만 쓴다.
 */
class ApkOpener : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val base = Hubit.url(this)
        if (base.startsWith("https://")) {
            val view = Intent(Intent.ACTION_VIEW, Uri.parse("$base/api/app/apk")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { startActivity(Intent(view).setPackage("com.android.chrome")) }
            catch (_: ActivityNotFoundException) {
                try { startActivity(Intent.createChooser(view, "설치 파일을 받을 브라우저")) } catch (_: Exception) {}
            }
        }
        finish()
    }
}
