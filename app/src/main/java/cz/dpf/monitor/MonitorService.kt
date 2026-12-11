package cz.dpf.monitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.companion.CompanionDeviceManager
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground BLE service, launched manually or from CompanionDeviceService.
 * The service survives Activity disappearance but is still subject to OEM / OS
 * battery management, Bluetooth permissions and companion presence callbacks.
 */
@SuppressLint("MissingPermission")
class MonitorService : Service() {
    companion object {
        const val ACTION_START = "cz.dpf.monitor.START"
        const val ACTION_AUTO = "cz.dpf.monitor.AUTO"
        const val ACTION_STOP = "cz.dpf.monitor.STOP"
        const val ACTION_RECONNECT = "cz.dpf.monitor.RECONNECT"
        @Volatile var hasBleSession = false
            private set
        fun presence(context: Context, address: String, seen: Long, source: String) {
            val i = Intent(context, MonitorService::class.java).setAction(ACTION_AUTO)
                .putExtra("presenceAddress", address).putExtra("presenceAt", seen)
                .putExtra("presenceSource", source)
            context.startForegroundService(i)
        }
        const val STATUS = "monitor_status"
        const val EVENTS = "monitor_events"
        const val ALARM = "monitor_alarm"
        const val SERVICE_ID = 201
        fun start(context: Context, automatic: Boolean = false) {
            val i = Intent(context, MonitorService::class.java).setAction(if (automatic) ACTION_AUTO else ACTION_START)
            context.startForegroundService(i)
        }

        fun reconnect(context: Context) {
            context.startForegroundService(Intent(context, MonitorService::class.java).setAction(ACTION_RECONNECT))
        }
    }
    private val running = AtomicBoolean(false)
    private val requestReconnect = AtomicBoolean(false)
    private val retryLock = Object()
    @Volatile private var worker: Thread? = null
    private val wakeGeneration = AtomicLong(0)
    @Volatile private var bleSession = false
    private var lastAutoWake = -10_000L
    private data class PresenceHint(val address: String, val at: Long, val source: String)
    private val hint = java.util.concurrent.atomic.AtomicReference<PresenceHint?>(null)
    @Volatile private var workerDeadline = Long.MAX_VALUE
    private val watchdogHandler = Handler(Looper.getMainLooper())
    private val watchdog = object : Runnable {
        override fun run() {
            if (running.get() && SystemClock.uptimeMillis() > workerDeadline) {
                store.appendDiagnostic("WATCHDOG worker exceeded progress deadline; requesting cooperative reconnect")
                workerDeadline = SystemClock.uptimeMillis() + 180_000L
                requestReconnect.set(true)
                worker?.interrupt()
                synchronized(retryLock) { retryLock.notifyAll() }
            }
            watchdogHandler.postDelayed(this, 30_000L)
        }
    }

    private fun progress(expectedWait: Long = 0L) {
        workerDeadline = SystemClock.uptimeMillis() + expectedWait + 180_000L
    }

    private fun restoreBleWake(reason: String) {
        store.appendDiagnostic("BLE RECOVERY refreshing background scan and CDM observation: " + reason)
        runCatching { PersistentAdapterScan.register(this, force = reason == "manual reconnect") }
            .onFailure { store.appendDiagnostic("BLE RECOVERY scan: " + it.message) }
        runCatching {
            val cdm = getSystemService(CompanionDeviceManager::class.java)
            val addresses = cdm.associations
            val address = addresses.firstOrNull { it.equals(store.adapterAddress, true) }
                ?: addresses.singleOrNull()
            if (address != null) {
                runCatching { cdm.stopObservingDevicePresence(address) }
                cdm.startObservingDevicePresence(address)
                store.appendDiagnostic("BLE RECOVERY CDM observation refreshed: " + address)
            } else store.appendDiagnostic("BLE RECOVERY no unambiguous CDM association; user action may be needed")
        }.onFailure { store.appendDiagnostic("BLE RECOVERY CDM: " + it.message) }
    }
    private var elm: BleElm? = null
    private lateinit var store: LocalStore
    private lateinit var notifier: NotificationManager
    private var player: MediaPlayer? = null
    private var lastPublished = 0L
    private val statusLock = Any()
    private val notificationGate = StatusNotificationGate()
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        store = LocalStore(this)
        watchdogHandler.postDelayed(watchdog, 30_000L)
        notifier = getSystemService(NotificationManager::class.java)
        val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        notifier.createNotificationChannel(NotificationChannel(STATUS, "Sledování DPF", NotificationManager.IMPORTANCE_LOW))
        notifier.createNotificationChannel(NotificationChannel(EVENTS, "DPF události", NotificationManager.IMPORTANCE_HIGH))
        notifier.createNotificationChannel(
            NotificationChannel(ALARM, "Hlasitá regenerace DPF", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(alarmUri, attributes)
                enableVibration(true)
            })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            running.set(false)
            worker?.interrupt()
            synchronized(retryLock) { retryLock.notifyAll() }
            store.updateLink("Sledování vypnuto")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_AUTO && !store.autoEnabled) {
            stopSelf(); return START_NOT_STICKY
        }
        // Android requires the initial foreground notification for each new
        // service instance. Calling startForeground for every redundant start
        // request caused visible text to revert to "Připojuji..." needlessly.
        synchronized(statusLock) {
            if (!foregroundStarted) {
                val connecting = "Připojuji se k adaptéru OBDII"
                val note = statusNotification(connecting)
                if (Build.VERSION.SDK_INT >= 29)
                    startForeground(SERVICE_ID, note,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                else startForeground(SERVICE_ID, note)
                foregroundStarted = true
                notificationGate.recordPosted(connecting)
            }
        }
        val address = intent?.getStringExtra("presenceAddress")
        val seen = intent?.getLongExtra("presenceAt", -1L) ?: -1L
        val source = intent?.getStringExtra("presenceSource") ?: "unknown"
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!bleSession && address != null && seen >= 0L && nowElapsed - seen in 0L..30_000L &&
            address.equals(store.adapterAddress, true)) {
            hint.set(PresenceHint(address, seen, source))
        }
        store.appendDiagnostic("SERVICE intent=" + (intent?.action ?: "STICKY_RESTART") +
            " running=" + running.get() + " source=" + source)
        if (running.compareAndSet(false, true)) {
            worker = Thread({ monitorLoop() }, "dpf-ble-monitor").also { it.start() }
        } else if (intent?.action == ACTION_AUTO || intent?.action == ACTION_START) {
            // Persist a wake across the scan -> wait race, without disrupting GATT.
            val now = SystemClock.elapsedRealtime()
            if (!bleSession && (intent?.action == ACTION_START || now - lastAutoWake >= 10_000L)) {
                lastAutoWake = now
                synchronized(retryLock) {
                    wakeGeneration.incrementAndGet()
                    retryLock.notifyAll()
                }
                store.appendDiagnostic("PRESENCE wake accepted source=" + source)
            } else store.appendDiagnostic("PRESENCE wake suppressed activeSession=" + bleSession + " source=" + source)
        } else if (intent?.action == ACTION_RECONNECT) {
            // GATT teardown is owned by the worker, never raced by the UI thread.
            requestReconnect.set(true)
            store.appendDiagnostic("MANUAL RECONNECT requested: restarting GATT session")
            synchronized(retryLock) {
                wakeGeneration.incrementAndGet()
                retryLock.notifyAll()
            }
        }
        return START_STICKY
    }

    private fun notification(channel: String, title: String, body: String): Notification {
        val click = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_dpf_notification)
            .setContentTitle(title).setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(click).setOnlyAlertOnce(channel == STATUS)
            .setAutoCancel(channel != STATUS)
            .setOngoing(channel == STATUS).build()
    }
    private fun statusNotification(body: String): Notification =
        notification(STATUS, "DPF Monitor · sledování", body)

    private fun inform(event: EngineEvent) {
        store.event(event.kind.name, event.text)
        store.appendDiagnostic("EVENT " + event.kind + ": " + event.text)
        val channel = if (event.sound) ALARM else EVENTS
        val id = when (event.kind) {
            EventKind.APPROACHING -> 206
            EventKind.START -> 203
            EventKind.INTERRUPT, EventKind.NEXT_TRIP_WARNING, EventKind.UNRESOLVED -> 204
            EventKind.COMPLETE -> 205
        }
        notifier.notify(id, notification(channel, "DPF · " + event.kind.name, event.text))
        if (event.sound) {
            try {
                player?.release()
                val p = MediaPlayer()
                p.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                p.setDataSource(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
                p.setOnCompletionListener { it.release(); if (player === it) player = null }
                p.prepare()
                p.start()
                player = p
            } catch (e: Exception) {
                store.appendDiagnostic("ALARM playback failed: " + e.message)
            }
        }
    }

    private fun publish(engine: RegenEngine, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (force || now - lastPublished >= 4000) {
            val v = engine.snapshot(now)
            store.save(engine, v)
            val text = if (v.lastSampleAt <= 0 || now - v.lastSampleAt > 18_000)
                store.linkState + " · poslední měření není aktuální"
            else when {
                v.flag == RegenFlag.INACTIVE && v.lastFlagAt > 0L &&
                    now - v.lastFlagAt in 0L..30_000L -> {
                    when (v.phase) {
                        RegenPhase.INTERRUPTED -> "DPF nyní neaktivní · starší závěr nebyl potvrzen"
                        RegenPhase.UNRESOLVED, RegenPhase.FINISH_PENDING, RegenPhase.COOL_DOWN ->
                            "DPF nyní neaktivní · historické dokončení neověřeno"
                        else -> "DPF bez aktivní regenerace · " +
                            (v.distanceKm?.toInt()?.toString() ?: "?") + " km"
                    }
                }
                else -> when (v.phase) {
                RegenPhase.ACTIVE -> "Regenerace běží · " + (v.elapsedSeconds ?: 0) / 60 + " min"
                RegenPhase.COOL_DOWN, RegenPhase.FINISH_PENDING -> "Regenerace dobíhá · ověřuji reset čítačů"
                RegenPhase.UNRESOLVED -> "Minulé dokončení neověřeno"
                RegenPhase.INTERRUPTED -> "Pravděpodobně přerušená regenerace"
                else -> "DPF " + (v.triggerPercent?.toInt()?.toString() ?: "?") + " % · " +
                    (v.distanceKm?.toInt()?.toString() ?: "?") + " km"
                }
            }
            // Do not call NotificationManager.notify if the user-visible text
            // has not changed. Sensor sampling, data saving and foreground
            // service lifetime are *not* dependent on notification updates.
            synchronized(statusLock) {
                if (foregroundStarted && notificationGate.needsUpdate(text)) {
                    notifier.notify(SERVICE_ID, statusNotification(text))
                    notificationGate.recordPosted(text)
                }
            }
            lastPublished = now
        }
    }


    private fun waitForRetry(ms: Long, generation: Long) {
        progress(ms)
        synchronized(retryLock) {
            if (running.get() && !requestReconnect.get() && wakeGeneration.get() == generation) {
                retryLock.wait(ms)
            }
        }
        if (wakeGeneration.get() != generation) store.appendDiagnostic("BLE RETRY interrupted by wake")
        progress()
    }

    private fun monitorLoop() {
        val engine = RegenEngine()
        val telemetry = TelemetryDatabase.get(this)
        telemetry.purgeExpired()
        store.restore(engine, System.currentTimeMillis())
        store.updateLink("Vyhledávám BLE adaptér")
        var unavailableSince = SystemClock.elapsedRealtime()
        var lastRecovery = unavailableSince
        var linkFailures = 0
        var diagnosticFailures = 0
        var scanAttempts = 0
        try {
            runCatching { PersistentAdapterScan.register(this) }.onFailure {
                store.appendDiagnostic("BACKGROUND_SCAN registration: " + it.message)
            }
            while (running.get()) {
                progress()
                val manual = requestReconnect.getAndSet(false)
                val generation = wakeGeneration.get()
                val elapsed = SystemClock.elapsedRealtime() - unavailableSince
                val backoff = BleRetrySchedule.delayMs(elapsed)
                val mac = store.adapterAddress
                if (mac == null) {
                    store.updateLink("Adaptér není přiřazen")
                    store.appendDiagnostic("No paired adapter")
                    break
                }
                if (!BluetoothAdapter.checkBluetoothAddress(mac.trim().uppercase(Locale.ROOT))) {
                    store.event("ADAPTER_ADDRESS_INVALID", "Neplatná BLE adresa adaptéru")
                    store.updateLink("Neplatná BLE adresa")
                    break
                }
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                    store.updateLink("Chybí oprávnění Bluetooth")
                    store.appendDiagnostic("BLE permissions missing; monitoring stopped")
                    break
                }
                val btAdapter = getSystemService(BluetoothManager::class.java).adapter
                if (btAdapter == null || !btAdapter.isEnabled) {
                    store.updateLink("Bluetooth vypnuto")
                    publish(engine, true)
                    try { waitForRetry(15_000L, generation) }
                    catch (_: InterruptedException) { if (!running.get()) break }
                    continue
                }

                if (manual || (linkFailures >= 3 &&
                        SystemClock.elapsedRealtime() - lastRecovery >= 300_000L)) {
                    restoreBleWake(if (manual) "manual reconnect" else "repeated link failures")
                    lastRecovery = SystemClock.elapsedRealtime()
                }

                // Repair a failed/expired registration without churning healthy scans.
                runCatching { PersistentAdapterScan.register(this) }
                    .onFailure { store.appendDiagnostic("BACKGROUND_SCAN repair: " + it.message) }
                val presence = hint.getAndSet(null)?.takeIf {
                    it.address.equals(mac, true) &&
                        SystemClock.elapsedRealtime() - it.at in 0L..30_000L
                }
                var candidate: AdapterDiscovery.Candidate? = null
                try {
                    store.updateLink("Vyhledávám BLE adaptér")
                    if (presence == null) {
                        candidate = AdapterDiscovery(this) { store.appendDiagnostic(it) }.find(
                            mac, store.adapterName ?: "OBDII", 7_000
                        )
                    } else store.appendDiagnostic("PRESENCE direct GATT source=" + presence.source +
                        " latencyMs=" + (SystemClock.elapsedRealtime() - presence.at))
                } catch (e: InterruptedException) {
                    if (!running.get()) break
                    Thread.interrupted()
                    continue
                } catch (e: Exception) {
                    store.appendDiagnostic("BLE SCAN exception: " + e.message)
                }

                // Only occasionally try a direct connection when no advertisement
                // is visible; this prevents hundreds of doomed GATT 147 retries.
                if (requestReconnect.get()) continue
                scanAttempts++
                val target = presence?.address ?: candidate?.address ?: if (manual || scanAttempts % 3 == 0) mac else null
                if (target == null) {
                    store.updateLink("Adaptér není v dosahu / neodpovídá")
                    publish(engine, true)
                    linkFailures++
                    store.appendDiagnostic("BLE RETRY no advertisement; delayMs=" + backoff + " absentMs=" + elapsed)
                    try { waitForRetry(backoff, generation) } catch (_: InterruptedException) { if (!running.get()) break }
                    continue
                }

                try {
                    store.updateLink("Navazuji spojení BLE")
                    val client = BleElm(this) {
                        store.appendDiagnostic(System.currentTimeMillis().toString() + " " + it)
                    }
                    elm = client
                    store.appendDiagnostic("CONNECT attempt: " + target +
                        " stored=" + target.equals(mac, true) + " rssi=" + candidate?.rssi +
                        " bondState=" + runCatching { btAdapter.getRemoteDevice(target).bondState }.getOrNull())
                    progress()
                    client.connect(target)
                    bleSession = true
                    hasBleSession = true
                    unavailableSince = SystemClock.elapsedRealtime()
                    linkFailures = 0
                    store.updateLink("BLE připojeno, inicializuji ELM")
                    client.initialize(requireEcu = false)
                    // A powered BLE adapter may be reachable for days with the ECU asleep.
                    // Keep the GATT session and probe the ECU sparingly rather than reconnecting.
                    var ecuReady = false
                    while (running.get() && !requestReconnect.get()) {
                        progress()
                        if (ObdProtocol.parse("0100", client.command("0100")).valid) {
                            ecuReady = true
                            break
                        }
                        store.updateLink("BLE připojeno · ECU spí")
                        store.appendDiagnostic("ECU asleep before VIN; retaining GATT; probe in 30s")
                        publish(engine, true)
                        progress(30_000L)
                        synchronized(retryLock) {
                            if (running.get() && !requestReconnect.get()) retryLock.wait(30_000L)
                        }
                    }
                    if (!ecuReady || !running.get() || requestReconnect.get()) continue
                    progress()
                    store.updateLink("BLE připojeno, ověřuji ECU")
                    val vin = client.verifyVin()
                    if (vin == null) {
                        store.event("VIN_RETRY", "Úplné VIN nyní nelze přečíst; zkusím znovu automaticky.")
                        throw IllegalStateException("ECU VIN not available; preserving adapter association")
                    }
                    val previouslyVerifiedVin = store.vin
                    if (candidate?.addressChanged == true &&
                        !BleRecoveryPolicy.canPromoteAddress(previouslyVerifiedVin, vin, true)) {
                        store.appendDiagnostic("SCAN candidate rejected: address change without pre-existing VIN match")
                        throw SecurityException("Unverified BLE address changed before vehicle identity established")
                    }
                    if (store.vin == null) {
                        store.vin = vin
                        store.event("BOUND", "Vozidlo ověřeno pomocí VIN (pouze lokálně).")
                    } else if (store.vin != vin) {
                        store.event("VIN_MISMATCH", "Jiné VIN; odmítám neznámé vozidlo.")
                        // Never bind to a different vehicle just because it advertises OBDII.
                        throw SecurityException("Candidate ECU VIN differs from bound vehicle")
                    }
                    if (!target.equals(mac, true)) {
                        // A unique BLE candidate with the same validated ECU VIN.
                        // CDM association stays untouched; OS PendingIntent scan acts
                        // as a second wake source across changing BLE addresses.
                        store.adapterAddress = target
                        store.event("BLE_ADDRESS_RECOVERED",
                            "Adresa BLE se změnila, spojení obnoveno po shodě VIN.")
                        store.appendDiagnostic("BLE ADDRESS rotated: old=" + mac + ", new=" + target)
                        runCatching { PersistentAdapterScan.register(this) }
                    }
                    store.adapterName = client.connectedName?.takeIf { it.isNotBlank() } ?: store.adapterName ?: "OBDII"
                    store.setupComplete = true
                    store.updateLink("Monitoruji DPF")
                    diagnosticFailures = 0
                    unavailableSince = SystemClock.elapsedRealtime()
                    scanAttempts = 0
                    val lastPoll = mutableMapOf<String, Long>()
                    val slow = listOf("22208D", "222089", "22207D", "220809", "22208B", "22208C")
                    val fast = listOf("010C", "22449A", "22449B")
                    while (running.get() && !requestReconnect.get()) {
                        progress()
                        unavailableSince = SystemClock.elapsedRealtime()
                        val started = SystemClock.elapsedRealtime()
                        val now = System.currentTimeMillis()
                        val due = (fast + slow).filter {
                            now - (lastPoll[it] ?: 0L) >= when (it) {
                                "010C" -> 15_000L
                                in fast -> 8_000L
                                else -> 20_000L
                            }
                        }
                        for (cmd in listOf("018B") + due.take(1)) {
                            if (!running.get() || requestReconnect.get()) break
                            val raw = client.read(cmd, if (cmd.startsWith("01")) "7DF" else "7E0")
                            val at = System.currentTimeMillis()
                            val observation = ObdProtocol.decode(cmd, raw, at)
                            telemetry.recordSample(store.vin, cmd, raw, observation, at)
                            if (observation == null) {
                                diagnosticFailures++
                                if (diagnosticFailures == 4) {
                                    store.event("ECU", "BLE připojeno, ECU momentálně neodpovídá.")
                                    store.updateLink("BLE připojeno · ECU spí")
                                }
                            } else {
                                if (diagnosticFailures >= 4) store.updateLink("Monitoruji DPF")
                                diagnosticFailures = 0
                                val events = engine.consume(observation)
                                events.forEach(::inform)
                                if (events.isNotEmpty()) publish(engine, true)
                            }
                            if (cmd != "018B") lastPoll[cmd] = System.currentTimeMillis()
                        }
                        publish(engine)
                        val delay = if (diagnosticFailures >= 15) 20_000L
                            else maxOf(100L, 1_500L - (SystemClock.elapsedRealtime() - started))
                        if (diagnosticFailures == 15) store.appendDiagnostic("ECU asleep; reducing polling")
                        progress(delay)
                        synchronized(retryLock) {
                            if (running.get() && !requestReconnect.get()) retryLock.wait(delay)
                        }
                    }
                } catch (e: InterruptedException) {
                    if (!running.get()) break
                    store.appendDiagnostic("LINK reconnect wake interrupted sleep")
                } catch (e: SecurityException) {
                    store.appendDiagnostic("LINK SECURITY: " + e.message)
                    store.updateLink("VIN se neshoduje")
                    // Continue scanning old address; new candidate must never be saved.
                } catch (e: Exception) {
                    linkFailures++
                    store.appendDiagnostic("LINK ERROR: " + e.javaClass.simpleName + " " + e.message +
                        " phase=" + if (bleSession) "ELM/ECU or established GATT" else "GATT connection")
                    store.updateLink(if (bleSession) "Ztráta ELM / ECU / BLE · obnovuji" else "BLE spojení selhalo · obnovuji")
                    engine.onConnectionLost(System.currentTimeMillis())?.let(::inform)
                    publish(engine, true)
                } finally {
                    elm?.close()
                    elm = null
                    bleSession = false
                    hasBleSession = false
                }
                if (!running.get()) break
                if (requestReconnect.get()) continue
                val nextDelay = BleRetrySchedule.delayMs(SystemClock.elapsedRealtime() - unavailableSince)
                store.appendDiagnostic("BLE RETRY delayMs=" + nextDelay + " linkFailures=" + linkFailures)
                try { waitForRetry(nextDelay, generation) } catch (_: InterruptedException) { if (!running.get()) break }
            }
        } finally {
            engine.onConnectionLost(System.currentTimeMillis())?.let(::inform)
            publish(engine, true)
            running.set(false)
            hasBleSession = false
            store.appendDiagnostic("SERVICE monitor worker finished")
            stopSelf()
        }
    }

    override fun onDestroy() {
        running.set(false)
        worker?.interrupt()
        synchronized(retryLock) { retryLock.notifyAll() }
        watchdogHandler.removeCallbacks(watchdog)
        // The interrupted worker closes its own GATT in finally.
        player?.release(); player = null
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
