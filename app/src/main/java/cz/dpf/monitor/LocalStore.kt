package cz.dpf.monitor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Only small, mutable state lives in preferences.
 * 30-day history and full communication traces live in TelemetryDatabase.
 */
class LocalStore(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("dpf_monitor_private", Context.MODE_PRIVATE)
    private val history = TelemetryDatabase.get(context.applicationContext)

    var adapterAddress: String?
        get() = p.getString("adapter", null)
        set(value) { p.edit().putString("adapter", value).apply() }

    var adapterName: String?
        get() = p.getString("adapter_name", null)
        set(value) { p.edit().putString("adapter_name", value).apply() }

    var linkState: String
        get() = p.getString("link_state", "NEZNÁMÝ") ?: "NEZNÁMÝ"
        set(value) { p.edit().putString("link_state", value).apply() }

    var linkUpdatedAt: Long
        get() = p.getLong("link_updated", 0L)
        set(value) { p.edit().putLong("link_updated", value).apply() }

    fun updateLink(state: String) {
        p.edit().putString("link_state", state)
            .putLong("link_updated", System.currentTimeMillis()).apply()
    }

    var vin: String?
        get() = p.getString("vin", null)
        set(value) {
            val editor = p.edit()
            if (vin != value) editor.remove("last_dashboard").remove("last_dashboard_vin").remove("view")
            editor.putString("vin", value).apply()
        }

    var autoEnabled: Boolean
        get() = p.getBoolean("auto_enabled", true)
        set(value) { p.edit().putBoolean("auto_enabled", value).apply() }

    var setupComplete: Boolean
        get() = p.getBoolean("setup_complete", false)
        set(value) { p.edit().putBoolean("setup_complete", value).apply() }

    /**
     * UI-only startups must be able to repair a false historical interruption
     * even if the BLE adapter has no power and MonitorService never starts.
     * It is safe to call again: corrections are identified by original event.
     * A missing historical SQL record is NOT interpreted as completion.
     */
    @Synchronized
    fun reconcileHistoricalState(now: Long = System.currentTimeMillis()): Boolean {
        val corrections = history.reconcileFalseInterruptions(now)
        val state = JSONObject(p.getString("engine", "{}") ?: "{}")
        val phase = state.optString("phase", "UNKNOWN")
        if (phase != RegenPhase.INTERRUPTED.name && phase != RegenPhase.UNRESOLVED.name)
            return false
        val latest = corrections.lastOrNull() ?: return false
        val activeSince = state.optLong("activeSince", 0L)
        if (activeSince > 0L && latest.originalEventAt < activeSince) return false

        val updated = JSONObject(state.toString())
            .put("phase", RegenPhase.COMPLETED.name)
            .put("activeSince", 0L)
            .put("lastCompletedAt", latest.completedAt)
            .put("distanceReset", false)
            .put("timeReset", false)
            .put("endObserved", false)
            .put("nextTripWarningPending", false)
        val currentView = view().put("phase", RegenPhase.COMPLETED.name)
        return p.edit().putString("engine", updated.toString())
            .putString("view", currentView.toString()).commit()
    }

    @Synchronized
    fun restore(engine: RegenEngine, now: Long) {
        reconcileHistoricalState(now)
        val s = JSONObject(p.getString("engine", "{}") ?: "{}")
        val phase = runCatching { RegenPhase.valueOf(s.optString("phase", "UNKNOWN")) }
            .getOrDefault(RegenPhase.UNKNOWN)
        engine.restore(
            phase, s.optLong("activeSince"), s.optLong("lastCompletedAt"),
            s.optLong("lastDurationSeconds").takeIf { it > 0 },
            s.optDouble("lastDistanceBefore").takeUnless { it.isNaN() },
            s.optDouble("lastTimeBefore").takeUnless { it.isNaN() }, now,
            s.optBoolean("distanceReset"), s.optBoolean("timeReset"),
            s.optBoolean("endObserved"), s.optLong("disconnectSince"),
            s.optLong("lastActiveObservedAt"), s.optBoolean("nextTripWarningPending"),
            s.optDouble("startSoot").takeUnless { it.isNaN() }
        )
    }

    @Synchronized
    fun save(engine: RegenEngine, view: EngineView) {
        val state = JSONObject()
            .put("phase", engine.phase.name)
            .put("activeSince", engine.activeSince)
            .put("lastCompletedAt", engine.lastCompletedAt)
            .put("lastDurationSeconds", engine.lastDurationSeconds ?: 0L)
            .put("lastDistanceBefore", engine.lastDistanceBefore)
            .put("lastTimeBefore", engine.lastTimeBefore)
            .put("distanceReset", engine.resetDistance)
            .put("timeReset", engine.resetTime)
            .put("endObserved", engine.endObserved)
            .put("disconnectSince", engine.disconnectSince)
            .put("lastActiveObservedAt", engine.lastActiveObservedAt)
            .put("nextTripWarningPending", engine.nextTripWarningPending)
            .put("startSoot", engine.startSoot)
        val v = dashboardJson(view)
        val editor = p.edit().putString("engine", state.toString()).putString("view", v.toString())
        val previous = lastKnownView()
        val currentVin = vin
        if (currentVin != null && setupComplete) {
            val current = if (linkState == "Monitoruji DPF" && view.lastSampleAt > previous.optLong("lastSample"))
                dashboardJson(engine.snapshot(view.lastSampleAt)) else previous
            if (current.optLong("lastSample") > 0) editor
                .putString("last_dashboard", current.toString()).putString("last_dashboard_vin", currentVin)
        }
        // Synchronous: preserve regeneration state and last measured dashboard.
        editor.commit()
    }

    private fun dashboardJson(view: EngineView): JSONObject = JSONObject()
            .put("phase", view.phase.name).put("flag", view.flag.name)
            .put("trigger", view.triggerPercent).put("distance", view.distanceKm)
            .put("since", view.secondsSinceLast).put("soot", view.sootGrams)
            .put("tempA", view.tempA).put("tempB", view.tempB)
            .put("elapsed", view.elapsedSeconds).put("remaining", view.remainingSeconds)
            .put("next", view.nextStartSeconds).put("partial", view.partial)
            .put("lastSample", view.lastSampleAt)
            .put("lastFlagAt", view.lastFlagAt)
            .put("updated", System.currentTimeMillis())


    fun lastKnownView(): JSONObject {
        val currentVin = vin ?: return JSONObject()
        val savedVin = p.getString("last_dashboard_vin", null)
        if (savedVin == currentVin) return runCatching {
            JSONObject(p.getString("last_dashboard", "{}") ?: "{}")
        }.getOrElse { JSONObject() }
        // Migrate an existing 1.0.7 dashboard if it still contains measured data.
        if (savedVin == null && setupComplete) return view()
        return JSONObject()
    }

    fun view(): JSONObject = runCatching { JSONObject(p.getString("view", "{}") ?: "{}") }
        .getOrElse { JSONObject() }

    fun event(type: String, message: String) {
        history.recordEvent(type, message)
    }

    fun events(): JSONArray = history.latestEvents(16)

    fun regenEvents(): JSONArray = history.latestRegenEvents(16)

    fun linkEvents(): JSONArray = history.latestLinkEvents(12)

    fun appendDiagnostic(line: String) {
        history.recordCommunication(line)
    }

    fun diagnostic(): String = "Zvol Nastavení → Export 30 dnů. " +
        "Archiv ZIP obsahuje kompletní telemetrii, události a komunikaci BLE/ELM327."
}
