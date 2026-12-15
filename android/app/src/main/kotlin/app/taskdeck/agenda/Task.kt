package app.taskdeck.agenda

import android.content.Context
import android.text.format.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

sealed class Deadline {
    abstract fun json(): Any

    data class Day(val date: LocalDate) : Deadline() {
        override fun json(): JSONObject = JSONObject().put("kind", "date").put("date", date.toString())
    }

    data class Moment(val at: Instant, val zone: ZoneId) : Deadline() {
        override fun json(): JSONObject = JSONObject().put("kind", "time").put("at", at.toString()).put("zone", zone.id)
    }

    companion object {
        fun read(value: JSONObject?): Deadline? = when (value?.optString("kind")) {
            "date" -> Day(LocalDate.parse(value.getString("date")))
            "time" -> Moment(Instant.parse(value.getString("at")), ZoneId.of(value.getString("zone")))
            else -> null
        }
    }
}

data class AgendaTask(val id: String, val fields: JSONObject, val revision: Int, val source: String) {
    val title: String get() = fields.getString("title")
    val notes: String get() = fields.optString("notes")
    val done: Boolean get() = fields.optBoolean("done")
    val due: Deadline? get() = Deadline.read(fields.optJSONObject("due"))

    companion object {
        fun read(item: JSONObject) = AgendaTask(
            item.getString("id"), item, item.getInt("revision"), item.getString("source")
        )
    }
}

fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

fun fields(title: String, notes: String, due: Deadline?, done: Boolean): JSONObject =
    JSONObject().put("title", title).put("notes", notes)
        .put("due", due?.json() ?: JSONObject.NULL).put("done", done)

fun addTask(values: JSONObject): JSONObject =
    JSONObject().put("kind", "add").put("source", "manual")
        .put("id", UUID.randomUUID().toString()).put("task", values)

fun updateTask(task: AgendaTask, patch: JSONObject): JSONObject =
    JSONObject().put("kind", "update").put("id", task.id)
        .put("revision", task.revision).put("patch", patch)

fun merge(base: JSONObject, patch: JSONObject): JSONObject =
    JSONObject(base.toString()).apply { patch.keys().forEach { put(it, patch.get(it)) } }

enum class Section(val label: String) {
    OVERDUE("Overdue"), TODAY("Today"), UPCOMING("Upcoming"), UNDATED("Undated"), COMPLETED("Completed")
}

class AgendaClock(
    val zone: ZoneId = ZoneId.systemDefault(),
    private val now: Instant = Instant.now(),
) {
    private val today = now.atZone(zone).toLocalDate()

    fun section(task: AgendaTask): Section {
        if (task.done) return Section.COMPLETED
        return when (val due = task.due) {
            null -> Section.UNDATED
            is Deadline.Day -> when {
                due.date < today -> Section.OVERDUE
                due.date == today -> Section.TODAY
                else -> Section.UPCOMING
            }
            is Deadline.Moment -> when {
                due.at <= now -> Section.OVERDUE
                due.at.atZone(zone).toLocalDate() == today -> Section.TODAY
                else -> Section.UPCOMING
            }
        }
    }

    fun sort(tasks: List<AgendaTask>): List<AgendaTask> =
        tasks.sortedWith(compareBy({ section(it).ordinal }, { sortTime(it.due) }, { it.title.lowercase(Locale.ROOT) }))

    private fun sortTime(due: Deadline?): Instant = when (due) {
        null -> Instant.MAX
        is Deadline.Day -> due.date.plusDays(1).atStartOfDay(zone).toInstant().minusNanos(1)
        is Deadline.Moment -> due.at
    }

    fun panelLabel(context: Context, due: Deadline?, section: Section? = null): String {
        if (due == null) return "No date"
        val date = localDate(due)
        val absolute = absoluteDate(date)
        val day = when {
            section == Section.OVERDUE -> "Overdue · " + absolute
            section != null && date == today -> "Today"
            section != null && date == today.plusDays(1) -> "Tomorrow, " + absolute
            else -> absolute
        }
        return day + timeSuffix(context, due)
    }

    fun widgetLabel(context: Context, due: Deadline?): String = if (due == null) "No deadline"
        else absoluteDate(localDate(due)) + timeSuffix(context, due)

    private fun localDate(due: Deadline): LocalDate = when (due) {
        is Deadline.Day -> due.date
        is Deadline.Moment -> due.at.atZone(zone).toLocalDate()
    }

    private fun absoluteDate(date: LocalDate): String = DateTimeFormatter
        .ofPattern(if (date.year == today.year) "EEE d MMM" else "EEE d MMM uuuu", Locale.getDefault())
        .format(date)

    private fun timeSuffix(context: Context, due: Deadline): String =
        if (due is Deadline.Moment) " · " + DateFormat.getTimeFormat(context).format(Date.from(due.at)) else ""

    fun label(context: Context, due: Deadline?, compact: Boolean = false): String {
        val date = when (due) {
            null -> return "No deadline"
            is Deadline.Day -> due.date
            is Deadline.Moment -> due.at.atZone(zone).toLocalDate()
        }
        val formatter = if (compact) {
            DateTimeFormatter.ofPattern(if (date.year == today.year) "MMM d" else "MMM d, uuuu", Locale.getDefault())
        } else DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(Locale.getDefault())
        val dateText = formatter.format(date)
        if (due !is Deadline.Moment) return dateText
        return dateText + " · " + DateFormat.getTimeFormat(context).format(Date.from(due.at))
    }
}
