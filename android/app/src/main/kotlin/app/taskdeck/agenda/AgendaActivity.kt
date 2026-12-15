package app.taskdeck.agenda

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.database.ContentObserver
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

class AgendaActivity : Activity() {
    private lateinit var store: LocalStore
    private lateinit var connection: Connection
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var navigation: LinearLayout
    private var tab = 0
    private var showCompleted = false
    private data class Undo(val id: String, val title: String, val previous: Boolean)

    private val ui by lazy { DocketUi(this) }
    private lateinit var motion: DocketMotion
    private lateinit var shelf: LinearLayout
    private val taskRows = linkedMapOf<String, View>()
    private var renderedTasks: List<List<Any?>>? = null
    private var syncLabel: TextView? = null
    private var feedbackStrip: View? = null
    private var renderEpoch = 0
    private var undo: Undo? = null
    private val animationSettings = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (!android.animation.ValueAnimator.areAnimatorsEnabled()) motion.settle()
        }
    }
    private var composer: EditText? = null
    private var input = ""
    private var chatMessages = mutableListOf<String>()
    private var referenceDate: String? = null
    private var referenceZone: String? = null
    private var question: String? = null
    private var draft: JSONArray? = null
    private var waiting = false
    private var chatError: String? = null
    private val observer: () -> Unit = { if (tab == 0) updateAgenda() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = LocalStore.get(this)
        connection = Connection(this)
        tab = savedInstanceState?.getInt("tab") ?: 0
        showCompleted = savedInstanceState?.getBoolean("showCompleted") ?: false
        input = savedInstanceState?.getString("input").orEmpty()
        chatMessages = savedInstanceState?.getStringArrayList("messages") ?: mutableListOf()
        referenceDate = savedInstanceState?.getString("referenceDate")
        referenceZone = savedInstanceState?.getString("referenceZone")
        question = savedInstanceState?.getString("question")
        draft = savedInstanceState?.getString("draft")?.let(::JSONArray)
        val frame = FrameLayout(this).apply { setBackgroundColor(getColor(R.color.background)) }
        val root = column().apply {
            isFocusableInTouchMode = true
            setBackgroundColor(getColor(R.color.background))
        }
        frame.addView(root, FrameLayout.LayoutParams(-1, -1))
        inset(window, root)
        motion = DocketMotion(frame, dp(8).toFloat())
        navigation = column()
        root.addView(navigation)
        scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        content = column().apply { setPadding(dp(20), 0, dp(20), dp(16)) }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        shelf = column()
        root.addView(shelf)
        setContentView(frame)
        contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, animationSettings
        )
        render(false)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        Sync.subscribe(observer)
        if (tab == 0) updateAgenda()
        Sync.schedule(this, pending = store.state().pending > 0)
        Sync.refresh(this)
    }

    override fun onPause() {
        Sync.unsubscribe(observer)
        motion.settle()
        super.onPause()
    }

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(animationSettings)
        super.onDestroy()
    }

    private fun inset(window: Window, view: View) {
        view.setOnApplyWindowInsetsListener { root, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val fit = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                root.setPadding(fit.left, fit.top, fit.right, fit.bottom)
            } else {
                @Suppress("DEPRECATION")
                root.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
    }

    override fun onBackPressed() {
        if (tab != 0) show(0) else super.onBackPressed()
    }

    override fun onSaveInstanceState(out: Bundle) {
        rememberInput()
        out.putInt("tab", tab)
        out.putBoolean("showCompleted", showCompleted)
        out.putString("input", input)
        out.putStringArrayList("messages", ArrayList(chatMessages))
        out.putString("referenceDate", referenceDate)
        out.putString("referenceZone", referenceZone)
        out.putString("question", question)
        out.putString("draft", draft?.toString())
        super.onSaveInstanceState(out)
    }

    private fun handle(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW || intent.data?.authority != "widget") return
        val id = intent.data?.lastPathSegment
        intent.data = null
        when (id) {
            "capture" -> show(1)
            "setup" -> show(2)
            "new" -> { show(0); edit(null) }
            else -> {
                show(0)
                store.state().tasks.firstOrNull { it.id == id }?.let(::edit)
            }
        }
    }

    private fun show(index: Int) {
        if (index == tab) return
        hideKeyboard()
        tab = index
        render(keepScroll = false, enter = true)
    }

    private fun render(
        keepScroll: Boolean = true,
        enter: Boolean = false,
        reveal: Boolean = false,
        change: DocketMotion.RowChange? = null,
    ) {
        val epoch = ++renderEpoch
        val y = if (keepScroll) scroll.scrollY else 0
        rememberInput()
        composer = null
        motion.settle()
        taskRows.clear()
        navigation.removeAllViews()
        content.removeAllViews()
        shelf.removeAllViews()
        syncLabel = null
        feedbackStrip = null
        when (tab) {
            0 -> agenda(store.state())
            1 -> chat(reveal)
            else -> setup()
        }
        scroll.post { if (renderEpoch == epoch) scroll.scrollTo(0, y) }
        if (enter) motion.enter(content)
        change?.let {
            motion.rows(it, taskRows.toMap())
            feedbackStrip?.let { strip -> motion.enter(strip, 155) }
        }
    }

    private fun agendaKey(state: AgendaState) = listOf(listOf(LocalDate.now(), ZoneId.systemDefault())) +
        state.tasks.sortedBy { it.id }.map { listOf(it.id, it.title, it.due, it.done) }

    private fun updateAgenda() {
        val state = store.state()
        if (agendaKey(state) == renderedTasks) syncLabel?.text = syncStatus(state)
        else render()
    }

    private fun syncStatus(state: AgendaState): String {
        val time = if (state.lastSynced != 0L)
            DateFormat.getTimeFormat(this).format(Date(state.lastSynced)) else null
        val status = when {
            Sync.running -> "Waking server… this can take about a minute"
            state.status == "conflict" -> "Review conflicting changes in Settings"
            state.status == "credentials" -> "Connection rejected · check your token"
            state.status == "offline" && time != null -> "Offline · showing list from " + time
            state.status == "offline" -> "Offline · showing saved tasks"
            connection.origin == null -> "Saved on this phone"
            time != null -> "Synced " + time
            else -> "Waiting for the first sync"
        }
        return status + if (state.pending > 0) " · " + state.pending + " waiting to sync" else ""
    }

    private fun agenda(state: AgendaState) {
        renderedTasks = agendaKey(state)
        val clock = AgendaClock()
        val today = LocalDate.now(clock.zone)
        val header = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(10), dp(6))
            val title = column().apply {
                addView(ui.text(today.format(DateTimeFormatter.ofPattern("EEEE, d MMM", Locale.getDefault())),
                    13, 600, R.color.muted))
                addView(ui.text("Today", 34, 900))
            }
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.icon(Glyph.REFRESH, "Refresh agenda") {
                if (connection.origin == null) show(2) else Sync.refresh(this@AgendaActivity, force = true)
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(ui.icon(Glyph.SETTINGS, "Settings") { show(2) },
                LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        navigation.addView(header)
        syncLabel = ui.text(syncStatus(state), 13, 550, R.color.muted).apply {
            setPadding(dp(20), 0, dp(20), dp(8))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            navigation.addView(this)
        }

        val tasks = clock.sort(state.tasks)
        if (tasks.none { !it.done }) {
            content.addView(ui.text(if (tasks.isEmpty()) "Nothing on your docket" else "You’re all caught up", 21, 800)
                .apply { setPadding(0, dp(27), 0, 0) })
            paragraph(if (tasks.isEmpty()) "Add a task or capture a message to get started." else "Completed tasks are available below.")
        }
        for (section in Section.entries.filter { it != Section.COMPLETED }) {
            val group = tasks.filter { clock.section(it) == section }
            if (group.isEmpty()) continue
            val label = when (section) {
                Section.OVERDUE -> "Overdue · " + group.size
                Section.UNDATED -> "No date"
                else -> section.label
            }
            sectionRule(label, section == Section.OVERDUE)
            group.forEach { task -> taskRow(clock, task, section) }
        }
        val completed = tasks.filter { it.done }
        if (completed.isNotEmpty()) {
            val toggle = if (showCompleted) "Hide completed" else "Show completed (" + completed.size + ")"
            content.addView(button(toggle) {
                showCompleted = !showCompleted
                val change = motion.capture(taskRows, if (showCompleted) completed.map { it.id }.toSet() else emptySet())
                render(change = change)
            }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, 0) })
            if (showCompleted) completed.forEach { task -> taskRow(clock, task, Section.COMPLETED) }
        }

        undo?.let { completion ->
            val feedback = row().apply {
                gravity = Gravity.CENTER_VERTICAL
                background = ui.shape(R.color.ink, 12)
                setPadding(dp(12), 0, dp(4), 0)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                val label = if (!completion.previous) "Completed: " else "Reopened: "
                addView(ui.text(label + completion.title, 14, 650, R.color.background)
                    .apply { setPadding(0, dp(8), 0, dp(8)) }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(button("Undo") { undoCompletion(completion) }.apply {
                    setTextColor(getColor(R.color.background))
                })
            }
            feedbackStrip = feedback
            shelf.addView(feedback, LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(16), 0, dp(16), dp(10))
            })
        }
        shelf.addView(ui.line(2, R.color.ink))
        shelf.addView(row().apply {
            setPadding(dp(16), dp(11), dp(16), dp(11))
            addView(ui.action("Add task", ActionStyle.OUTLINE) { edit(null) }, LinearLayout.LayoutParams(-2, dp(52)))
            addView(ui.action("Capture a message", ActionStyle.PRIMARY) { show(1) },
                LinearLayout.LayoutParams(0, dp(52), 1f).apply { leftMargin = dp(10) })
        })
    }

    private fun sectionRule(label: String, overdue: Boolean = false) {
        content.addView(ui.text(label.uppercase(Locale.getDefault()), 12, 800,
            if (overdue) R.color.overdue else R.color.ink).apply {
            letterSpacing = 0.08f
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
            setPadding(0, dp(15), 0, dp(5))
        })
        content.addView(ui.line(2, R.color.ink))
    }

    private fun taskRow(clock: AgendaClock, task: AgendaTask, section: Section) {
        val overdue = section == Section.OVERDUE
        val card = row().apply { gravity = Gravity.CENTER_VERTICAL }
        if (overdue) card.addView(View(this).apply { setBackgroundColor(getColor(R.color.overdue)) },
            LinearLayout.LayoutParams(dp(3), dp(42)))
        val details = column().apply {
            background = ui.ripple(android.R.color.transparent, 0)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(59)
            setPadding(if (overdue) dp(10) else 0, dp(7), dp(6), dp(7))
            addView(ui.text(task.title, 16, 650))
            addView(ui.text(clock.panelLabel(context, task.due, section), 13, if (overdue) 750 else 450,
                if (overdue) R.color.overdue else R.color.muted))
            isFocusable = true
            setOnClickListener {
                store.state().tasks.firstOrNull { it.id == task.id }?.let(::edit)
            }
        }
        card.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(View(this).apply { setBackgroundColor(getColor(R.color.rule)) },
            LinearLayout.LayoutParams(dp(1), dp(46)))
        val checkbox = ui.check((if (task.done) "Reopen " else "Complete ") + task.title, task.done) {
            if (!store.toggle(task.id, !task.done)) {
                notice("Review sync before changing this task.")
                return@check
            }
            (card.getChildAt(card.childCount - 1) as? DocketGlyph)?.glyph =
                if (task.done) Glyph.EMPTY_CHECK else Glyph.CHECK
            val change = motion.capture(taskRows, setOf(task.id),
                if (!task.done && !showCompleted) task.id else null)
            undo = Undo(task.id, task.title, task.done)
            Sync.edited(this)
            render(change = change)
        }
        card.addView(checkbox, LinearLayout.LayoutParams(dp(48), dp(52)))
        taskRows[task.id] = card
        content.addView(card)
        content.addView(ui.line())
    }

    private fun undoCompletion(completion: Undo) {
        if (!store.toggle(completion.id, completion.previous)) {
            notice("Could not undo. Review sync in Settings.")
            return
        }
        val change = motion.capture(taskRows, setOf(completion.id))
        undo = null
        Sync.edited(this)
        render(change = change)
    }

    private fun pageHeader(label: String) {
        navigation.addView(row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(16), 0)
            addView(ui.icon(Glyph.BACK, "Back to Today") { show(0) }, LinearLayout.LayoutParams(dp(48), dp(58)))
            addView(ui.text(label, 23, 850))
        })
        navigation.addView(ui.line(2, R.color.ink))
    }

    private fun chat(reveal: Boolean) {
        pageHeader("Capture")
        content.setPadding(dp(20), dp(16), dp(20), dp(16))
        if (connection.origin == null) {
            paragraph("Connect your Docket server to capture tasks from a message.")
            content.addView(ui.action("Open settings", ActionStyle.OUTLINE) { show(2) })
            return
        }
        if (chatMessages.isEmpty() && !waiting && chatError == null) {
            paragraph("Type what you need to do in your own words. You can check the tasks before saving.")
        }
        if (chatMessages.isNotEmpty() || waiting) {
            val quote = column().apply {
                background = ui.shape(R.color.surface, 14)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                addView(ui.text("YOU WROTE", 11, 800, R.color.muted).apply { letterSpacing = 0.06f })
                val messages = if (waiting) (chatMessages + input.trim()).takeLast(2) else chatMessages.takeLast(2)
                addView(ui.text(messages.joinToString("\n"), 15).apply { setPadding(0, dp(4), 0, 0) })
            }
            content.addView(quote, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        }
        question?.takeUnless { waiting }?.let { value ->
            val choice = column().apply {
                background = ui.shape(R.color.background, 14, R.color.ink)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                addView(ui.text(value, 16, 750))
                if (chatError == null) {
                    val times = Regex("\\b(?:1[0-2]|0?[1-9])(?::[0-5][0-9])?\\s?[AP]M\\b", RegexOption.IGNORE_CASE)
                        .findAll(value).map { it.value }.distinct().take(2).toList()
                    if (times.size == 2) addView(row().apply {
                        times.forEach { time ->
                            addView(ui.action(time, ActionStyle.OUTLINE) { composer?.setText(time); ask() })
                        }
                    })
                }
            }
            content.addView(choice)
            if (reveal) motion.enter(choice, 200)
        }
        draft?.let { proposals ->
            val items = proposals.objects()
            val card = column().apply {
                background = ui.shape(R.color.background, 14, R.color.ink)
                addView(ui.text(items.size.toString() + " proposed " + if (items.size == 1) "task · not saved yet"
                    else "tasks · not saved yet", 14, 800).apply { setPadding(dp(14), dp(11), dp(14), dp(11)) })
                addView(ui.line(2, R.color.ink))
            }
            val clock = AgendaClock()
            val byId = store.state().tasks.associateBy { it.id }
            val labels = mutableListOf<String>()
            items.forEachIndexed { index, operation ->
                val id = operation.getString("id")
                val add = operation.getString("kind") == "add"
                val values = operation.getJSONObject(if (add) "task" else "patch")
                val title = values.optString("title", byId[id]?.title ?: "Task")
                labels.add(title)
                val due = Deadline.read(values.optJSONObject("due"))
                val dueLabel = if (values.has("due")) clock.panelLabel(this, due) else "Deadline unchanged"
                val completion = if (values.has("done") && (!add || values.getBoolean("done"))) {
                    if (values.getBoolean("done")) "Mark complete" else "Reopen"
                } else null
                if (index > 0) card.addView(ui.line())
                card.addView(column().apply {
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background = ui.ripple(android.R.color.transparent, 12)
                    isFocusable = true
                    contentDescription = "Edit proposal for " + title + ", " + dueLabel
                    setOnClickListener { editProposal(index, operation, byId[id]) }
                    addView(ui.text(title, 17, 780))
                    addView(ui.text(dueLabel, 14, if (due != null) 700 else 450,
                        if (due != null) R.color.accent else R.color.muted))
                    completion?.let { addView(ui.text(it, 13, 600, R.color.muted)) }
                    values.optString("notes").takeIf { it.isNotBlank() }
                        ?.let { addView(ui.text(it, 13, 450, R.color.muted)) }
                })
            }
            content.addView(card)
            if (reveal) motion.enter(card, 220)
            content.addView(ui.text("Reminder alerts are not set up. Docket saves the deadline only.", 13, 450, R.color.muted)
                .apply { setPadding(0, dp(14), 0, dp(12)) })
            content.addView(row().apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(ui.action("Apply " + items.size + if (items.size == 1) " task" else " tasks", ActionStyle.PRIMARY) {
                    if (store.enqueue(proposals)) {
                        resetChat()
                        Sync.edited(this@AgendaActivity)
                        show(0)
                    } else {
                        chatError = "The agenda changed while this draft was open. Dismiss it and try again."
                        render()
                    }
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.action("Edit", ActionStyle.OUTLINE) {
                    fun select(index: Int) = editProposal(index, items[index], byId[items[index].getString("id")])
                    if (items.size == 1) select(0)
                    else AlertDialog.Builder(this@AgendaActivity).setTitle("Edit a proposed task")
                        .setItems(labels.toTypedArray()) { _, index -> select(index) }.show()
                }, LinearLayout.LayoutParams(-2, dp(52)).apply { leftMargin = dp(8) })
                addView(button("Dismiss") { resetChat(); render() }.apply { setTextColor(getColor(R.color.muted)) })
            })
        }
        chatError?.let { message ->
            content.addView(ui.text(message, 14, 650, R.color.overdue).apply {
                setPadding(0, dp(12), 0, dp(8))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
        }
        if (waiting) content.addView(ui.text("Reading your message… this can take about a minute.", 14, 650, R.color.muted)
            .apply { setPadding(0, dp(8), 0, dp(8)); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
        if (draft == null) {
            if (chatMessages.isNotEmpty() && !waiting) content.addView(button("Start over") { resetChat(); render() })
            val prompt = if (question == null) "Type a message" else "Answer the question"
            val field = entry(prompt, input, 1600, multiline = true).apply {
                minLines = 1
                maxLines = 4
                isEnabled = !waiting
            }
            composer = field
            shelf.addView(ui.line())
            shelf.addView(row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(11))
                addView(field, LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.icon(Glyph.SEND, if (chatError != null) "Retry" else "Send message", true) { ask() }
                    .apply { isEnabled = !waiting; alpha = if (waiting) 0.6f else 1f },
                    LinearLayout.LayoutParams(dp(52), dp(52)).apply { leftMargin = dp(8) })
            })
        }
    }

    private fun editProposal(index: Int, operation: JSONObject, existing: AgendaTask?) {
        val add = operation.getString("kind") == "add"
        if (!add && existing == null) {
            notice("This task is no longer available. Start a new request.")
            return
        }
        val original = operation.getJSONObject(if (add) "task" else "patch")
        val values = existing?.let { merge(it.fields, original) } ?: original
        taskEditor("Edit proposal", values, null) { edited ->
            val result = if (add) edited else JSONObject().apply {
                for (key in listOf("title", "notes", "due", "done")) {
                    if (original.has(key) || values.get(key).toString() != edited.get(key).toString()) {
                        put(key, edited.get(key))
                    }
                }
            }
            operation.put(if (add) "task" else "patch", result)
            draft?.put(index, operation)
            render()
            true
        }
    }

    private fun ask() {
        rememberInput()
        val text = input.trim()
        if (text.isEmpty()) return
        if (chatMessages.size >= 8) {
            chatError = "Start a new request to continue."
            render()
            return
        }
        hideKeyboard()
        val messages = chatMessages + text
        val timeZone = ZoneId.systemDefault().id
        val request = JSONObject().put("timeZone", timeZone).put("messages", JSONArray(messages))
        if (timeZone == referenceZone) referenceDate?.let { request.put("referenceDate", it) }
        waiting = true
        chatError = null
        render()
        Sync.chatWorker.execute {
            val response = runCatching {
                val credentials = connection.credentials() ?: throw ApiFailure(401, "")
                TaskApi(credentials).chat(request)
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                waiting = false
                response.onSuccess { result ->
                    chatMessages = messages.toMutableList()
                    referenceDate = result.optString("referenceDate").ifEmpty { null }
                    referenceZone = timeZone
                    question = result.optString("question").ifEmpty { null }
                    draft = result.optJSONArray("operations")
                    composer = null
                    input = ""
                }.onFailure { failure ->
                    val error = failure as? ApiFailure
                    chatError = when {
                        error?.status == 401 || error?.status == 403 -> "Chat access was rejected. Check the Android token in Setup."
                        error?.code == "chat_unconfigured" -> "Chat is unavailable until a provider is configured on the server."
                        error?.status == 429 -> "Chat is busy. Wait a moment and retry."
                        else -> "Couldn't prepare a draft. Your message is still here. Try again."
                    }
                }
                if (tab == 1) render(reveal = response.isSuccess)
            }
        }
    }

    private fun rememberInput() {
        composer?.let { input = it.text.toString() }
    }

    private fun resetChat() {
        composer = null
        input = ""
        chatMessages.clear()
        referenceDate = null
        referenceZone = null
        question = null
        draft = null
        chatError = null
    }

    private fun setup() {
        pageHeader("Settings")
        sectionRule("Connection")
        val origin = connection.origin
        paragraph(if (origin == null) "Connect your Docket server to use Capture and sync with authorized tools." else "Server · " + origin)
        val url = entry("Server HTTPS URL", origin.orEmpty(), 300)
        url.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        url.isEnabled = origin == null
        val token = entry("Android access token", "", 64)
        token.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        token.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        content.addView(url)
        content.addView(token)
        content.addView(ui.action(if (origin == null) "Connect" else "Save new token", ActionStyle.PRIMARY) {
            try {
                connection.save(url.text.toString(), token.text.toString().trim())
                if (store.state().status != "conflict") store.status("")
                token.text.clear()
                Sync.schedule(this, pending = true)
                Sync.refresh(this, force = true)
                show(0)
            } catch (error: IllegalArgumentException) {
                notice(error.message ?: "Could not save the connection.")
            } catch (_: Exception) {
                notice("Could not save the token securely.")
            }
        })

        val state = store.state()
        if (state.status == "conflict") {
            sectionRule("Queued changes")
            paragraph("A queued change could not be applied. The agenda shows the latest server data. Discard the queued changes to edit again.")
            content.addView(button("Review queued changes") { reviewQueue() })
        }

        sectionRule("Home-screen widget")
        paragraph("An ink tint is used by default. Cream offers a lighter panel.")
        content.addView(row().apply {
            for (tone in WidgetTone.entries) {
                addView(ui.action(tone.label, if (connection.widgetTone == tone) ActionStyle.PRIMARY else ActionStyle.OUTLINE) {
                    connection.widgetTone = tone
                    AgendaWidget.redraw(this@AgendaActivity)
                    render()
                }, LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                    if (tone != WidgetTone.entries.first()) leftMargin = dp(8)
                })
            }
        })
        content.addView(Switch(this).apply {
            text = "Opaque background"
            isChecked = connection.widgetOpaque
            minimumHeight = dp(48)
            setOnCheckedChangeListener { _, checked ->
                connection.widgetOpaque = checked
                AgendaWidget.redraw(this@AgendaActivity)
            }
        })
        content.addView(Switch(this).apply {
            text = "Hide task titles on the widget"
            isChecked = connection.hideTitles
            minimumHeight = dp(48)
            setOnCheckedChangeListener { _, checked ->
                connection.hideTitles = checked
                AgendaWidget.redraw(this@AgendaActivity)
            }
        })
        content.addView(ui.action("Add home-screen widget", ActionStyle.OUTLINE) {
            val manager = AppWidgetManager.getInstance(this)
            if (!manager.isRequestPinAppWidgetSupported ||
                !manager.requestPinAppWidget(ComponentName(this, AgendaWidget::class.java), null, null)) {
                AlertDialog.Builder(this).setTitle("Add the widget by hand")
                    .setMessage("Touch and hold an empty home-screen spot. Open Widgets, choose Docket, and drag it onto your home screen.")
                    .setPositiveButton("Done", null).show()
            }
        })
        content.addView(button("Refresh now") {
            if (connection.origin == null) notice("Connect your server first.")
            else {
                Sync.refresh(this, force = true)
                show(0)
            }
        })
        paragraph("Touch and hold the widget, then use your launcher’s resize handles.")
    }

    private fun reviewQueue() {
        val items = store.queued()
        val summary = items.flatMap { batch -> batch.operations.objects().map { operation ->
            val values = operation.optJSONObject("task") ?: operation.getJSONObject("patch")
            val current = store.state().tasks.firstOrNull { it.id == operation.getString("id") }
            values.optString("title", current?.title ?: "Task") +
                if (operation.getString("kind") == "add") " · Add" else " · Update"
        } }.joinToString("\n")
        AlertDialog.Builder(this).setTitle("Discard queued changes?")
            .setMessage(summary)
            .setNegativeButton("Keep", null)
            .setPositiveButton("Discard") { _, _ ->
                if (store.clearRejected()) Sync.refresh(this, force = true)
                show(0)
            }.show()
    }

    private fun edit(task: AgendaTask?) {
        val source = when (task?.source) {
            "chat" -> "App chat"
            "external" -> "External assistant"
            "manual" -> "Manual"
            else -> null
        }
        taskEditor(if (task == null) "Add task" else "Task detail", task?.fields, source) { values ->
            val operation = if (task == null) addTask(values) else updateTask(task, values)
            if (!store.enqueue(JSONArray().put(operation))) {
                notice("This task has changed or the queue needs attention. Check the agenda and try again.")
                false
            } else {
                val completed = values.getBoolean("done")
                if (task != null && completed != task.done) undo = Undo(task.id, task.title, task.done)
                val motionChange = motion.capture(taskRows, setOf(operation.getString("id")),
                    task?.id?.takeIf { completed && !task.done && !showCompleted })
                Sync.edited(this)
                if (tab == 0) render(change = motionChange)
                true
            }
        }
    }

    private fun taskEditor(title: String, initial: JSONObject?, source: String?, save: (JSONObject) -> Boolean) {
        val dialog = Dialog(this, R.style.AppTheme)
        val root = column().apply {
            setBackgroundColor(getColor(R.color.background))
            isFocusableInTouchMode = true
        }
        val container = column().apply { setPadding(dp(20), dp(14), dp(20), dp(18)) }
        val name = entry("Task title", initial?.optString("title").orEmpty(), 180)
        val notes = entry("Add a note", initial?.optString("notes").orEmpty(), 2000, multiline = true)
        var due = Deadline.read(initial?.optJSONObject("due"))
        val done = initial?.optBoolean("done") ?: false
        val zone = ZoneId.systemDefault()
        val modes = row()
        val selectedDate = row()
        val zoneLabel = text(zone.id + " · shown in your phone’s time zone", 13, muted = true)
        val editorTitle = ui.text(title, 18, 780).apply { gravity = Gravity.CENTER }
        fun commit(status: Boolean) {
            val taskTitle = name.text.toString().trim()
            if (taskTitle.isEmpty()) name.error = "Enter a task title"
            else if (save(fields(taskTitle, notes.text.toString(), due, status))) dialog.dismiss()
        }
        val bar = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
            addView(button("Cancel") { dialog.dismiss() })
            addView(editorTitle, LinearLayout.LayoutParams(0, -2, 1f))
            addView(button("Save") { commit(done) })
        }
        root.addView(bar)
        root.addView(ui.line(2, R.color.ink))
        fun mark(label: String) = ui.text(label, 12, 800, R.color.muted).apply {
            letterSpacing = 0.08f
            setPadding(0, dp(10), 0, dp(7))
        }

        fun currentDay(): LocalDate = when (val value = due) {
            null -> LocalDate.now(zone)
            is Deadline.Day -> value.date
            is Deadline.Moment -> value.at.atZone(zone).toLocalDate()
        }
        fun pickDay(onPick: (LocalDate) -> Unit) {
            val date = currentDay()
            DatePickerDialog(this, { _, year, month, day ->
                onPick(LocalDate.of(year, month + 1, day))
            }, date.year, date.monthValue - 1, date.dayOfMonth).show()
        }
        fun pickTime(day: LocalDate, onPick: (Deadline.Moment) -> Unit) {
            val prior = (due as? Deadline.Moment)?.at?.atZone(zone)?.toLocalTime() ?: LocalTime.now(zone)
            TimePickerDialog(this, { _, hour, minute ->
                val local = day.atTime(hour, minute)
                val offsets = zone.rules.getValidOffsets(local)
                if (offsets.size != 1) notice("Clocks change at that time. Choose another time.")
                else onPick(Deadline.Moment(local.toInstant(offsets.single()), zone))
            }, prior.hour, prior.minute, DateFormat.is24HourFormat(this)).show()
        }
        fun updateControls() {
            modes.removeAllViews()
            selectedDate.removeAllViews()
            val current = due
            val chosen = when (current) {
                null -> 0
                is Deadline.Day -> 1
                is Deadline.Moment -> 2
            }
            listOf("None", "Date only", "Date and time").forEachIndexed { index, label ->
                modes.addView(ui.action(label, if (index == chosen) ActionStyle.PRIMARY else ActionStyle.OUTLINE) {
                    when (index) {
                        0 -> { due = null; updateControls() }
                        1 -> if (current == null) pickDay { due = Deadline.Day(it); updateControls() }
                             else { due = Deadline.Day(currentDay()); updateControls() }
                        2 -> if (current != null) pickTime(currentDay()) { due = it; updateControls() }
                             else pickDay { date -> pickTime(date) { due = it; updateControls() } }
                    }
                }.apply { isSelected = index == chosen }, LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { if (index != 0) leftMargin = dp(5) })
            }
            selectedDate.visibility = if (current == null) View.GONE else View.VISIBLE
            zoneLabel.visibility = if (current is Deadline.Moment) View.VISIBLE else View.GONE
            if (current != null) {
                val stamp = currentDay().format(DateTimeFormatter.ofPattern("EEE d MMM uuuu", Locale.getDefault()))
                selectedDate.addView(ui.action(stamp, ActionStyle.OUTLINE) {
                    pickDay { date ->
                        if (current is Deadline.Moment) pickTime(date) { due = it; updateControls() }
                        else { due = Deadline.Day(date); updateControls() }
                    }
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            if (current is Deadline.Moment) {
                val stamp = DateFormat.getTimeFormat(this).format(Date.from(current.at))
                selectedDate.addView(ui.action(stamp, ActionStyle.OUTLINE) {
                    pickTime(currentDay()) { due = it; updateControls() }
                }, LinearLayout.LayoutParams(0, -2, 0.68f).apply { leftMargin = dp(6) })
            }
        }
        container.addView(mark("TITLE"))
        container.addView(name)
        container.addView(mark("DEADLINE"))
        container.addView(modes)
        container.addView(selectedDate, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        container.addView(zoneLabel.apply { setPadding(0, dp(6), 0, dp(5)) })
        container.addView(mark("NOTES (OPTIONAL)"))
        container.addView(notes.apply { minLines = 5; gravity = Gravity.TOP })
        source?.let { container.addView(text("Added from: " + it, 13, muted = true)) }
        updateControls()
        root.addView(ScrollView(this).apply { addView(container) }, LinearLayout.LayoutParams(-1, 0, 1f))
        if (source != null) root.addView(ui.action(if (done) "Reopen task" else "Mark complete", ActionStyle.PRIMARY) {
            commit(!done)
        }, LinearLayout.LayoutParams(-1, dp(52)).apply { setMargins(dp(20), dp(8), dp(20), dp(12)) })
        dialog.setContentView(root)
        dialog.show()
        dialog.window?.let {
            it.setLayout(-1, -1)
            it.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            inset(it, root)
            root.requestApplyInsets()
        }
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(content.windowToken, 0)
        content.clearFocus()
    }

    private fun dp(value: Int) = ui.dp(value)
    private fun row() = ui.row()
    private fun column() = ui.column()
    private fun text(value: String, size: Int, muted: Boolean = false) =
        ui.text(value, size, color = if (muted) R.color.muted else R.color.ink)
    private fun button(value: String, action: () -> Unit) = ui.action(value, onClick = action)

    private fun entry(label: String, value: String, max: Int, multiline: Boolean = false) = EditText(this).apply {
        hint = label
        setHintTextColor(getColor(R.color.muted))
        setTextColor(getColor(R.color.ink))
        textSize = 15f
        minHeight = dp(52)
        filters = arrayOf(InputFilter.LengthFilter(max))
        isSingleLine = !multiline
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
            if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
        if (multiline) minLines = 2
        setText(value)
        background = ui.shape(R.color.background, 12, R.color.muted)
        setPadding(dp(12), dp(11), dp(12), dp(11))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
    }

    private fun paragraph(value: String) {
        content.addView(text(value, 15, muted = true).apply { setPadding(0, dp(5), 0, dp(9)) })
    }

    private fun notice(value: String) {
        Toast.makeText(this, value, Toast.LENGTH_LONG).show()
    }
}
