package cz.dpf.monitor

/**
 * Tracks only the text actually posted to Android's notification manager.
 * Polling the ECU and persisting telemetry must proceed independently.
 */
class StatusNotificationGate {
    private var postedText: String? = null

    /** New service instance starts with no foreground notification posted. */
    fun needsUpdate(renderedText: String): Boolean = postedText != renderedText

    /** Call ONLY after startForeground()/notify() succeeds. */
    fun recordPosted(renderedText: String) {
        postedText = renderedText
    }
}
