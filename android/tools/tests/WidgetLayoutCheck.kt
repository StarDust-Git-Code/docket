package app.taskdeck.agenda

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

fun main(args: Array<String>) {
    val resources = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(args.single()))
    val dimensions = resources.getElementsByTagName("dimen")
    val values = (0 until dimensions.length).associate { index ->
        val element = dimensions.item(index) as org.w3c.dom.Element
        element.getAttribute("name") to element.textContent.trim()
    }
    fun dp(name: String) = values.getValue(name).removeSuffix("dp").toInt()
    val header = dp("widget_header_height") + dp("widget_vertical_padding") * 2
    val touch = dp("widget_touch_size")
    val padding = dp("widget_row_vertical_padding") * 2
    val gap = dp("widget_row_gap")
    val title = 18
    val due = 15
    val row = maxOf(touch, title + due + padding) + gap
    val twoLine = maxOf(touch, title * 2 + due + padding) + gap
    val footer = 14 + dp("widget_footer_top_padding")
    val heights = WidgetHeights(header, row, twoLine, touch, footer)

    check(touch >= 48)
    check(header + 2 * row <= 170)
    check(fitWidget(170, narrow = false, 8, importantStatus = false, heights) == WidgetFit(2, 1, false))
    check(fitWidget(170, narrow = false, 8, importantStatus = true, heights) == WidgetFit(2, 1, false))
    check(fitWidget(224, narrow = false, 8, importantStatus = false, heights) == WidgetFit(3, 1, false))
    check(fitWidget(364, narrow = false, 8, importantStatus = false, heights) == WidgetFit(5, 1, true))
    check(fitWidget(170, narrow = true, 8, importantStatus = false, heights) == WidgetFit(1, 2, true))
    check(fitWidget(136, narrow = true, 8, importantStatus = true, heights) == WidgetFit(1, 1, true))
    check(fitWidget(170, narrow = false, 1, importantStatus = true, heights) == WidgetFit(1, 1, true))
    check(fitWidget(170, narrow = false, 0, importantStatus = true, heights) == WidgetFit(0, 1, true))
    val largeType = WidgetHeights(header, 65, 84, 64, 24)
    check(fitWidget(170, narrow = false, 8, importantStatus = false, largeType).rows == 1)
    println("Widget fit checks passed for compact, 170 dp, 224 dp, tall, empty, stale, and large-font budgets.")
}
