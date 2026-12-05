package kr.moduit.meetingapp

import android.Manifest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** 화면을 실제로 띄워 보고 오류가 나는지 확인한다 (폰 없이 빌드 서버에서). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LaunchTest {

    private fun call(a: MainActivity, name: String, vararg args: Any?) {
        val m = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }
        m.isAccessible = true
        m.invoke(a, *args)
        ShadowLooper.idleMainLooper()
    }

    private fun run() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CALENDAR)
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        ShadowLooper.idleMainLooper()
        call(a, "showSettings")
        call(a, "showHome")
        call(a, "showSetup", CalendarRepo.Event(1, "EAMS 시험", 0, 3600000, false, "본점", "안건\n- 하나", listOf("최영민")))
        // 회의 화면 (인식기는 띄우지 않고 화면만)
        listOf("isNew", "inMeeting").forEach { f -> MainActivity::class.java.getDeclaredField(f).apply { isAccessible = true; setBoolean(a, true) } }
        call(a, "buildMeetingViews"); call(a, "layoutMeeting"); call(a, "renderAll")
        // 검색 추천을 눌러 내장 구글 검색 띄우기
        val terms = MainActivity::class.java.getDeclaredField("terms").apply { isAccessible = true }.get(a) as java.util.ArrayList<Any>
        val t = MainActivity.Term("부하 테스트 기준", "load test concurrent users TPS", "동시 사용자 기준 논의")
        terms.add(t)
        MainActivity::class.java.getDeclaredField("selectedWeb").apply { isAccessible = true }.set(a, t)
        call(a, "renderCards"); call(a, "renderDetail")
        MainActivity::class.java.getDeclaredField("selectedWeb").apply { isAccessible = true }.set(a, null)
        call(a, "renderDetail")
        call(a, "showEndNew")
        call(a, "showMinutes")
        @Suppress("UNCHECKED_CAST")
        val lines = MainActivity::class.java.getDeclaredField("lines").apply { isAccessible = true }.get(a) as java.util.ArrayList<MainActivity.Line>
        lines.add(MainActivity.Line(5000, "성능 테스트 범위를 정하죠", false, longArrayOf(1000, 2000, 3000)))
        call(a, "showMinutes")
        call(a, "showHome")
    }

    @Test @Config(qualifiers = "w900dp-h700dp-land-night") fun unfoldedDark() = run()
    @Test @Config(qualifiers = "w900dp-h700dp-land-notnight") fun unfoldedLight() = run()
    @Test @Config(qualifiers = "w700dp-h900dp-port-night") fun unfoldedPortrait() = run()
    @Test @Config(qualifiers = "w380dp-h800dp-port-notnight") fun cover() = run()
}
