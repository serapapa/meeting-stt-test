package kr.moduit.meetingapp

import org.junit.Assert.assertEquals
import org.junit.Test

class MemoTest {
    @Test fun parsesLabels() {
        val p = Memo.parse("회의 비서 앱 시험용 일정\n프로젝트: EAMS\n안건\n- 무시\n안건:\n- 성능 테스트 범위와 동시 사용자 수\n- 인터페이스 대상 확정\n참석: 최영민 과장(현업), 전진영 이사(수행사 DB)")
        assertEquals("EAMS", p.project)
        assertEquals(listOf("성능 테스트 범위와 동시 사용자 수", "인터페이스 대상 확정"), p.agenda)
        assertEquals(listOf("최영민 과장(현업)", "전진영 이사(수행사 DB)"), p.people)
        assertEquals(null, p.name)
    }
}
