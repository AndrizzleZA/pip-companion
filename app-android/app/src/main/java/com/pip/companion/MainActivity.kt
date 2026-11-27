package com.pip.companion

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private lateinit var store: Store
    private lateinit var sync: Sync
    private var verifier: String? = null

    private val ui = mutableStateOf(Screen())

    data class Screen(
        val connected: Boolean = false,
        val waiting: Boolean = false,
        val refused: Boolean = false,
        val busy: Boolean = false,
        val note: String? = null,
        val reminders: List<Reminder> = emptyList(),
        /// Today's water, or null when water is switched off on the PC.
        val water: Water? = null,
        /// What today holds. Null only if the engine could not answer at all.
        val today: Today? = null,
        /// The next few birthdays and anniversaries.
        val dates: List<Upcoming> = emptyList(),
        val asking: List<JSONObject> = emptyList(),
        /// Pip can't actually alert anyone — notifications are off, or alarms can't be exact.
        val silenced: String? = null,
        /// The reminder being edited, if any.
        val editing: Draft? = null,
    )

    data class Reminder(val id: String, val title: String, val times: String, val days: String, val enabled: Boolean)

    data class Water(val count: Int, val goal: Int)

    data class Upcoming(val what: String, val away: String)

    /// Your day, as the phone's first screen (§77). The PC has had this since §72; the phone
    /// has had a list of reminders and nothing that answers "what is today".
    data class Today(
        val date: String,
        val agenda: List<Line>,
        val nextWater: String?,
        val nextReminder: String?,
        val streak: Int,
        val quietUntil: String?,
    )

    /// One thing happening today: a holiday, a birthday, or a calendar event with a time.
    data class Line(val at: String?, val what: String, val important: Boolean)

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        sync = Sync(store, deviceName())
        Alarms.channel(this)
        refresh()
        setContent {
            PipTheme {
                Home(ui.value, store.settings, store.state, ::connect, ::syncNow, ::approve, ::deny, ::askAgain, ::toggle, ::fixAlerts, ::edit, ::addReminder, ::drink)
                ui.value.editing?.let { draft ->
                    EditReminder(
                        draft = draft,
                        onSave = ::saveReminder,
                        onDelete = { deleteReminder(draft.id) },
                        onCancel = { ui.value = ui.value.copy(editing = null) },
                    )
                }
            }
        }
        if (store.refreshToken != null) syncNow()
        // Whatever happens, make sure the next reminder is armed — a reminder that doesn't go off
        // is the whole app failing.
        Alarms.arm(this, store)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        refresh() // permissions may have been changed while Pip was in the background
        Alarms.arm(this, store)
    }

    /// Takes the user to whichever switch is stopping reminders from arriving.
    private fun fixAlerts() {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                startActivity(
                    Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName),
                )
            }
            return
        }
        startActivity(exactAlarmSettings(this))
    }

    /// What, if anything, is stopping a reminder from reaching you.
    private fun silencedReason(): String? {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            return "Pip can't show reminders until notifications are allowed."
        }
        val am = getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
            return "Reminders may arrive late until Pip is allowed to set alarms."
        }
        return null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    /** Google handing the sign-in back. */
    private fun handle(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "com.pip.companion") return
        val error = data.getQueryParameter("error")
        val code = data.getQueryParameter("code")
        val v = verifier
        when {
            error != null -> ui.value = ui.value.copy(note = "Sign-in was cancelled. Nothing changed.")
            code != null && v != null -> work("Connecting…") {
                val (refresh, _) = Auth.exchange(code, v)
                store.refreshToken = refresh
                verifier = null
                sync.round()
            }
        }
    }

    private fun connect() {
        if (BuildConfig.GOOGLE_CLIENT_ID.isEmpty()) {
            ui.value = ui.value.copy(note = "This build has no sign-in identity yet.")
            return
        }
        val v = Auth.randomUrlSafe(48)
        verifier = v
        CustomTabsIntent.Builder().build().launchUrl(this, android.net.Uri.parse(Auth.consentUrl(v, Auth.randomUrlSafe(12))))
    }

    private fun syncNow() = work("Syncing…") { sync.round() }

    private fun approve(request: JSONObject) = work("Letting it in…") { sync.round(approve = request) }

    private fun deny(request: JSONObject) = work("Refusing…") { sync.round(deny = listOf(request.getString("id"))) }

    private fun askAgain() {
        sync.askAgain()
        syncNow()
    }

    /// Opens one reminder for editing.
    private fun edit(id: String) {
        val list = store.reminders()
        for (i in 0 until list.length()) {
            val r = list.getJSONObject(i)
            if (r.optString("id") == id) {
                ui.value = ui.value.copy(editing = Draft.of(r))
                return
            }
        }
    }

    private fun addReminder() {
        ui.value = ui.value.copy(editing = Draft.blank("r" + Auth.randomHex(6)))
    }

    /// Saving goes through the engine, so the times end up ordered and the PC reads them the same.
    private fun saveReminder(draft: Draft) {
        try {
            val settings = Native.ask(
                "save_reminder",
                JSONObject().put("settings", store.settings).put("reminder", draft.toJson()).put("now", Auth.now()),
            )
            store.saveSettings(settings)
        } catch (e: Exception) {
            ui.value = ui.value.copy(editing = null, note = e.message)
            return
        }
        ui.value = ui.value.copy(editing = null)
        afterEdit()
    }

    private fun deleteReminder(id: String) {
        try {
            val out = Native.ask(
                "delete_reminder",
                JSONObject().put("settings", store.settings).put("state", store.state).put("id", id).put("now", Auth.now()),
            )
            store.saveSettings(out.getJSONObject("settings"))
            store.saveState(out.getJSONObject("state"))
        } catch (e: Exception) {
            ui.value = ui.value.copy(editing = null, note = e.message)
            return
        }
        ui.value = ui.value.copy(editing = null)
        afterEdit()
    }

    /// Any edit: redraw, re-arm the alarm, and push it to the other device.
    private fun afterEdit() {
        refresh()
        Alarms.arm(this, store)
        if (store.refreshToken != null) syncNow()
    }

    /** Turning a reminder on or off is a normal edit; the next round carries it everywhere. */
    private fun toggle(id: String) {
        val list = store.reminders()
        val now = Auth.now()
        val next = JSONArray()
        for (i in 0 until list.length()) {
            val r = list.getJSONObject(i)
            if (r.optString("id") == id) {
                r.put("enabled", !r.optBoolean("enabled", true))
                r.put("updated_at", now)
            }
            next.put(r)
        }
        store.putReminders(next, now)
        refresh()
        Alarms.arm(this, store) // the next thing due may have just changed
        syncNow()
    }

    private fun work(busyNote: String, block: () -> Sync.Outcome) {
        ui.value = ui.value.copy(busy = true, note = busyNote)
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) { block() }
            if (outcome.signedOut) store.forgetSync()
            refresh(outcome)
            // A sync can bring in new reminders or new times from the PC.
            Alarms.arm(this@MainActivity, store)
        }
    }

    private fun refresh(outcome: Sync.Outcome? = null) {
        val list = store.reminders()
        val reminders = (0 until list.length()).map { list.getJSONObject(it) }
            .sortedBy { it.optInt("time") }
            .map { r ->
                val list = r.optJSONArray("times")
                val times = when {
                    list != null && list.length() > 0 -> (0 until list.length()).map { list.getString(it) }
                    else -> listOf(r.optString("time", "09:00"))
                }
                Reminder(
                    id = r.optString("id"),
                    title = r.optString("title").ifEmpty { "Reminder" },
                    times = times.joinToString(", "),
                    days = describeDays(r.optInt("days", Draft.WEEKDAYS)),
                    enabled = r.optBoolean("enabled", true),
                )
            }
        ui.value = Screen(
            connected = store.refreshToken != null && store.syncKey != null,
            waiting = outcome?.waiting ?: (store.refreshToken != null && store.syncKey == null && !store.refused),
            refused = outcome?.refused ?: store.refused,
            busy = false,
            note = outcome?.error ?: noteFor(outcome),
            reminders = reminders,
            water = water(),
            today = today(),
            dates = dates(),
            asking = outcome?.asking ?: emptyList(),
            silenced = silencedReason(),
            editing = ui.value.editing,
        )
    }

    /// Today's glasses. The day is rolled in Rust, so a phone opened after midnight shows 0 —
    /// and the rolled state is only written back when that actually happened.
    private fun water(): Water? = try {
        val out = Native.ask("water", withClock(JSONObject().put("settings", store.settings).put("state", store.state)))
        out.optJSONObject("state")?.let { store.saveState(it) }
        if (out.optBoolean("enabled")) Water(out.optInt("count"), out.optInt("goal", 8)) else null
    } catch (e: Exception) {
        null // the card is not worth failing the screen over
    }

    /// "Had a glass" — the same core call the PC makes, then straight to the other device, because
    /// the whole point is that it counts wherever you are.
    private fun drink() {
        try {
            val out = Native.ask("drink", withClock(JSONObject().put("settings", store.settings).put("state", store.state)))
            store.saveState(out.getJSONObject("state"))
        } catch (e: Exception) {
            ui.value = ui.value.copy(note = e.message)
            return
        }
        refresh()
        if (store.refreshToken != null) syncNow()
    }

    private fun withClock(args: JSONObject): JSONObject {
        val now = Auth.now()
        return args.put("now", now).put("tz_offset_min", TimeZone.getDefault().getOffset(now * 1000) / 60000)
    }

    /// Your day (§77). Every word of it comes from the engine — the same `agenda_for_day` the
    /// PC's Today page and morning summary are built from — so the two devices cannot describe
    /// one day differently. Calendar events are not passed yet because the phone has none; the
    /// day they travel in the sync file, they are one argument on this call.
    private fun today(): Today? = try {
        val t = Native.ask("today", withClock(JSONObject().put("settings", store.settings).put("state", store.state)))
        val a = t.getJSONArray("agenda")
        Today(
            date = t.optString("date"),
            agenda = (0 until a.length()).map { a.getJSONObject(it) }.map { l ->
                Line(at = l.optString("at").ifEmpty { null }, what = l.optString("what"), important = l.optBoolean("important"))
            },
            nextWater = t.optString("next_water").ifEmpty { null },
            nextReminder = t.optJSONObject("next_reminder")?.let { "${it.optString("what")} at ${it.optString("at")}" },
            streak = t.optInt("streak"),
            quietUntil = t.optString("quiet_until").ifEmpty { null },
        )
    } catch (e: Exception) {
        null // the card is not worth failing the screen over
    }

    /// What's coming up. The wording comes from the engine, so the phone and the PC never
    /// disagree about whose birthday it is or how old they are turning.
    private fun dates(): List<Upcoming> = try {
        val items = Native.ask("dates", withClock(JSONObject().put("settings", store.settings))).getJSONArray("items")
        (0 until items.length()).map { items.getJSONObject(it) }.take(4).map { d ->
            val days = d.optInt("days")
            Upcoming(
                what = d.optString("what"),
                away = when {
                    days == 0 -> "Today"
                    days == 1 -> "Tomorrow"
                    days < 7 -> "In $days days"
                    else -> d.optString("when")
                },
            )
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun noteFor(outcome: Sync.Outcome?): String? = when {
        outcome == null -> null
        outcome.lostRace -> "Your PC set sync up first, so Pip asked it to let this phone in."
        outcome.waiting -> "Open Pip on your PC and tap Approve. Nothing to type."
        outcome.refused -> "Your PC said not now, so this phone isn't syncing yet."
        outcome.synced -> "Up to date."
        else -> null
    }

    private fun deviceName(): String {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        return model.replaceFirstChar { it.uppercase() }.ifEmpty { "Android phone" }
    }
}

@Composable
private fun Home(
    s: MainActivity.Screen,
    settings: JSONObject,
    state: JSONObject,
    connect: () -> Unit,
    syncNow: () -> Unit,
    approve: (JSONObject) -> Unit,
    deny: (JSONObject) -> Unit,
    askAgain: () -> Unit,
    toggle: (String) -> Unit,
    fixAlerts: () -> Unit,
    edit: (String) -> Unit,
    add: () -> Unit,
    drink: () -> Unit,
) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(20.dp).verticalScroll(rememberScrollState())) {
            // The companion itself, drawn by the same Rust the PC draws with (§50).
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                Pip(settings, state)
            }
            Spacer(Modifier.height(8.dp))
            // The date, not the app's own name (§77). A phone already says what it is in the
            // launcher; what it does not say is what today holds.
            Text(
                s.today?.date ?: "Pip",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                if (s.connected) "Your day, the same here as on your PC." else "Sign in with the same Google account as your PC.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))

            // Today: what is on, what is coming, and whether Pip is holding its tongue.
            if (s.connected) s.today?.let { t ->
                val coming = listOfNotNull(
                    t.nextWater?.let { "Next water around $it" },
                    t.nextReminder,
                    t.quietUntil?.let { "Not disturbing you until $it" },
                )
                if (t.agenda.isNotEmpty() || coming.isNotEmpty()) {
                    Card(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                        Column(Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Today", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                if (t.streak >= 2) {
                                    Text(
                                        "${t.streak}-day streak",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (t.agenda.isEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "Nothing in the diary.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            for (line in t.agenda) {
                                Spacer(Modifier.height(6.dp))
                                Row {
                                    // A column for the time, so the untimed things line up with
                                    // the timed ones instead of starting wherever they like.
                                    Text(
                                        line.at ?: "·",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.width(52.dp),
                                    )
                                    Text(
                                        line.what,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (line.important) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                }
                            }
                            for (line in coming) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    line,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (!s.connected) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        when {
                            s.refused -> {
                                Text("Not approved", fontWeight = FontWeight.SemiBold)
                                Text("Your PC said not now. You can ask it again.", style = MaterialTheme.typography.bodySmall)
                                Spacer(Modifier.height(10.dp))
                                Button(onClick = askAgain, enabled = !s.busy) { Text("Ask again") }
                            }
                            s.waiting -> {
                                Text("Waiting for your PC", fontWeight = FontWeight.SemiBold)
                                Text("Open Pip there and tap Approve. Nothing to type.", style = MaterialTheme.typography.bodySmall)
                                Spacer(Modifier.height(10.dp))
                                OutlinedButton(onClick = syncNow, enabled = !s.busy) { Text("Check again") }
                            }
                            else -> {
                                Text("Connect this phone", fontWeight = FontWeight.SemiBold)
                                Text("Pip only gets its own hidden folder in your Drive — nothing else.", style = MaterialTheme.typography.bodySmall)
                                Spacer(Modifier.height(10.dp))
                                Button(onClick = connect, enabled = !s.busy) { Text("Continue with Google") }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }

            for (request in s.asking) {
                Card(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("${request.optString("device")} wants to sync", fontWeight = FontWeight.SemiBold)
                        Text("Approve only if you just signed in there.", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(10.dp))
                        Row {
                            Button(onClick = { approve(request) }, enabled = !s.busy) { Text("Approve") }
                            Spacer(Modifier.width(8.dp))
                            TextButton(onClick = { deny(request) }, enabled = !s.busy) { Text("Not now") }
                        }
                    }
                }
            }

            // Say it plainly when a reminder wouldn't actually reach them, and offer the fix.
            s.silenced?.let { why ->
                Card(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Reminders are muted", fontWeight = FontWeight.SemiBold)
                        Text(why, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = fixAlerts) { Text("Fix this") }
                    }
                }
            }

            // Water sits above the reminders, the same way round as the PC's Reminders page.
            if (s.connected) s.water?.let { w ->
                Card(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Water", fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (w.count >= w.goal) "✓ ${w.count} of ${w.goal} glasses — that's the day done"
                                    else "${w.count} of ${w.goal} glasses today",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Button(onClick = drink, enabled = !s.busy) { Text("Had a glass") }
                        }
                        Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(
                            progress = { if (w.goal > 0) (w.count.toFloat() / w.goal).coerceIn(0f, 1f) else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (s.connected) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Reminders", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = syncNow, enabled = !s.busy) { Text("Sync now") }
                    Button(onClick = add, enabled = !s.busy) { Text("+ Add") }
                }
                if (s.reminders.isEmpty()) {
                    Text(
                        "Nothing yet. Add one here, or on your PC — either way it shows up on both.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                for (r in s.reminders) {
                    ListItem(
                        headlineContent = { Text(r.title) },
                        supportingContent = { Text(r.times + "  ·  " + r.days) },
                        trailingContent = { Switch(checked = r.enabled, onCheckedChange = { toggle(r.id) }, enabled = !s.busy) },
                        modifier = Modifier.clickable(enabled = !s.busy) { edit(r.id) },
                    )
                    HorizontalDivider()
                }
            }

            // Below the reminders: worth knowing, not worth doing anything about right now.
            if (s.connected && s.dates.isNotEmpty()) {
                Spacer(Modifier.height(20.dp))
                Text("Coming up", style = MaterialTheme.typography.titleMedium)
                for (d in s.dates) {
                    ListItem(
                        headlineContent = { Text(d.what) },
                        supportingContent = { Text(d.away) },
                    )
                    HorizontalDivider()
                }
            }

            s.note?.let {
                Spacer(Modifier.height(16.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun PipTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(), content = content)
}
