package cz.dpf.monitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.*
import android.companion.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.*
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

/**
 * Single-activity UI: automated initial wizard, quiet dashboard, charts and
 * diagnostics under Settings. Activity does not own the BLE connection.
 */
@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
class MainActivity : Activity() {
    private val baseColor = Color.rgb(10, 17, 27)
    private val panel = Color.rgb(19, 33, 48)
    private val elevated = Color.rgb(26, 43, 61)
    private val white = Color.rgb(239, 247, 250)
    private val muted = Color.rgb(155, 178, 191)
    private val green = Color.rgb(104, 231, 191)
    private val orange = Color.rgb(255, 188, 91)
    private val blue = Color.rgb(106, 173, 255)
    private val red = Color.rgb(255, 111, 114)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var store: LocalStore
    private lateinit var database: TelemetryDatabase
    private lateinit var root: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var subtitle: TextView
    private val values = mutableMapOf<String, TextView>()
    private val graphs = mutableListOf<Pair<TelemetryChart, List<Pair<String, Int>>>>()
    private var dashboard = true
    private var days = 1
    private var lastGraphTime = 0L
    private var graphGeneration = 0L
    private var firstWizardTriggered = false
    private var chooserActive = false
    private var chooserOpened = false
    private var notificationRequested = false
    private val PAIR = 91
    private val ENABLE_BT = 92
    private val EXPORT = 93
    private val PERMISSIONS = 94

    private val ticker = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = LocalStore(this)
        database = TelemetryDatabase.get(this)
        configureSystemBars()
        render()
        // Reconcile historical results even if BLE/ECU is off and the monitor
        // service does not start. Do not query up to 30 days of SQLite on UI.
        Thread {
            runCatching {
                val coverage = database.coverage(
                    ChartWindow.endingAt(30, System.currentTimeMillis())
                )
                store.appendDiagnostic(
                    "STORAGE startup retainedRows=" + coverage.totalSamples +
                        " firstAt=" + (coverage.firstAt ?: 0L) +
                        " lastAt=" + (coverage.lastAt ?: 0L)
                )
                store.reconcileHistoricalState()
            }
                .onFailure { store.appendDiagnostic("HISTORICAL_RECONCILE error: " + it.message) }
            runOnUiThread { if (!isFinishing) update() }
        }.start()
        if (store.adapterAddress == null) handler.postDelayed({
            if (!isFinishing && !firstWizardTriggered) {
                firstWizardTriggered = true
                beginSetup()
            }
        }, 500)
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        if (store.adapterAddress != null && store.autoEnabled && hasBluetoothPermissions()) {
            runCatching {
                observe()
                PersistentAdapterScan.register(this)
                MonitorService.start(this)
            }.onFailure { store.event("START", "Automatický start selhal: " + it.message) }
        }
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    /**
     * Android 15 enforces edge-to-edge. Use the platform's own View
     * fitSystemWindows pass instead of applying padding manually from a
     * callback during the first layout/insets dispatch. The latter made
     * startup fragile on some Android 15 devices.
     *
     * The system status bar and gesture/navigation indicator remain visible.
     */
    private fun configureSystemBars() {
        window.statusBarColor = baseColor
        window.navigationBarColor = baseColor
        window.decorView.systemUiVisibility =
            window.decorView.systemUiVisibility and
                (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                 View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR).inv()
    }

    private fun applySafeInsets() {
        root.fitsSystemWindows = true
    }

    private fun dp(x: Int) = (resources.displayMetrics.density * x).toInt()

    private fun shape(color: Int, radius: Int = 17) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), Color.rgb(35, 52, 67))
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun label(value: String, size: Float = 15f, color: Int = white, bold: Boolean = false) =
        TextView(this).apply {
            text = value; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }

    private fun spacer(height: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(height))
    }

    private fun card(parent: LinearLayout, color: Int = panel): LinearLayout {
        val c = column()
        c.background = shape(color)
        c.setPadding(dp(17), dp(17), dp(17), dp(17))
        parent.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        return c
    }

    private fun render() {
        graphGeneration++
        values.clear()
        graphs.clear()
        root = column().apply { setBackgroundColor(baseColor) }
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(19), dp(20), dp(16), dp(12))
        }
        val name = column().apply {
            addView(label("DPF MONITOR", 26f, white, true))
        }
        subtitle = label(BuildConfig.VERSION_NAME + "  •  PŘIPRAVUJI", 11f, muted)
        name.addView(subtitle)
        top.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
        val menu = label("☰", 27f, white, true).apply {
            gravity = Gravity.CENTER
            contentDescription = "Nastavení, připojení a export"
            background = shape(elevated)
            setOnClickListener { settings(this) }
        }
        top.addView(menu, LinearLayout.LayoutParams(dp(50), dp(46)))
        root.addView(top)
        val scroll = ScrollView(this)
        content = column().apply { setPadding(dp(16), dp(5), dp(16), dp(4)) }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val tabs = LinearLayout(this).apply {
            setPadding(dp(15), dp(8), dp(15), dp(11))
            background = shape(panel)
        }
        fun tab(title: String, selected: Boolean, choose: () -> Unit) {
            val b = label(title, 15f, if (selected) baseColor else muted, true).apply {
                gravity = Gravity.CENTER
                background = shape(if (selected) green else panel, 12)
                setOnClickListener { choose() }
            }
            tabs.addView(b, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(5) })
        }
        tab("◉  Přehled", dashboard) { dashboard = true; render() }
        tab("▥  Grafy", !dashboard) { dashboard = false; lastGraphTime = 0; render() }
        root.addView(tabs)
        setContentView(root)
        applySafeInsets()
        if (dashboard) drawDashboard() else drawDetails()
        update()
    }

    private fun drawDashboard() {
        val hero = card(content, elevated)
        hero.addView(label("STAV DPF", 12f, muted, true))
        hero.addView(spacer(8))
        values["staleBanner"] = label("", 15f, orange, true).also {
            it.setPadding(dp(10), dp(10), dp(10), dp(10))
            it.visibility = View.GONE
            hero.addView(it)
        }
        values["phase"] = label("Zjišťuji stav…", 28f, green, true).also { hero.addView(it) }
        hero.addView(spacer(5))
        values["health"] = label("Čekám na řídicí jednotku", 13f, muted).also { hero.addView(it) }
        values["outcome"] = label("", 12f, muted).also {
            it.setPadding(0, dp(7), 0, 0)
            hero.addView(it)
        }

        val criterion = card(content)
        val first = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        first.addView(label("Kritérium regenerace", 14f, muted),
            LinearLayout.LayoutParams(0, -2, 1f))
        values["criterion"] = label("— %", 23f, white, true).also { first.addView(it) }
        criterion.addView(first)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            tag = "criterionBar"
            progressTintList = android.content.res.ColorStateList.valueOf(green)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(48, 67, 80))
        }
        criterion.addView(bar, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(12) })
        values["next"] = label("Příští regenerace: —", 13f, muted).also {
            it.setPadding(0, dp(12), 0, 0)
            criterion.addView(it)
        }

        fun two(a: String, titleA: String, b: String, titleB: String) {
            val row = LinearLayout(this)
            for ((key, title) in listOf(a to titleA, b to titleB)) {
                val cell = column().apply {
                    background = shape(panel)
                    setPadding(dp(15), dp(17), dp(10), dp(17))
                    addView(label(title, 12f, muted))
                    addView(spacer(10))
                }
                values[key] = label("—", 23f, white, true).also { cell.addView(it) }
                row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    rightMargin = dp(5)
                })
            }
            content.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(11)
            })
        }
        two("distance", "Od regenerace", "since", "Čas od regenerace")
        two("elapsed", "Délka aktivní fáze", "remaining", "Do konce (odhad)")
        two("soot", "Vypočtené saze", "temperature", "Teploty DPF A / B")
        val note = card(content)
        note.addView(label("ŽIVÁ DIAGNOSTIKA", 12f, muted, true))
        values["detail"] = label("Bez aktuálních hodnot", 14f, white).also {
            it.setPadding(0, dp(8), 0, 0); note.addView(it)
        }
        content.addView(label(
            "Odhady jsou experimentální. Dokončení regenerace potvrzuje až reset čítačů ECU.",
            12f, muted
        ).apply { setPadding(dp(3), dp(5), dp(3), dp(13)) })
        if (store.adapterAddress == null) {
            val onboarding = card(content, elevated)
            onboarding.addView(label("První nastavení", 20f, green, true))
            onboarding.addView(spacer(8))
            onboarding.addView(label(
                "Vyber jediný BLE adaptér. Aplikace ověří VIN z ECU a další jízdy bude sledovat automaticky.",
                14f, muted
            ))
            onboarding.addView(Button(this).apply {
                text = "Nastavit automaticky"
                setOnClickListener { beginSetup() }
            })
        } else if (!store.setupComplete) {
            val verify = card(content, elevated)
            verify.addView(label("Čekám na ověření VIN", 18f, orange, true))
            verify.addView(label("Adaptér je uložen. ECU musí vrátit úplné VIN, aby se aktivoval monitoring.", 13f, muted))
            verify.addView(Button(this).apply {
                text = "Opakovat připojení"
                setOnClickListener { MonitorService.start(this@MainActivity) }
            })
        }
    }

    private fun drawDetails() {
        val select = card(content)
        select.addView(label("Historie senzorů", 22f, white, true))
        select.addView(label("30denní retence, lokální měření bez cloudové služby.", 13f, muted))
        values["coverage"] = label("Zjišťuji dostupný interval z databáze…", 12f, muted).also {
            it.setPadding(0, dp(9), 0, dp(3))
            select.addView(it)
        }
        val interval = LinearLayout(this).apply { setPadding(0, dp(11), 0, 0) }
        for ((n, title) in listOf(1 to "24 h", 7 to "7 dnů", 30 to "30 dnů")) {
            interval.addView(label(title, 14f, if (n == days) baseColor else white, true).apply {
                gravity = Gravity.CENTER
                background = shape(if (n == days) green else elevated, 10)
                setOnClickListener { days = n; lastGraphTime = 0; render() }
            }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(5) })
        }
        select.addView(interval)

        fun chart(title: String, sensors: List<Pair<String, Int>>, scale: ClosedFloatingPointRange<Double>? = null) {
            val c = card(content)
            c.addView(label(title, 18f, white, true))
            c.addView(spacer(11))
            val graph = TelemetryChart(this).apply {
                fixedRange = scale
                setWindow(ChartWindow.endingAt(days, System.currentTimeMillis()))
            }
            c.addView(graph, LinearLayout.LayoutParams(-1, dp(208)))
            c.addView(spacer(5))
            c.addView(label(sensors.joinToString("    •    ") { readable(it.first) }, 12f, muted))
            graphs.add(graph to sensors)
        }
        chart("Teploty výfuku · °C", listOf("22449B" to green, "22449A" to orange))
        chart("Vypočtená hmotnost sazí · g", listOf("22208B" to blue))
        chart("Druhý údaj sazí · 22208C (neověřená interpretace)",
            listOf("22208C" to orange))
        chart("Kritérium regenerace · %", listOf("018B" to green), 0.0..100.0)
        chart("Regenerace aktivní · 1 ano / 0 ne", listOf("018B_ACTIVE" to orange), 0.0..1.0)
        chart("Vzdálenost od regenerace · km", listOf("22208D" to blue))
        chart("Čas od poslední regenerace · s", listOf("222089" to green))
        chart("Délka aktivní regenerace · s", listOf("22207D" to orange))
        content.addView(label("Nulová nebo málo proměnlivá křivka může být správná, " +
            "pokud v dostupných záznamech regenerace neprobíhala. Údaj 22208C ukazuje " +
            "záporné hodnoty a jeho převod zatím nelze považovat za ověřený. " +
            "Plná čára = měření; tlumená přerušovaná čára = " +
            "poslední známá hodnota před výpadkem, nikoli důkaz, že se " +
            "hodnota během výpadku nezměnila.", 12f, muted)
            .apply { setPadding(dp(6), dp(3), dp(6), dp(14)) })
        val recent = card(content)
        recent.addView(label("Historie regenerací", 18f, white, true))
        values["regenEvents"] = label("Zjišťuji záznamy…", 13f, muted).also {
            it.setPadding(0, dp(8), 0, dp(12)); recent.addView(it)
        }
        recent.addView(label("Spojení a diagnostika", 17f, white, true))
        values["linkEvents"] = label("Zjišťuji záznamy…", 12f, muted).also {
            it.setPadding(0, dp(8), 0, dp(12)); recent.addView(it)
        }
        recent.addView(Button(this).apply {
            text = "Exportovat kompletní diagnostiku (ZIP)"
            setOnClickListener { requestExport() }
        })
    }

    private fun readable(cmd: String): String = when (cmd) {
        "22449A" -> "Teplota A"
        "22449B" -> "Teplota B"
        "22208B" -> "Vypočtené saze"
        "222089" -> "Čas od regenerace"
        "22207D" -> "Délka aktivní fáze"
        "22208C" -> "Naměřené saze"
        "018B" -> "Kritérium regenerace (%)"
        "018B_ACTIVE" -> "Aktivní regenerace (0/1)"
        "22208D" -> "Vzdálenost"
        else -> "Běh regenerace"
    }

    private fun update() {
        if (!::content.isInitialized) return
        val state: JSONObject = store.view()
        val sampleAt = state.optLong("lastSample")
        val age = if (sampleAt > 0) (System.currentTimeMillis() - sampleAt).coerceAtLeast(0) / 1000
            else Long.MAX_VALUE
        val stale = age > 18 || !store.autoEnabled || !store.setupComplete ||
            store.linkState != "Monitoruji DPF" || sampleAt < store.linkUpdatedAt
        val display = if (stale) store.lastKnownView() else state
        val displayAt = display.optLong("lastSample")
        val historical = stale && displayAt > 0
        subtitle.text = if (store.setupComplete) BuildConfig.VERSION_NAME + "  •  VOZIDLO OVĚŘENO"
            else BuildConfig.VERSION_NAME + "  •  ČEKÁ NA NASTAVENÍ"
        if (dashboard) {
            val phase = state.optString("phase", "UNKNOWN")
            val flag = state.optString("flag", "UNKNOWN")
            val lastFlagAt = state.optLong("lastFlagAt", 0L)
            val inactiveNow = !stale && flag == "INACTIVE" && lastFlagAt > 0L &&
                System.currentTimeMillis() - lastFlagAt in 0L..30_000L
            val pair = when {
                historical -> "Aktuální stav neznámý" to orange
                stale && store.adapterAddress == null -> "Čekám na adaptér" to muted
                stale -> "Čekám na ECU" to muted
                phase == "ACTIVE" -> "Regenerace probíhá" to orange
                inactiveNow -> "Regenerace neprobíhá" to green
                phase == "APPROACHING" -> "Blíží se regenerace" to orange
                phase == "FINISH_PENDING" || phase == "COOL_DOWN" ->
                    "Ověřuji dokončení" to blue
                phase == "COMPLETED" -> "Dokončeno" to green
                phase == "INTERRUPTED" -> "Poslední výsledek neověřen" to orange
                phase == "UNRESOLVED" -> "Neověřený konec" to orange
                phase == "IDLE" -> "Regenerace neprobíhá" to green
                else -> "Stav neznámý" to muted
            }
            values["staleBanner"]?.apply {
                visibility = if (stale) View.VISIBLE else View.GONE
                background = shape(Color.rgb(85, 49, 16), 10)
                text = if (historical) {
                    val fmt = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.forLanguageTag("cs-CZ"))
                    "⚠ POSLEDNÍ ZNÁMÉ HODNOTY – NEJDE O ŽIVÁ DATA\n" +
                        "Poslední měření: " + fmt.format(Date(displayAt)) +
                        " · před " + ((System.currentTimeMillis() - displayAt).coerceAtLeast(0L) / 1000L).let {
                            when { it < 60 -> "$it s"; it < 3600 -> "${it / 60} min"; else -> "${it / 3600} h ${(it % 3600) / 60} min" }
                        }
                } else "⚠ ŽIVÁ DATA NEDOSTUPNÁ"
            }
            values["phase"]?.apply { text = pair.first; setTextColor(pair.second) }
            values["outcome"]?.text = when (phase) {
                "INTERRUPTED" -> "Historický cyklus: dříve označen jako možná přerušený. " +
                    "Výsledek není totéž co aktuální stav motoru."
                "UNRESOLVED", "FINISH_PENDING", "COOL_DOWN" ->
                    "Historický cyklus: čekám na dostatečný důkaz dokončení."
                "COMPLETED" -> "Poslední vyhodnocení: dokončení potvrzeno."
                else -> ""
            }
            values["health"]?.text = if (stale) store.linkState else
                "ECU online · poslední měření před " + age + " s"
            values["criterion"]?.text = decimal(display, "trigger", 0, " %")
            root.findViewWithTag<ProgressBar>("criterionBar")?.apply {
                progress = display.optDouble("trigger", 0.0).coerceIn(0.0, 100.0).toInt()
                progressTintList = android.content.res.ColorStateList.valueOf(if (stale) orange else green)
            }
            values["next"]?.text = (if (stale) "Poslední odhad do dalšího spuštění: " else "Odhad do dalšího spuštění: ") +
                duration(display, "next")
            values["distance"]?.text = decimal(display, "distance", 1, " km")
            values["since"]?.text = duration(display, "since")
            values["elapsed"]?.text = duration(display, "elapsed")
            values["remaining"]?.text = duration(display, "remaining")
            values["soot"]?.text = decimal(display, "soot", 1, " g")
            values["temperature"]?.text = decimal(display, "tempA", 0, "") + " / " + decimal(display, "tempB", 0, " °C")
            for (key in listOf("criterion", "next", "distance", "since", "elapsed", "remaining", "soot", "temperature")) {
                values[key]?.setTextColor(if (stale) orange else if (key == "next") muted else white)
            }
            values["detail"]?.text = when {
                store.adapterAddress == null -> "Přiřaď BLE adaptér v prvním nastavení."
                !store.setupComplete -> "Připojuji adaptér a ověřuji identitu ECU."
                stale -> store.linkState + if (store.autoEnabled) " · automatické obnovení probíhá" else " · automatické sledování vypnuto"
                else -> "Monitoring na pozadí · diagnostika se ukládá 30 dnů."
            }
        } else {
            fun formatEvents(rows: org.json.JSONArray, empty: String): String {
                if (rows.length() == 0) return empty
                val dateFormat = SimpleDateFormat("dd.MM. HH:mm",
                    Locale.forLanguageTag("cs-CZ"))
                return (0 until rows.length()).joinToString("\n\n") { i ->
                    val event = rows.getJSONObject(i)
                    dateFormat.format(Date(event.getLong("at"))) +
                        " · " + event.optString("message")
                }
            }
            values["regenEvents"]?.text = formatEvents(
                store.regenEvents(),
                "V současné databázi není žádná událost regenerace. " +
                    "Starší výsledek bez surových dat nelze dodatečně potvrdit."
            )
            values["linkEvents"]?.text = formatEvents(
                store.linkEvents(), "Zatím žádné záznamy spojení."
            )
            if (System.currentTimeMillis() - lastGraphTime > 10_000) {
                lastGraphTime = System.currentTimeMillis()
                val selectedWindow = ChartWindow.endingAt(days, lastGraphTime)
                val generation = graphGeneration
                val currentGraphs = graphs.toList()
                Thread {
                    val result = runCatching {
                        val coverage = database.coverage(selectedWindow)
                        val series = currentGraphs.map { entry ->
                            entry.second.map { item ->
                                GraphSeries(readable(item.first), item.second,
                                    database.points(item.first, selectedWindow),
                                    step = item.first == "018B_ACTIVE")
                            }
                        }
                        coverage to series
                    }.getOrNull()
                    if (result != null) runOnUiThread {
                        if (!dashboard && graphGeneration == generation) {
                            val (coverage, series) = result
                            val fmt = SimpleDateFormat("dd.MM.yyyy HH:mm",
                                Locale.forLanguageTag("cs-CZ"))
                            values["coverage"]?.text = if (coverage.totalSamples == 0L)
                                "Za vybraný interval nejsou uložena žádná měření."
                            else "V rozsahu je " + coverage.totalSamples + " vzorků. " +
                                "Dostupná data: " +
                                fmt.format(Date(coverage.firstAt!!)) + " – " +
                                fmt.format(Date(coverage.lastAt!!)) +
                                ". Chybějící dny nejsou uměle doplňovány."
                            if (graphs.size == series.size) {
                                graphs.forEachIndexed { index, item ->
                                    item.first.update(series[index], selectedWindow)
                                }
                            }
                        }
                    }
                }.start()
            }
        }
    }

    private fun decimal(obj: JSONObject, key: String, places: Int, unit: String): String {
        if (!obj.has(key) || obj.isNull(key)) return "—"
        return String.format(Locale.forLanguageTag("cs-CZ"), "%." + places + "f",
            obj.optDouble(key)) + unit
    }

    private fun duration(obj: JSONObject, key: String): String {
        if (!obj.has(key) || obj.isNull(key)) return "—"
        val s = obj.optDouble(key)
        if (!s.isFinite() || s < 0) return "—"
        return when {
            s < 90 -> s.toInt().toString() + " s"
            s < 3600 -> (s / 60).toInt().toString() + " min"
            else -> (s / 3600).toInt().toString() + " h " +
                ((s % 3600) / 60).toInt().toString() + " min"
        }
    }

    private fun settings(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add("Export diagnostiky · 30 dnů")
        popup.menu.add(if (store.autoEnabled) "Automatické sledování: zapnuto"
            else "Automatické sledování: vypnuto")
        popup.menu.add("Znovu připojit")
        popup.menu.add("Obnovit BLE asociaci (zachovat VIN)")
        popup.menu.add("Změnit BLE adaptér")
        popup.menu.add("Oprávnění aplikace")
        popup.menu.add("O aplikaci")
        popup.setOnMenuItemClickListener { item ->
            when {
                item.title.toString().startsWith("Export") -> requestExport()
                item.title.toString().startsWith("Automatické") -> {
                    store.autoEnabled = !store.autoEnabled
                    if (store.autoEnabled) {
                        runCatching {
                            observe()
                            PersistentAdapterScan.register(this)
                            MonitorService.start(this)
                        }
                            .onFailure { toast("Start monitoringu: " + it.message) }
                    } else {
                        runCatching {
                            store.adapterAddress?.let {
                                getSystemService(CompanionDeviceManager::class.java)
                                    .stopObservingDevicePresence(it)
                            }
                        }
                        runCatching { PersistentAdapterScan.unregister(this) }
                        stopService(Intent(this, MonitorService::class.java))
                    }
                    toast(if (store.autoEnabled) "Automatické sledování zapnuto" else
                        "Automatické sledování vypnuto")
                }
                item.title.toString().startsWith("Znovu") -> runCatching { MonitorService.reconnect(this) }
                    .onFailure { toast("Spojení: " + it.message) }
                item.title.toString().startsWith("Obnovit") -> unpair(preserveVin = true)
                item.title.toString().startsWith("Změnit") -> unpair()
                item.title.toString().startsWith("Oprávnění") -> startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:" + packageName)))
                else -> AlertDialog.Builder(this).setTitle("DPF Monitor v" + BuildConfig.VERSION_NAME)
                    .setMessage("Data zůstávají v telefonu, automaticky se mažou po 30 dnech. Diagnostika je experimentální.")
                    .setPositiveButton("OK", null).show()
            }
            true
        }
        popup.show()
    }

    private fun unpair(preserveVin: Boolean = false) {
        AlertDialog.Builder(this).setTitle(if (preserveVin) "Obnovit BLE asociaci" else "Vyměnit adaptér")
            .setMessage(if (preserveVin) "Znovu vybereš adaptér. VIN a historie zůstanou zachovány; jiné vozidlo nebude přijato."
                else "Zruší se vazba BLE a VIN, historie měření zůstane v telefonu.")
            .setNegativeButton("Zrušit", null)
            .setPositiveButton("Pokračovat") { _, _ ->
                stopService(Intent(this, MonitorService::class.java))
                runCatching { PersistentAdapterScan.unregister(this) }
                store.adapterAddress?.let { addr ->
                    runCatching {
                        val cdm = getSystemService(CompanionDeviceManager::class.java)
                        val associated = cdm.associations.firstOrNull { it.equals(addr, true) }
                            ?: cdm.associations.singleOrNull()
                        if (associated != null) {
                            runCatching { cdm.stopObservingDevicePresence(associated) }
                            cdm.disassociate(associated)
                        }
                    }
                }
                store.adapterAddress = null
                store.adapterName = null
                if (!preserveVin) store.vin = null
                store.appendDiagnostic("USER BLE reassociation preserveVin=" + preserveVin)
                store.setupComplete = false
                render()
                beginSetup()
            }.show()
    }

    private fun requestExport() {
        val file = "dpf-monitor-" + BuildConfig.VERSION_NAME + "-" +
            SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date()) + ".zip"
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, file)
        }, EXPORT)
    }

    private fun exportData(uri: android.net.Uri) {
        toast("Připravuji archiv diagnostiky")
        Thread {
            val problem = runCatching {
                contentResolver.openOutputStream(uri)?.use { database.exportZip(it) }
                    ?: error("Nelze otevřít soubor")
            }.exceptionOrNull()
            runOnUiThread { toast(if (problem == null) "Export dokončen" else
                "Export selhal: " + problem.message) }
        }.start()
    }

    private fun hasBluetoothPermissions(): Boolean =
        checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun beginSetup() {
        if (!hasBluetoothPermissions()) {
            val required = mutableListOf(Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                required.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(required.toTypedArray(), PERMISSIONS)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !notificationRequested &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationRequested = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERMISSIONS)
            return
        }
        proceedBluetooth()
    }

    private fun proceedBluetooth() {
        val bt = getSystemService(BluetoothManager::class.java).adapter
        if (bt == null) { toast("Bluetooth není dostupné"); return }
        if (!bt.isEnabled) {
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BT)
            return
        }
        associate()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == PERMISSIONS) {
            if (hasBluetoothPermissions()) beginSetup()
            else toast("Povol Bluetooth oprávnění v nastavení aplikace.")
        }
    }

    private fun associate() {
        if (chooserActive) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)) {
            toast("Systém nepodporuje asociaci BLE zařízení"); return
        }
        chooserActive = true
        chooserOpened = false
        val manager = getSystemService(CompanionDeviceManager::class.java)
        val filter = BluetoothLeDeviceFilter.Builder().setNamePattern(Pattern.compile("(?i).*OBD.*")).build()
        val request = AssociationRequest.Builder().setSingleDevice(true)
            .addDeviceFilter(filter).build()
        manager.associate(request, object : CompanionDeviceManager.Callback() {
            override fun onDeviceFound(chooserLauncher: IntentSender) = showChooser(chooserLauncher)
            override fun onAssociationPending(intentSender: IntentSender) = showChooser(intentSender)
            override fun onFailure(error: CharSequence?) {
                runOnUiThread {
                    chooserActive = false
                    toast("Párování selhalo: " + error)
                }
            }
        }, null)
    }

    private fun showChooser(sender: IntentSender) = runOnUiThread {
        if (chooserOpened) return@runOnUiThread
        chooserOpened = true
        try { startIntentSenderForResult(sender, PAIR, null, 0, 0, 0) }
        catch (e: Exception) {
            chooserActive = false
            toast("Nelze zobrazit výběr BLE: " + e.message)
        }
    }

    private fun observe() {
        val addr = store.adapterAddress ?: return
        if (!store.autoEnabled || !hasBluetoothPermissions()) return
        runCatching {
            getSystemService(CompanionDeviceManager::class.java).startObservingDevicePresence(addr)
        }.onFailure { store.event("PRESENCE", "Registrace pozorování: " + it.message) }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        when (code) {
            ENABLE_BT -> if (result == RESULT_OK) associate() else toast("Bluetooth zůstalo vypnuté")
            EXPORT -> if (result == RESULT_OK) data?.data?.let(::exportData)
            PAIR -> {
                chooserActive = false
                if (result != RESULT_OK) return
                val association = if (Build.VERSION.SDK_INT >= 33)
                    data?.getParcelableExtra(CompanionDeviceManager.EXTRA_ASSOCIATION, AssociationInfo::class.java)
                else null
                val device = if (Build.VERSION.SDK_INT >= 33)
                    data?.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE, BluetoothDevice::class.java)
                else data?.getParcelableExtra(CompanionDeviceManager.EXTRA_DEVICE)
                val mac = association?.deviceMacAddress?.toString() ?: device?.address
                if (mac == null) { toast("BLE zařízení bez čitelné adresy"); return }
                store.adapterAddress = mac
                store.adapterName = runCatching { device?.name }.getOrNull() ?: "OBDII"
                // Initial setup and explicit vehicle replacement already have no VIN;
                // association recovery retains the previous VIN for validation.
                store.appendDiagnostic("USER BLE association selected address=" + mac +
                    " preservedVin=" + (store.vin != null))
                store.setupComplete = false
                store.autoEnabled = true
                runCatching {
                    observe()
                    PersistentAdapterScan.register(this)
                }.onFailure {
                    store.event("OBSERVE", "Sledování přítomnosti: " + it.message)
                }
                runCatching { MonitorService.start(this) }
                    .onFailure { toast("Monitor nelze spustit: " + it.message) }
                render()
            }
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
}
