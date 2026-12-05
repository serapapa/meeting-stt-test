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
        val m = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size && !it.isSynthetic }
        m.isAccessible = true
        m.invoke(a, *args)
        ShadowLooper.idleMainLooper()
    }

    private fun run() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CALENDAR)
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        ShadowLooper.idleMainLooper()
        call(a, "showSettings")
        call(a, "showHome", null, 0)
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
        // 회의 종료 → 기록 저장·전환 시작 → (신규 회의라) 정보 입력 화면
        @Suppress("UNCHECKED_CAST")
        val lines = MainActivity::class.java.getDeclaredField("lines").apply { isAccessible = true }.get(a) as java.util.ArrayList<MainActivity.Line>
        lines.add(MainActivity.Line(5000, "성능 테스트 범위를 정하죠", false, longArrayOf(1000, 2000, 3000)))
        call(a, "endMeeting")
        Thread.sleep(300); ShadowLooper.idleMainLooper()
        // 화자 구분·회의록이 있는 회의를 만들어 세 탭 모두 띄워 보기
        val m = Meeting(1_700_000_000_000L).apply {
            name = "EAMS 시험"; participants = "최영민 과장\n김근수 과장"; status = "done"; minutes = "# 2026.12.05 시험 — 회의록\n**1) 무엇을 정했나?**"
            this.lines.add(MainActivity.Line(1000, "안녕하세요 시작하죠", false, longArrayOf(500, 800)))
            utts = arrayListOf(Speakers.Utt(500, 0, "안녕하세요 시작하죠"), Speakers.Utt(3000, 1, "네 좋습니다"))
            names[0] = "유인우 부장"
            refs.add(Meeting.Ref("web", "부하 테스트", "load test", "https://www.google.com", false))
        }
        MeetingStore.save(a, m)
        for (tab in 0..2) call(a, "showHome", m.id, tab)
        m.status = "converting"; MeetingStore.save(a, m)
        call(a, "showHome", m.id, 0)
        m.status = "writing"; MeetingStore.save(a, m)
        call(a, "showHome", m.id, 1)
        call(a, "showCalendar")
        call(a, "showHome", null, 0)
    }

    @Test @Config(qualifiers = "w900dp-h700dp-land-night") fun unfoldedDark() = run()
    @Test @Config(qualifiers = "w900dp-h700dp-land-notnight") fun unfoldedLight() = run()
    @Test @Config(qualifiers = "w700dp-h900dp-port-night") fun unfoldedPortrait() = run()
    @Test @Config(qualifiers = "w380dp-h800dp-port-notnight") fun cover() = run()
}
