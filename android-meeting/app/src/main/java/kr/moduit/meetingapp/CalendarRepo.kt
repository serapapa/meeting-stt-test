package kr.moduit.meetingapp

import android.content.Context
import android.provider.CalendarContract
import java.util.Calendar

/** 폰 캘린더(구글 캘린더 동기화분)에서 하루치 일정을 읽는다. */
object CalendarRepo {
    data class Event(
        val id: Long, val title: String, val begin: Long, val end: Long, val allDay: Boolean,
        val location: String, val memo: String, val attendees: List<String>
    )

    fun day(ctx: Context, offsetDays: Int): List<Event> {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_MONTH, offsetDays)
        }
        val start = cal.timeInMillis
        val end = start + 24L * 3600 * 1000
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().let {
            android.content.ContentUris.appendId(it, start); android.content.ContentUris.appendId(it, end); it.build()
        }
        val proj = arrayOf(
            CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DESCRIPTION, CalendarContract.Instances.VISIBLE
        )
        val out = ArrayList<Event>()
        ctx.contentResolver.query(uri, proj, null, null, CalendarContract.Instances.BEGIN + " ASC")?.use { c ->
            while (c.moveToNext()) {
                if (c.getInt(7) == 0) continue
                val allDay = c.getInt(4) == 1
                val title = c.getString(1).orEmpty()
                // 할 일 블록([c] 완료 표시, 밤 할 일 등)도 보이지만, 종일 일정은 회의가 아닐 가능성이 커서 뒤로 보낸다
                out.add(Event(c.getLong(0), title, c.getLong(2), c.getLong(3), allDay,
                    c.getString(5).orEmpty(), c.getString(6).orEmpty(), emptyList()))
            }
        }
        return out.sortedWith(compareBy({ it.allDay }, { it.begin })).map { it.copy(attendees = attendees(ctx, it.id)) }
    }

    private fun attendees(ctx: Context, eventId: Long): List<String> {
        val list = ArrayList<String>()
        try {
            ctx.contentResolver.query(
                CalendarContract.Attendees.CONTENT_URI,
                arrayOf(CalendarContract.Attendees.ATTENDEE_NAME, CalendarContract.Attendees.ATTENDEE_EMAIL),
                CalendarContract.Attendees.EVENT_ID + "=?", arrayOf(eventId.toString()), null
            )?.use { c ->
                while (c.moveToNext()) {
                    val n = c.getString(0).orEmpty().ifBlank { c.getString(1).orEmpty().substringBefore('@') }
                    if (n.isNotBlank()) list.add(n)
                }
            }
        } catch (_: Exception) {}
        return list
    }
}
