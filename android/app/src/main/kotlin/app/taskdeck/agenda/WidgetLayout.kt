package app.taskdeck.agenda

/** Pixel heights from the widget's actual resources, including padding and row margins. */
internal data class WidgetHeights(
    val header: Int,
    val singleLineRow: Int,
    val doubleLineRow: Int,
    val empty: Int,
    val footer: Int,
)

internal data class WidgetFit(val rows: Int, val titleLines: Int, val footer: Boolean)

internal fun fitWidget(
    height: Int,
    narrow: Boolean,
    taskCount: Int,
    importantStatus: Boolean,
    sizes: WidgetHeights,
): WidgetFit {
    val available = (height - sizes.header).coerceAtLeast(0)
    val twoLines = narrow && taskCount > 0 &&
        available >= sizes.doubleLineRow + if (importantStatus) sizes.footer else 0
    val rowHeight = if (twoLines) sizes.doubleLineRow else sizes.singleLineRow
    val rowLimit = if (narrow) 1 else 6
    val rows = minOf(taskCount, rowLimit, available / rowHeight)
    val body = if (rows == 0) sizes.empty else rows * rowHeight
    return WidgetFit(rows, if (twoLines) 2 else 1, available >= body + sizes.footer)
}
