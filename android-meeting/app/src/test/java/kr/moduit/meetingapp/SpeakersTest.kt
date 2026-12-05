package kr.moduit.meetingapp

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeakersTest {
    @Test fun assignsWordsBySegmentTime() {
        val lines = listOf(
            MainActivity.Line(10000, "안녕하세요 성능 테스트 범위를 정하죠", false, longArrayOf(1000, 1500, 2000, 2500, 3000)),
            MainActivity.Line(20000, "네 동시 사용자 기준부터 보시죠", false, longArrayOf(6000, 6500, 7000, 7500, 8000)),
        )
        val segs = listOf(Speakers.Seg(0, 4000, 0), Speakers.Seg(4500, 9000, 1))
        val u = Speakers.assign(lines, segs)
        assertEquals(2, u.size)
        assertEquals(0, u[0].spk); assertEquals(1, u[1].spk)
        assertEquals("네 동시 사용자 기준부터 보시죠", u[1].text)
    }
}
