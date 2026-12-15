package app.taskdeck.agenda

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

internal enum class WidgetTone(val label: String) { INK("Ink"), CREAM("Cream") }

class AgendaWidget : AppWidgetProvider() {
    override fun onEnabled(context: Context) {
        Sync.schedule(context)
        Sync.refresh(context)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) =
        publish(context, manager, ids, force = true)

    override fun onAppWidgetOptionsChanged(
        context: Context, manager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle,
    ) = publish(context, manager, intArrayOf(appWidgetId), force = true)

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        appWidgetIds.forEach { published.remove(it) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            REFRESH -> Sync.refresh(context, force = true)
            COMPLETE -> {
                val id = intent.data?.lastPathSegment ?: return
                if (LocalStore.get(context).toggle(id, true)) Sync.edited(context)
            }
            Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> redraw(context)
            else -> super.onReceive(context, intent)
        }
    }

    companion object {
        private const val REFRESH = "app.taskdeck.agenda.REFRESH"
        private const val COMPLETE = "app.taskdeck.agenda.COMPLETE"
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        private val published = mutableMapOf<Int, List<Any?>>()

        fun redraw(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            publish(context, manager, manager.getAppWidgetIds(ComponentName(context, AgendaWidget::class.java)))
        }

        private fun open(context: Context, widget: Int, destination: String): PendingIntent {
            val uri = Uri.Builder().scheme("taskdeck").authority("widget").appendPath(widget.toString())
                .appendPath(destination).build()
            return PendingIntent.getActivity(context, 0, Intent(context, AgendaActivity::class.java)
                .setAction(Intent.ACTION_VIEW).setData(uri), FLAGS)
        }

        private fun action(context: Context, widget: Int, action: String, id: String): PendingIntent {
            val uri = Uri.Builder().scheme("taskdeck").authority("widget")
                .appendPath(widget.toString()).appendPath(id).build()
            return PendingIntent.getBroadcast(context, 0, Intent(context, AgendaWidget::class.java)
                .setAction(action).setData(uri), FLAGS)
        }

        private fun publish(context: Context, manager: AppWidgetManager, ids: IntArray, force: Boolean = false) {
            if (ids.isEmpty()) return
            val state = LocalStore.get(context).state()
            val connection = Connection(context)
            val clock = AgendaClock()
            val today = LocalDate.now(clock.zone)
            val open = clock.sort(state.tasks.filterNot { it.done })
            val tasks = open.filter { it.due != null }.ifEmpty { open }
            val snapshot = WidgetSnapshot(context, state, connection, clock, today, tasks, open)
            for (id in ids) {
                val options = manager.getAppWidgetOptions(id)
                @Suppress("DEPRECATION")
                val sizes = if (Build.VERSION.SDK_INT >= 31)
                    options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                        .orEmpty().distinct().take(12)
                else emptyList()
                val fallback = SizeF(
                    options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 160).toFloat(),
                    options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 166).toFloat(),
                )
                val key = snapshot.key + listOf(sizes, fallback)
                if (!force && published[id] == key) continue
                val view = if (Build.VERSION.SDK_INT >= 31 && sizes.isNotEmpty()) {
                    RemoteViews(sizes.associateWith { widget(context, id, snapshot, it) })
                } else widget(context, id, snapshot, fallback)
                manager.updateAppWidget(id, view)
                published[id] = key
            }
        }

        private fun widget(context: Context, id: Int, data: WidgetSnapshot, size: SizeF): RemoteViews {
            val small = size.width < 220f
            val height = (size.height * context.resources.displayMetrics.density).toInt()
            val layout = fitWidget(height, small, data.tasks.size, data.status != null, data.heights)
            val rows = data.tasks.take(layout.rows)
            val palette = data.palette
            val view = RemoteViews(context.packageName, R.layout.widget)
            view.setInt(R.id.widget_root, "setBackgroundResource", palette.panel)
            view.setTextViewText(R.id.widget_day, data.today.dayOfMonth.toString())
            view.setTextColor(R.id.widget_day, palette.ink)
            view.setTextViewText(R.id.widget_weekday, data.today.format(
                DateTimeFormatter.ofPattern("EEEE", Locale.getDefault())))
            view.setTextColor(R.id.widget_weekday, palette.ink)
            view.setTextViewText(R.id.widget_count, if (layout.footer) data.count else data.status ?: data.count)
            view.setTextColor(R.id.widget_count, palette.sub)
            view.setViewVisibility(R.id.widget_summary, if (small) View.GONE else View.VISIBLE)
            view.setContentDescription(R.id.widget_header,
                listOfNotNull(data.today.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.getDefault())),
                    data.count, data.status).joinToString(" · "))
            view.setOnClickPendingIntent(R.id.widget_header, open(context, id, "agenda"))

            view.setInt(R.id.widget_refresh, "setBackgroundResource", palette.refresh)
            view.setInt(R.id.widget_refresh, "setColorFilter", palette.ink)
            view.setOnClickPendingIntent(R.id.widget_refresh, action(context, id, REFRESH, "refresh"))
            view.setInt(R.id.widget_add, "setBackgroundResource", palette.add)
            view.setInt(R.id.widget_add, "setColorFilter", Color.WHITE)
            view.setOnClickPendingIntent(R.id.widget_add, open(context, id, "capture"))

            view.removeAllViews(R.id.widget_rows)
            for (task in rows) {
                val row = RemoteViews(context.packageName, R.layout.widget_row)
                val title = if (data.connection.hideTitles) "Hidden task" else task.title
                val overdue = data.clock.section(task) == Section.OVERDUE
                val due = data.clock.widgetLabel(context, task.due)
                row.setInt(R.id.widget_row_root, "setBackgroundResource", palette.row)
                row.setTextViewText(R.id.widget_title, title)
                row.setInt(R.id.widget_title, "setMaxLines", layout.titleLines)
                row.setTextColor(R.id.widget_title, palette.ink)
                row.setTextViewText(R.id.widget_due, if (overdue) "Overdue · " + due else due)
                row.setTextColor(R.id.widget_due, if (overdue) palette.overdue else palette.sub)
                row.setInt(R.id.widget_complete, "setBackgroundResource", palette.press)
                row.setInt(R.id.widget_complete, "setColorFilter", palette.ink)
                row.setContentDescription(R.id.widget_complete, "Complete " + title)
                row.setOnClickPendingIntent(R.id.widget_task, open(context, id, task.id))
                row.setOnClickPendingIntent(R.id.widget_complete, action(context, id, COMPLETE, task.id))
                view.addView(R.id.widget_rows, row)
            }

            view.setViewVisibility(R.id.widget_empty, if (rows.isEmpty()) View.VISIBLE else View.GONE)
            val hasHiddenRows = rows.isEmpty() && data.open.isNotEmpty()
            view.setTextViewText(R.id.widget_empty, if (hasHiddenRows) "Open Docket · " + data.open.size + " open" else data.emptyTitle)
            view.setTextColor(R.id.widget_empty, palette.ink)
            val entry = when {
                hasHiddenRows -> "agenda"
                data.connection.origin == null && data.state.tasks.isEmpty() -> "setup"
                else -> "new"
            }
            view.setOnClickPendingIntent(R.id.widget_empty, open(context, id, entry))

            val overflow = (data.open.size - rows.size).takeIf { it > 0 }?.let { "$it more" }
            val footer = if (layout.footer) listOfNotNull(overflow, data.status ?: data.synced).joinToString(" · ")
                else ""
            view.setTextViewText(R.id.widget_footer, footer)
            view.setTextColor(R.id.widget_footer, palette.sub)
            view.setViewVisibility(R.id.widget_footer, if (footer.isBlank()) View.GONE else View.VISIBLE)
            view.setOnClickPendingIntent(R.id.widget_footer, open(context, id, "agenda"))
            return view
        }
    }
}

private class WidgetSnapshot(
    context: Context,
    val state: AgendaState,
    val connection: Connection,
    val clock: AgendaClock,
    val today: LocalDate,
    val tasks: List<AgendaTask>,
    val open: List<AgendaTask>,
) {
    val heights = widgetHeights(context)
    val palette = WidgetPalette.forTone(connection.widgetTone, connection.widgetOpaque)
    private val lastTime = if (state.lastSynced == 0L) null
        else DateFormat.getTimeFormat(context).format(Date(state.lastSynced))
    val synced = lastTime?.let { "Synced " + it }
    val status = when {
        Sync.running -> "Syncing…"
        state.status == "conflict" -> "Review changes"
        state.status == "credentials" -> "Check connection"
        state.status == "offline" -> lastTime?.let { "Offline · saved " + it } ?: "Offline · cached list"
        state.pending > 0 && connection.origin != null -> "Waiting to sync"
        else -> null
    }
    val emptyTitle = when {
        state.tasks.isNotEmpty() -> "All done · Add task"
        connection.origin == null -> "Finish setup · Open settings"
        else -> "No open tasks · Add task"
    }
    val count = open.size.toString() + " open" + open.count { clock.section(it) == Section.OVERDUE }
        .takeIf { it > 0 }?.let { " · " + it + " overdue" }.orEmpty()
    val key = listOf(today, clock.zone, tasks.map { listOf(it.id, it.title, it.due, clock.section(it)) },
        count, synced, status, emptyTitle, connection.hideTitles, palette, Locale.getDefault(),
        context.resources.configuration.fontScale, DateFormat.is24HourFormat(context))
}

private fun widgetHeights(context: Context): WidgetHeights {
    val resources = context.resources
    fun px(id: Int) = resources.getDimensionPixelSize(id)
    val paint = Paint()
    fun lineHeight(id: Int, typeface: Typeface = Typeface.DEFAULT): Int {
        paint.textSize = resources.getDimension(id)
        paint.typeface = typeface
        val metrics = paint.fontMetricsInt
        return metrics.descent - metrics.ascent
    }

    val title = lineHeight(R.dimen.widget_title_size, Typeface.DEFAULT_BOLD)
    val due = lineHeight(R.dimen.widget_due_size)
    val touch = px(R.dimen.widget_touch_size)
    val rowPadding = px(R.dimen.widget_row_vertical_padding) * 2
    val gap = px(R.dimen.widget_row_gap)
    return WidgetHeights(
        header = px(R.dimen.widget_header_height) + px(R.dimen.widget_vertical_padding) * 2,
        singleLineRow = maxOf(touch, title + due + rowPadding) + gap,
        doubleLineRow = maxOf(touch, title * 2 + due + rowPadding) + gap,
        empty = maxOf(touch, lineHeight(R.dimen.widget_empty_size) * 2),
        footer = lineHeight(R.dimen.widget_footer_size) + px(R.dimen.widget_footer_top_padding),
    )
}

private data class WidgetPalette(
    val panel: Int, val row: Int, val add: Int, val refresh: Int, val press: Int,
    val ink: Int, val sub: Int, val overdue: Int,
) {
    companion object {
        fun forTone(tone: WidgetTone, opaque: Boolean): WidgetPalette = when (tone) {
            WidgetTone.INK -> WidgetPalette(
                if (opaque) R.drawable.widget_ink_solid else R.drawable.widget_ink,
                R.drawable.widget_ink_row, R.drawable.widget_ink_add, R.drawable.widget_ink_refresh,
                R.drawable.widget_ink_press, Color.rgb(255, 246, 236), Color.rgb(217, 198, 184),
                Color.rgb(255, 154, 140),
            )
            WidgetTone.CREAM -> WidgetPalette(
                if (opaque) R.drawable.widget_cream_solid else R.drawable.widget_cream,
                R.drawable.widget_cream_row, R.drawable.widget_cream_add, R.drawable.widget_cream_refresh,
                R.drawable.widget_cream_press, Color.rgb(22, 12, 10), Color.rgb(92, 75, 70),
                Color.rgb(176, 0, 0),
            )
        }
    }
}
