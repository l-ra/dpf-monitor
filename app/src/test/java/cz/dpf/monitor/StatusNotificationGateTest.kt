package cz.dpf.monitor

import org.junit.Assert.*
import org.junit.Test

class StatusNotificationGateTest {
    @Test fun initialPostingIsRememberedAndUnchangedStatusDoesNotReNotify() {
        val gate = StatusNotificationGate()
        val starting = "Připojuji se k adaptéru OBDII"
        assertTrue(gate.needsUpdate(starting))
        gate.recordPosted(starting)
        repeat(1_000) { assertFalse(gate.needsUpdate(starting)) }
        assertTrue(gate.needsUpdate("Monitoruji DPF"))
        gate.recordPosted("Monitoruji DPF")
        assertFalse(gate.needsUpdate("Monitoruji DPF"))
    }

    @Test fun onlyActualVisibleTextChangesCountIncludingMinuteOrDistance() {
        val gate = StatusNotificationGate()
        gate.recordPosted("Regenerace běží · 5 min")
        assertFalse(gate.needsUpdate("Regenerace běží · 5 min"))
        assertTrue(gate.needsUpdate("Regenerace běží · 6 min"))
        gate.recordPosted("Regenerace běží · 6 min")
        assertFalse(gate.needsUpdate("Regenerace běží · 6 min"))
        assertTrue(gate.needsUpdate("DPF bez aktivní regenerace · 22 km"))
    }

    @Test fun recordedTextOnlyChangesAfterSuccessfulNotification() {
        val gate = StatusNotificationGate()
        gate.recordPosted("Původní stav")
        assertTrue(gate.needsUpdate("Nový stav"))
        // If NotificationManager.notify throws, no recordPosted is called.
        assertTrue(gate.needsUpdate("Nový stav"))
        gate.recordPosted("Nový stav")
        assertFalse(gate.needsUpdate("Nový stav"))
    }

    @Test fun serviceRestartMustPostNewForegroundNotification() {
        val oldService = StatusNotificationGate()
        oldService.recordPosted("Monitoruji DPF")
        assertFalse(oldService.needsUpdate("Monitoruji DPF"))
        val restartedService = StatusNotificationGate()
        assertTrue(restartedService.needsUpdate("Monitoruji DPF"))
    }
}
