package dev.motonav.bridge.aiotpoc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import com.amap.linksdk.aidldefine.ILinkSdkCallback
import com.amap.linksdk.aidldefine.ILinkSdkControl
import dev.motonav.bridge.BuildConfig
import dev.motonav.bridge.SourceFence
import dev.motonav.bridge.SourceToken
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.RejectedExecutionException

/** Real Android IPC probe. All lifecycle/state commits run on main; Binder and decoding run off-main. */
class DirectAidlClient(context: Context,
    private val onEvents: ((List<DirectEvent>, Long) -> Unit)? = null,
    private val navigationOwner: SourceToken? = null,
    private val activeOwner: (() -> SourceToken?)? = null,
    private val onStatus: (DirectAidlStatus) -> Unit) {
    internal constructor(context: Context,
        onEvents: ((List<DirectEvent>, Long) -> Unit)?,
        navigationOwner: SourceToken?,
        activeOwner: (() -> SourceToken?)?,
        decoders: RouteGeometryDecoders,
        onStatus: (DirectAidlStatus) -> Unit) : this(context, onEvents, navigationOwner, activeOwner, onStatus) {
        this.decoders = decoders
    }
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val fence = SourceFence()
    private var diagnostics = AiotDiagnosticCore()
    @Volatile private var active: Attempt? = null
    private var snapshot = DirectAidlStatus("DISABLED")
    private var lastLoggedPhase = ""
    private var lastObservation: DirectAidlObservation? = null
    private var decoders = RouteGeometryDecoders()
    private data class SnapshotRequest(val requestId: Int, val context: LaneQueryContext, val issuedAtMs: Long)

    private inner class Attempt(val token: SourceToken, val expectedUid: Int, val io: DirectRpcExecutor,
        val routeIo: RouteGeometryExecutor?) {
        val observation = DirectAidlObservation(token, io) { Log.i("MotoNavDirectAidl", "$it build=${BuildConfig.EV1_BUILD_ID}") }
        val fieldEvidence = NavFieldEvidence(token) { Log.i("MotoNavNavFields", it) }
        val crossProbe = if (context.getSharedPreferences(CrossSourceProbe.PREFS, Context.MODE_PRIVATE)
                .getBoolean(CrossSourceProbe.ENABLED, false)) {
            CrossSourceProbe(java.io.File(context.filesDir, "aiot-cross/${token.instanceId}-${token.generation}"),
                token, navigationOwner, screenState = {
                    val power = context.getSystemService(android.os.PowerManager::class.java)
                    val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
                    val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)
                        ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                    org.json.JSONObject().put("interactive", power?.isInteractive ?: org.json.JSONObject.NULL)
                        .put("displayState", display?.state ?: org.json.JSONObject.NULL)
                        .put("keyguardLocked", keyguard?.isKeyguardLocked ?: org.json.JSONObject.NULL)
                        .put("deviceLocked", keyguard?.isDeviceLocked ?: org.json.JSONObject.NULL)
                })
        } else null
        var snapshotRequested = false // IO thread only, one explicit request per connection.
        var pendingSnapshot: SnapshotRequest? = null // IO thread only, latest request supersedes older ones.
        var navigationSession = 0L // Main thread only; route parses carry this fence.
        var routeRevision = 0L // Main thread only; updated on each raw Type2 route update.
        var roadlinksRevision = 0L // Main thread only; independent Type21 updates can supersede one another.
        val deathRecipient = IBinder.DeathRecipient {
            observation.record(AidlStage.BINDER_DIED)
            main.post { fail(this, AidlFailureKind.SERVICE_NOT_ACCESSIBLE) }
        }
        var deathLinked = false // IO thread only
        var bound = false
        @Volatile var remote: ILinkSdkControl? = null
        var lease: DirectToken? = null // IO thread only
        var registerAttempted = false // IO thread only
        val fds: MutableSet<ParcelFileDescriptor> = Collections.newSetFromMap(ConcurrentHashMap())
        val timeout = Runnable { fail(this, AidlFailureKind.SERVICE_NOT_ACCESSIBLE) }
        val listener = object : ILinkSdkCallback.Stub() {
            override fun onAmapCallback(data: String?) {
                observation.record(AidlStage.CALLBACK_RECEIVED)
                if (active !== this@Attempt) {
                    observation.record(AidlStage.CALLBACK_REJECTED_STALE)
                    return
                }
                if (Binder.getCallingUid() != expectedUid) {
                    observation.record(AidlStage.CALLBACK_REJECTED_UID)
                    return
                }
                submit(this@Attempt, AidlFailureKind.CALLBACK_FORMAT_UNKNOWN) {
                    deliver(this@Attempt, decode(this@Attempt, data ?: ""))
                }
            }

            override fun onAmapCallbackWithFd(metadata: String?, fd: ParcelFileDescriptor?) {
                observation.record(AidlStage.CALLBACK_RECEIVED)
                if (active !== this@Attempt || Binder.getCallingUid() != expectedUid) {
                    observation.record(if (active !== this@Attempt) AidlStage.CALLBACK_REJECTED_STALE else AidlStage.CALLBACK_REJECTED_UID)
                    fd?.close()
                    return
                }
                if (fd == null) {
                    observation.record(AidlStage.FD_READ_FAILED)
                    return
                }
                fds.add(fd)
                if (active !== this@Attempt) {
                    fds.remove(fd)
                    fd.close()
                    observation.record(AidlStage.CALLBACK_REJECTED_STALE)
                    return
                }
                submit(this@Attempt, AidlFailureKind.CALLBACK_FORMAT_UNKNOWN) {
                    try {
                        val deadline = SystemClock.elapsedRealtime() + 2000
                        val text = try {
                            ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                                val captureBytes: ((ByteArray, Boolean) -> Unit)? = crossProbe?.let { probe ->
                                    { bytes, complete ->
                                        val receivedAt = SystemClock.elapsedRealtime()
                                        main.post {
                                            fence.submit(token) {
                                                if (active === this@Attempt &&
                                                    (navigationOwner == null || activeOwner?.invoke() == navigationOwner)) {
                                                    runCatching { probe.fd(metadata, bytes, receivedAt, complete) }
                                                }
                                            }
                                        }
                                        Unit
                                    }
                                }
                                DirectAidlProtocol.readUtf8(input, {
                                    val remaining = deadline - SystemClock.elapsedRealtime()
                                    if (remaining <= 0) throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN, stage = AidlStage.FD_READ_TIMEOUT)
                                    val poll = StructPollfd().apply {
                                        this.fd = fd.fileDescriptor
                                        events = OsConstants.POLLIN.toShort()
                                    }
                                    if (Os.poll(arrayOf(poll), remaining.toInt()) == 0) {
                                        throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN, stage = AidlStage.FD_READ_TIMEOUT)
                                    }
                                }, captureBytes)
                            }
                        } catch (failure: AidlFailure) {
                            throw failure
                        } catch (_: Exception) {
                            throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN, stage = AidlStage.FD_READ_FAILED)
                        }
                        deliver(this@Attempt, decode(this@Attempt, text))
                    } finally {
                        fds.remove(fd)
                        try { fd.close() } catch (_: Exception) { }
                    }
                }
            }
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (active !== this@Attempt) return
                if (name != SERVICE || binder == null) {
                    fail(this@Attempt, AidlFailureKind.BINDER_CONTRACT_MISMATCH)
                    return
                }
                update("AUTHENTICATING")
                submit(this@Attempt, AidlFailureKind.BINDER_CONTRACT_MISMATCH) {
                    if (binder.interfaceDescriptor != CONTROL_DESCRIPTOR) {
                        throw AidlFailure(AidlFailureKind.BINDER_CONTRACT_MISMATCH)
                    }
                    val control = ILinkSdkControl.Stub.asInterface(binder)
                    remote = control
                    binder.linkToDeath(deathRecipient, 0)
                    deathLinked = true
                    control.ping() // false is valid before the first listener registers.
                    if (active !== this@Attempt) return@submit
                    lease = DirectAidlProtocol.authenticate(control.authenticate(), System.currentTimeMillis())
                    if (active !== this@Attempt) return@submit
                    registerAttempted = true
                    if (!control.registerListener(listener)) throw AidlFailure(AidlFailureKind.LISTENER_REJECTED)
                    if (active !== this@Attempt) return@submit
                    main.post {
                        if (active === this@Attempt) {
                            main.removeCallbacks(timeout)
                            update("LISTENING")
                        }
                    }
                    query(this@Attempt)
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                observation.record(AidlStage.SERVICE_DISCONNECTED)
                fail(this@Attempt, AidlFailureKind.SERVICE_NOT_ACCESSIBLE)
            }
            override fun onBindingDied(name: ComponentName?) {
                observation.record(AidlStage.BINDING_DIED)
                fail(this@Attempt, AidlFailureKind.SERVICE_NOT_ACCESSIBLE)
            }
            override fun onNullBinding(name: ComponentName?) {
                observation.record(AidlStage.NULL_BINDING)
                fail(this@Attempt, AidlFailureKind.SERVICE_NOT_ACCESSIBLE)
            }
        }
    }

    fun start(apiKey: String = "") {
        check(Looper.myLooper() == main.looper)
        release()
        lastObservation = null
        diagnostics = AiotDiagnosticCore()
        snapshot = DirectAidlStatus("BINDING")
        try {
            val intent = Intent().setComponent(SERVICE)
            val info = context.packageManager.resolveService(intent, 0)?.serviceInfo
                ?: throw AidlFailure(AidlFailureKind.SERVICE_NOT_ACCESSIBLE)
            if (!info.exported || (info.permission != null &&
                    context.checkSelfPermission(info.permission) != PackageManager.PERMISSION_GRANTED)) {
                throw AidlFailure(AidlFailureKind.SERVICE_NOT_ACCESSIBLE)
            }
            val version = context.packageManager.getPackageInfo(SERVICE.packageName, 0).versionName ?: "UNKNOWN"
            snapshot = snapshot.copy(serverVersion = version)
            val attemptIo = DirectRpcExecutor.open()
                ?: throw AidlFailure(AidlFailureKind.SERVICE_NOT_ACCESSIBLE)
            val attempt = Attempt(fence.select("amap_direct_aidl"), info.applicationInfo.uid, attemptIo,
                RouteGeometryExecutor.open())
            active = attempt
            lastObservation = attempt.observation
            attempt.io.observer = { stage ->
                attempt.observation.record(stage)
                if (stage == AidlStage.WORKER_TERMINATED) publishObservation(attempt)
            }
            attempt.routeIo?.observer = { stage ->
                attempt.observation.record(stage)
                if (stage == AidlStage.ROUTE_PARSER_CLOSED) publishObservation(attempt)
            }
            if (attempt.routeIo == null) attempt.observation.record(AidlStage.ROUTE_WORKER_UNAVAILABLE)
            // Truthful identity. No claimed vendor SDK version, borrowed key or fabricated scode.
            intent.putExtra("com.amap.linksdk.extra.CLIENT_VERSION", BuildConfig.VERSION_NAME)
            intent.putExtra("com.amap.linksdk.extra.API_KEY_AUTH_DOMAIN", context.packageName)
            intent.putExtra("com.amap.linksdk.extra.API_KEY_AUTH_TS", System.currentTimeMillis().toString())
            if (apiKey.isNotBlank()) intent.putExtra("com.amap.linksdk.extra.API_KEY", apiKey)
            attempt.bound = context.bindService(intent, attempt.connection, Context.BIND_AUTO_CREATE)
            if (!attempt.bound) throw AidlFailure(AidlFailureKind.SERVICE_NOT_ACCESSIBLE)
            main.postDelayed(attempt.timeout, 10000)
            emit()
        } catch (failure: AidlFailure) {
            fail(active, failure.kind, failure.code)
        } catch (_: Exception) {
            fail(active, AidlFailureKind.SERVICE_NOT_ACCESSIBLE)
        }
    }

    fun refresh() {
        check(Looper.myLooper() == main.looper)
        val attempt = active ?: return
        submit(attempt, AidlFailureKind.BINDER_CONTRACT_MISMATCH) { query(attempt) }
    }

    fun readNavigationSnapshot() {
        check(Looper.myLooper() == main.looper)
        val attempt = active ?: return
        submit(attempt, AidlFailureKind.BINDER_CONTRACT_MISMATCH, optional = true) {
            if (active !== attempt || attempt.snapshotRequested) return@submit
            attempt.snapshotRequested = executeSnapshot(attempt, null)
        }
    }

    fun requestLaneSnapshot(context: LaneQueryContext) {
        check(Looper.myLooper() == main.looper)
        val attempt = active ?: return
        submit(attempt, AidlFailureKind.BINDER_CONTRACT_MISMATCH, optional = true) {
            executeSnapshot(attempt, context)
        }
    }

    private fun executeSnapshot(attempt: Attempt, context: LaneQueryContext?): Boolean {
        if (active !== attempt) return false
        val control = attempt.remote ?: return false
        val lease = attempt.lease ?: return false
        if (lease.expirationMs <= System.currentTimeMillis()) return false
        val id = requestId.getAndIncrement()
        if (context != null) attempt.pendingSnapshot = SnapshotRequest(id, context, SystemClock.elapsedRealtime())
        val request = org.json.JSONObject(DirectAidlProtocol.query(5, lease, id))
            .put("data", org.json.JSONObject()).toString()
        Log.i("MotoNavDirectAidl", "SNAPSHOT_QUERY id=$id context=$context session=${attempt.token.instanceId}")
        val response = control.execute(request)
        if (active !== attempt) return true
        attempt.fieldEvidence.queryResult(response, id, SystemClock.elapsedRealtime())
        try {
            if (DirectAidlProtocol.queryOutcome(response) != QueryOutcome.ACCEPTED) attempt.pendingSnapshot = null
        } catch (failure: AidlFailure) {
            attempt.pendingSnapshot = null
            Log.i("MotoNavDirectAidl", "SNAPSHOT_QUERY_REJECTED id=$id code=${failure.code}")
        }
        return true
    }

    private fun query(attempt: Attempt) {
        if (active !== attempt) return
        val control = attempt.remote ?: return
        val lease = attempt.lease ?: return
        // This first probe uses one server-issued lease. Rejection ends the attempt.
        if (lease.expirationMs <= System.currentTimeMillis()) {
            throw AidlFailure(AidlFailureKind.AUTH_REJECTED, 1200)
        }
        main.post {
            if (active === attempt) {
                main.removeCallbacks(attempt.timeout)
                main.postDelayed(attempt.timeout, 10000)
                update("QUERYING")
            }
        }
        val request = DirectAidlProtocol.query(7, lease, requestId.getAndIncrement())
        val result = DirectAidlProtocol.queryOutcome(control.execute(request))
        main.post {
            if (active === attempt) {
                main.removeCallbacks(attempt.timeout)
                val phase = when {
                    snapshot.type4Count > 0 -> "RECEIVING"
                    result == QueryOutcome.AUTH_PENDING -> "AUTH_PENDING"
                    else -> "LISTENING"
                }
                snapshot = snapshot.copy(phase = phase,
                    errorCode = if (result == QueryOutcome.AUTH_PENDING) 1202 else null)
                emit()
            }
        }
    }

    private fun decode(attempt: Attempt, raw: String): List<DirectEvent> {
        val decoded = try { DirectAidlProtocol.callbacks(raw, captureCrossData = attempt.crossProbe != null) } catch (failure: AidlFailure) {
            val routeBatch = if (failure.stage == AidlStage.ENVELOPE_INVALID) {
                val recovered = runCatching {
                    DirectAidlProtocol.callbacks(raw, captureCrossData = attempt.crossProbe != null, maxContainers = 4096)
                }.getOrNull()
                if (recovered != null && attempt.crossProbe != null) main.post {
                    fence.submit(attempt.token) {
                        if (active === attempt && (navigationOwner == null || activeOwner?.invoke() == navigationOwner)) {
                            runCatching { attempt.crossProbe.events(recovered, SystemClock.elapsedRealtime(), "PARSER_REJECTED") }
                        }
                    }
                }
                recovered?.takeIf { events -> events.any { it.type == 2 } }.orEmpty()
            } else emptyList()
            if (routeBatch.isEmpty()) {
                attempt.fieldEvidence.decodeFailure(raw, failure.stage, SystemClock.elapsedRealtime())
                throw failure
            }
            routeBatch
        }
        val events = decoded
        val pending = attempt.pendingSnapshot ?: return events
        val matching = events.filter { it.type == 21 && DirectAidlProtocol.snapshotRequestId(it.stateJson) == pending.requestId }
        if (matching.isEmpty()) return events
        attempt.pendingSnapshot = null
        if (SystemClock.elapsedRealtime() - pending.issuedAtMs !in 0..5000) return events
        return events.map { if (it in matching) it.copy(queryContext = pending.context) else it }
    }

    private fun deliver(attempt: Attempt, events: List<DirectEvent>) {
        main.post {
            val accepted = fence.submit(attempt.token) {
                val ownerCurrent = ownerIsCurrent()
                if (ownerCurrent) {
                    runCatching { attempt.crossProbe?.events(events, SystemClock.elapsedRealtime()) }
                }
                attempt.fieldEvidence.callback(events, SystemClock.elapsedRealtime())
                for (event in events) {
                    event.type4Json?.let {
                        val parseStart = System.nanoTime()
                        diagnostics.accept(4, it, SystemClock.elapsedRealtime())
                        val parseUs = java.util.concurrent.TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - parseStart)
                        attempt.observation.record(if (diagnostics.state.error == null)
                            AidlStage.TYPE4_PARSED else AidlStage.PAYLOAD_PARSE_FAILED, parseUs)
                    }
                }
                val receivedAt = SystemClock.elapsedRealtime()
                onEvents?.invoke(events, receivedAt)
                snapshot = snapshot.copy(
                    phase = if (events.any { it.type == 4 }) "RECEIVING" else snapshot.phase,
                    callbackCount = snapshot.callbackCount + 1,
                    type4Count = snapshot.type4Count + events.count { it.type == 4 },
                    lastTypes = events.take(16).map { it.type }, navigation = diagnostics.state)
                emit()
                val activeType4 = routeBatchHasActiveType4(events)
                advanceNavigationSession(attempt, events, activeType4)
                advanceRouteRevision(attempt, events, activeType4)
                if (ownerCurrent) scheduleRouteParsing(attempt, events, receivedAt, activeType4)
            }
            if (!accepted) attempt.observation.record(AidlStage.CALLBACK_REJECTED_STALE)
        }
    }

    private fun ownerIsCurrent() = navigationOwner == null || activeOwner?.invoke() == navigationOwner

    private fun isNavigationEnd(event: DirectEvent, activeType4: Boolean) = event.type == 100 || !activeType4 && event.type == 200 && runCatching {
        org.json.JSONObject(event.stateJson.orEmpty()).let {
            it.optBoolean("isArrived") || it.opt("naviState") == 0
        }
    }.getOrDefault(false)

    private fun advanceNavigationSession(attempt: Attempt, events: List<DirectEvent>, activeType4: Boolean) {
        val boundaries = events.count { event ->
            event.type == 7 || isNavigationEnd(event, activeType4)
        }
        if (boundaries == 0) return
        attempt.navigationSession += boundaries
        attempt.routeIo?.discardQueuedBefore(attempt.navigationSession)
    }

    private fun advanceRouteRevision(attempt: Attempt, events: List<DirectEvent>, activeType4: Boolean) {
        val lastStart = events.indexOfLast { it.type == 7 }
        val lastEnd = events.indexOfLast { isNavigationEnd(it, activeType4) }
        if (events.any { it.type == 100 } || lastEnd >= 0 && lastEnd > lastStart) return
        val current = if (lastStart >= 0) events.drop(lastStart + 1) else events
        if (current.any { it.type == 2 || it.type == 20 }) {
            attempt.routeRevision++
            attempt.roadlinksRevision++
            attempt.routeIo?.discardQueuedBeforeRevision(attempt.routeRevision)
        } else if (current.any(::mayUpdateRoadlinks)) {
            attempt.roadlinksRevision++
            attempt.routeIo?.discardQueuedRoadlinksBefore(attempt.roadlinksRevision)
        }
    }

    private fun scheduleRouteParsing(attempt: Attempt, events: List<DirectEvent>, receivedAt: Long, activeType4: Boolean) {
        val lastStart = events.indexOfLast { it.type == 7 }
        val lastEnd = events.indexOfLast { isNavigationEnd(it, activeType4) }
        if (events.any { it.type == 100 } || lastEnd >= 0 && lastEnd > lastStart) return
        val sessionEvents = if (lastStart >= 0) events.drop(lastStart + 1) else events
        val lastRoute = sessionEvents.indexOfLast { it.type == 2 }
        val lastRoadlinks = sessionEvents.indexOfLast(::mayUpdateRoadlinks)
        // Do not recover an older route (or its roadlinks) if a later Type2 in
        // the same batch is invalid or supersedes it.
        val routeEvents = sessionEvents.filterIndexed { index, event ->
            event.stateJson != null &&
                (event.type == 2 && index == lastRoute ||
                    event.type == 21 && index > lastRoute && (!mayUpdateRoadlinks(event) || index == lastRoadlinks))
        }
        if (routeEvents.isEmpty()) return
        val routeIo = attempt.routeIo
        if (routeIo == null) {
            attempt.observation.record(AidlStage.ROUTE_WORKER_UNAVAILABLE)
            return
        }
        val batch = RouteParseBatch(attempt, attempt.token, navigationOwner,
            attempt.navigationSession, attempt.routeRevision, attempt.roadlinksRevision, receivedAt, routeEvents)
        if (routeIo.submitTask(batch)) {
            attempt.observation.record(AidlStage.ROUTE_QUEUE_ACCEPTED)
        } else {
            attempt.observation.record(AidlStage.ROUTE_QUEUE_REJECTED)
        }
    }

    private inner class RouteParseBatch(
        val attempt: Attempt,
        val source: SourceToken,
        val owner: SourceToken?,
        override val navigationSession: Long,
        override val routeRevision: Long,
        override val roadlinksRevision: Long,
        val receivedAt: Long,
        val events: List<DirectEvent>
    ) : RouteGeometryTask {
        override val containsRoute = events.any { it.type == 2 }
        override fun run() {
            val parsed = try {
                events.mapNotNull { event ->
                    when (event.type) {
                        2 -> decoders.route(event.stateJson!!)?.let {
                            event.copy(stateJson = null, route = it)
                        }
                        21 -> decoders.roadlinks(event.stateJson!!)?.let {
                            event.copy(stateJson = null, roadlinks = it)
                        }
                        else -> null
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (_: Exception) {
                emptyList()
            }
            if (parsed.isEmpty()) {
                attempt.observation.record(AidlStage.ROUTE_PARSE_FAILED)
                return
            }
            main.post { finishRouteParsing(this, parsed) }
        }
    }

    private fun finishRouteParsing(batch: RouteParseBatch, parsed: List<DirectEvent>) {
        val accepted = fence.submit(batch.source) {
            val current = active === batch.attempt &&
                batch.attempt.token == batch.source &&
                batch.attempt.navigationSession == batch.navigationSession &&
                batch.attempt.routeRevision == batch.routeRevision &&
                batch.owner == navigationOwner &&
                ownerIsCurrent()
            if (!current) {
                batch.attempt.observation.record(AidlStage.ROUTE_REJECTED_STALE)
                return@submit
            }
            val currentParsed = parsed.filter {
                it.type != 21 || batch.attempt.roadlinksRevision == batch.roadlinksRevision
            }
            if (currentParsed.isEmpty()) {
                batch.attempt.observation.record(AidlStage.ROUTE_REJECTED_STALE)
                return@submit
            }
            batch.attempt.observation.record(AidlStage.ROUTE_PARSED)
            onEvents?.invoke(currentParsed, batch.receivedAt)
        }
        if (!accepted) batch.attempt.observation.record(AidlStage.ROUTE_REJECTED_STALE)
    }

    private inner class AttemptJob(val attempt: Attempt, val defaultFailure: AidlFailureKind,
        val action: () -> Unit) : Runnable {
        override fun run() {
            if (active !== attempt) {
                attempt.observation.record(AidlStage.CALLBACK_REJECTED_STALE)
                return
            }
            try { action() }
            catch (failure: AidlFailure) {
                attempt.observation.record(failure.stage ?: AidlStage.CALLBACK_JOB_FAILED)
                // A malformed individual callback must not tear down the navigation feed.
                // Explicit server errors, authentication failures and IPC failures still stop it.
                val malformedCallback = defaultFailure == AidlFailureKind.CALLBACK_FORMAT_UNKNOWN &&
                    failure.kind == AidlFailureKind.CALLBACK_FORMAT_UNKNOWN &&
                    failure.stage != AidlStage.CALLBACK_REMOTE_ERROR
                if (malformedCallback) {
                    main.post { if (active === attempt) emit() }
                } else {
                    main.post { fail(attempt, failure.kind, failure.code) }
                }
            }
            catch (_: DeadObjectException) {
                attempt.observation.record(AidlStage.BINDER_DIED)
                main.post { fail(attempt, AidlFailureKind.SERVICE_NOT_ACCESSIBLE) }
            }
            catch (_: RemoteException) { main.post { fail(attempt, AidlFailureKind.SERVICE_NOT_ACCESSIBLE) } }
            catch (_: SecurityException) { main.post { fail(attempt, AidlFailureKind.AUTH_REJECTED) } }
            catch (_: Exception) {
                attempt.observation.record(AidlStage.CALLBACK_JOB_FAILED)
                main.post { fail(attempt, defaultFailure) }
            }
            finally { if (active !== attempt) unregister(attempt) }
        }
    }

    private fun submit(attempt: Attempt, defaultFailure: AidlFailureKind, optional: Boolean = false, action: () -> Unit) {
        if (active !== attempt) {
            attempt.observation.record(AidlStage.CALLBACK_REJECTED_STALE)
            return
        }
        try {
            attempt.io.execute(AttemptJob(attempt, defaultFailure, action))
            attempt.observation.record(AidlStage.QUEUE_ACCEPTED)
        } catch (_: RejectedExecutionException) {
            if (optional) Log.i("MotoNavDirectAidl", "SNAPSHOT_QUEUE_BUSY session=${attempt.token.instanceId}")
            else {
                attempt.observation.record(AidlStage.QUEUE_REJECTED)
                main.post { fail(attempt, AidlFailureKind.CALLBACK_FORMAT_UNKNOWN) }
            }
        }
    }

    fun stop() {
        check(Looper.myLooper() == main.looper)
        release()
        diagnostics.withdrawAll()
        snapshot = snapshot.copy(phase = "STOPPED", navigation = diagnostics.state)
        emit()
    }

    private fun release() {
        fence.invalidate()
        val attempt = active ?: return
        active = null
        attempt.observation.record(AidlStage.LOCAL_INVALIDATED)
        attempt.routeIo?.shutdownNow()
        main.removeCallbacks(attempt.timeout)
        attempt.fds.forEach { try { it.close() } catch (_: Exception) { } }
        attempt.fds.clear()
        attempt.io.queue.removeIf { it is AttemptJob && it.attempt === attempt }
        if (attempt.bound) {
            attempt.bound = false
            try {
                context.unbindService(attempt.connection)
                attempt.observation.record(AidlStage.UNBIND_RETURNED)
            } catch (_: Exception) { attempt.observation.record(AidlStage.UNBIND_FAILED) }
        }
        attempt.observation.record(AidlStage.UNREGISTER_PENDING)
        try {
            attempt.io.execute { unregister(attempt) }
        } catch (_: RejectedExecutionException) {
            attempt.observation.record(AidlStage.UNREGISTER_QUEUE_REJECTED)
        }
        attempt.io.shutdown()
    }

    // IO thread only, after any in-flight register has returned.
    private fun unregister(attempt: Attempt) {
        if (attempt.registerAttempted) {
            attempt.registerAttempted = false
            try {
                attempt.observation.record(AidlStage.UNREGISTER_STARTED)
                val remote = attempt.remote
                val result = remote?.unregisterListener(attempt.listener)
                attempt.observation.record(when (result) {
                    true -> AidlStage.UNREGISTER_TRUE
                    false -> AidlStage.UNREGISTER_FALSE
                    null -> AidlStage.UNREGISTER_NO_REMOTE
                })
            } catch (_: DeadObjectException) {
                attempt.observation.record(AidlStage.UNREGISTER_BINDER_DEAD)
            } catch (_: Exception) {
                attempt.observation.record(AidlStage.UNREGISTER_EXCEPTION)
            }
        } else {
            attempt.observation.record(AidlStage.UNREGISTER_NOT_REQUIRED)
        }
        if (attempt.deathLinked) {
            try { attempt.remote?.asBinder()?.unlinkToDeath(attempt.deathRecipient, 0) } catch (_: Exception) { }
            attempt.deathLinked = false
        }
        attempt.lease = null
        attempt.remote = null
        publishObservation(attempt)
    }

    private fun publishObservation(attempt: Attempt) {
        main.post { if (lastObservation === attempt.observation) emit() }
    }

    private fun fail(attempt: Attempt?, failure: AidlFailureKind, code: Int? = null) {
        if (attempt != null && active !== attempt) return
        release()
        diagnostics.withdrawAll()
        snapshot = snapshot.copy(phase = "FAILED", failure = failure, errorCode = code, navigation = diagnostics.state)
        emit()
    }

    private fun update(phase: String) {
        snapshot = snapshot.copy(phase = phase)
        emit()
    }

    private fun emit() {
        snapshot = snapshot.copy(observation = lastObservation?.safeSummary())
        if (snapshot.phase != lastLoggedPhase) {
            Log.i("MotoNavDirectAidl", snapshot.safeSummary())
            lastLoggedPhase = snapshot.phase
        }
        onStatus(snapshot)
    }

    fun close() {
        stop()
    }

    companion object {
        // Replacement clients must not reuse an earlier navigation query identity.
        private val requestId = AtomicInteger(java.security.SecureRandom().nextInt(1_000_000_000) + 1)
        private val SERVICE = ComponentName("com.autonavi.minimap", "com.amap.bundle.wearable.connect.glass.AmapLinkService")
        private const val CONTROL_DESCRIPTOR = "com.amap.linksdk.aidldefine.ILinkSdkControl"
    }
}

data class DirectAidlStatus(
    val phase: String,
    val failure: AidlFailureKind? = null,
    val errorCode: Int? = null,
    val serverVersion: String? = null,
    val callbackCount: Int = 0,
    val type4Count: Int = 0,
    val lastTypes: List<Int> = emptyList(),
    val navigation: DiagnosticState = DiagnosticState(),
    val observation: String? = null
) {
    fun safeSummary() = "DIRECT_AIDL phase=$phase failure=$failure code=$errorCode callbacks=$callbackCount type4=$type4Count ${observation ?: ""}"
    override fun toString() = safeSummary()
}
