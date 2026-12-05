package kr.moduit.meetingapp

import org.junit.Assert.assertEquals
import org.junit.Test

class ImportTest {
    @Test fun parsesSamsungBlocks() {
        val p = Import.parse("기술협상 6차\n\n화자 1 00:12\n네 그럼 시작하겠습니다\n\n화자 2 (01:05)\n네 그 부분은\n지난번에 말씀드린 대로요\n\n화자 1 1:02:10\n좋습니다\n")!!
        assertEquals(3, p.utts.size); assertEquals(2, p.speakers)
        assertEquals("네 그 부분은 지난번에 말씀드린 대로요", p.utts[1].text)
        assertEquals(3730000L, p.utts[2].ms); assertEquals("기술협상 6차", p.title)
    }
    @Test fun parsesInline() {
        val p = Import.parse("화자 1: 안녕하세요\n화자 2: 반갑습니다\n화자 2: 시작하죠")!!
        assertEquals(2, p.utts.size); assertEquals("반갑습니다 시작하죠", p.utts[1].text)
    }
}

class WordTest {
    @org.junit.Test fun buildsDocx() {
        val md = "---\ntype: 회의록\n---\n\n# EAMS 기술협상 6차 회의록 — 시험\n\n> **회의일시** 2026-12-02(수) 10:00~11:30\n> **참석자** EAMS 현업 : 최영민 차장\n\n## M-EMS-0601 무엇을 정합니까?\n- [수행사 : 유인우 부장] 질문입니다.\n- **[EAMS 현업 : 최영민 차장] 결론입니다.**\n\n## 첨부 — 현업 후속 조치\n1. 자료 수령 필요\n\n## 첨부 — 수행사 후속 조치\n1. 송부 예정\n"
        val xml = Word.documentXml(md)
        org.junit.Assert.assertTrue(xml.contains("FF0000")); org.junit.Assert.assertTrue(xml.contains("<w:tbl>"))
        val f = Word.build(java.io.File(System.getProperty("java.io.tmpdir"), "wt"), "t.docx", md)
        java.util.zip.ZipFile(f).use { z -> org.junit.Assert.assertNotNull(z.getEntry("word/document.xml")) }
        org.junit.Assert.assertTrue(Word.checks(md).all { it.first })
    }
}
