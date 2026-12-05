package kr.moduit.meetingapp

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 다듬은 회의록(마크다운)을 성과관리 회의록 모양의 워드(.docx)로 만든다.
 * - 머리 부분(회의일시·장소·참석자)은 표로, 안건(M-EMS-…)은 굵은 제목으로
 * - 결론(굵게 쓴 문장)은 빨간 굵은 글자로, 글꼴은 맑은 고딕
 * 라이언의 성과관리 양식 파일을 받으면 그 양식에 맞춰 바꿀 수 있게 한 곳에 모았다.
 */
object Word {
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun run(t: String, bold: Boolean = false, red: Boolean = false, size: Int = 20): String =
        "<w:r><w:rPr><w:rFonts w:ascii=\"맑은 고딕\" w:hAnsi=\"맑은 고딕\" w:eastAsia=\"맑은 고딕\"/>" +
            (if (bold) "<w:b/>" else "") + (if (red) "<w:color w:val=\"FF0000\"/>" else "") +
            "<w:sz w:val=\"$size\"/><w:szCs w:val=\"$size\"/></w:rPr><w:t xml:space=\"preserve\">${esc(t)}</w:t></w:r>"

    /** **굵게** 부분은 결론 → 빨간 굵은 글자 */
    private fun runs(line: String, size: Int = 20, allBold: Boolean = false): String {
        val sb = StringBuilder(); var bold = false
        for (part in line.split("**")) { if (part.isNotEmpty()) sb.append(run(part, bold || allBold, bold, size)); bold = !bold }
        return sb.toString()
    }

    private fun para(inner: String, center: Boolean = false, before: Int = 0, after: Int = 60, indent: Int = 0) =
        "<w:p><w:pPr>" + (if (center) "<w:jc w:val=\"center\"/>" else "") +
            "<w:spacing w:before=\"$before\" w:after=\"$after\"/>" + (if (indent > 0) "<w:ind w:left=\"$indent\" w:hanging=\"200\"/>" else "") +
            "</w:pPr>$inner</w:p>"

    private fun cell(inner: String, w: Int, shade: Boolean) =
        "<w:tc><w:tcPr><w:tcW w:w=\"$w\" w:type=\"dxa\"/>" + (if (shade) "<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"E7ECF5\"/>" else "") +
            "</w:tcPr>$inner</w:tc>"

    fun documentXml(md: String): String {
        val body = StringBuilder()
        var lines = md.lines()
        if (lines.firstOrNull()?.trim() == "---") { val end = lines.drop(1).indexOfFirst { it.trim() == "---" }; if (end >= 0) lines = lines.drop(end + 2) }
        val head = ArrayList<Pair<String, String>>()
        fun flushHead() {
            if (head.isEmpty()) return
            body.append("<w:tbl><w:tblPr><w:tblW w:w=\"9600\" w:type=\"dxa\"/><w:tblBorders>")
            listOf("top", "left", "bottom", "right", "insideH", "insideV").forEach { body.append("<w:$it w:val=\"single\" w:sz=\"4\" w:color=\"999999\"/>") }
            body.append("</w:tblBorders></w:tblPr>")
            head.forEach { (k, v) -> body.append("<w:tr>").append(cell(para(run(k, true), true, 40, 40), 1800, true)).append(cell(para(runs(v), false, 40, 40), 7800, false)).append("</w:tr>") }
            body.append("</w:tbl>"); body.append(para("")); head.clear()
        }
        for (raw in lines) {
            val l = raw.trimEnd()
            when {
                l.isBlank() -> { flushHead() }
                l.startsWith(">") -> {
                    val t = l.removePrefix(">").trim()
                    val m = Regex("^\\*\\*(.+?)\\*\\*\\s*(.*)$").find(t)
                    if (m != null) head.add(m.groupValues[1] to m.groupValues[2]) else if (head.isNotEmpty()) head[head.size - 1] = head.last().first to (head.last().second + " " + t) else head.add("" to t)
                }
                l.startsWith("# ") -> { flushHead(); body.append(para(runs(l.removePrefix("# "), 32, true), true, 0, 200)) }
                l.startsWith("## ") || l.startsWith("### ") -> { flushHead(); body.append(para(runs(l.trimStart('#', ' '), 22, true), false, 200, 80)) }
                l.trim() == "---" -> {}
                l.trimStart().startsWith("- ") || l.trimStart().startsWith("* ") -> body.append(para(run("• ") + runs(l.trimStart().drop(2)), indent = 300))
                else -> body.append(para(runs(l.trim())))
            }
        }
        flushHead()
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
            "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>$body" +
            "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"1134\" w:right=\"1134\" w:bottom=\"1134\" w:left=\"1134\" w:header=\"567\" w:footer=\"567\" w:gutter=\"0\"/></w:sectPr></w:body></w:document>"
    }

    fun build(dir: File, name: String, md: String): File {
        dir.mkdirs()
        val f = File(dir, name)
        ZipOutputStream(f.outputStream()).use { z ->
            fun put(path: String, text: String) { z.putNextEntry(ZipEntry(path)); z.write(text.toByteArray(Charsets.UTF_8)); z.closeEntry() }
            put("[Content_Types].xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>")
            put("_rels/.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>")
            put("word/document.xml", documentXml(md))
        }
        return f
    }

    /** 규칙 점검 (만들기 전에 보여 줌). */
    fun checks(md: String): List<Pair<Boolean, String>> {
        val body = md.substringAfter("\n# ", md)
        val time = Regex("(\\d{2}):(\\d{2})\\s*~\\s*(\\d{2}):(\\d{2})").find(md)
        val att = md.substringAfter("첨부", "")
        return listOf(
            (time != null && listOf(time.groupValues[2], time.groupValues[4]).all { it == "00" || it == "30" }) to "회의일시 30분 단위",
            Regex("M-EMS-\\d{4}").containsMatchIn(md) to "안건마다 회의록ID(M-EMS-○○○○)",
            Regex("M-EMS-\\d{4}[^\\n]*\\?").containsMatchIn(md) to "안건 제목 질문형",
            (md.contains("현업 후속") && md.contains("수행사 후속")) to "첨부: 현업·수행사 후속 조치 나눔",
            (att.isNotEmpty() && Regex("(필요|예정|확정|수령 필요)(\\s*\\(솔루션사\\))?\\s*$", RegexOption.MULTILINE).containsMatchIn(att)) to "첨부 끝말(필요·예정·확정·수령 필요)",
            (!md.contains("고객사")) to "'고객사' 표현 없음",
            (!body.contains("[화자 확인 필요]")) to "화자 확인 필요 남은 곳 없음",
        )
    }
}
