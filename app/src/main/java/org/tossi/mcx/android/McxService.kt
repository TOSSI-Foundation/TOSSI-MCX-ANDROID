// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.tossi.mcx.core.FloorState
import org.tossi.mcx.core.Urgency
import org.tossi.mcx.core.CallState
import org.tossi.mcx.core.ClientState
import org.tossi.mcx.core.DataFile
import org.tossi.mcx.core.DataMessage
import org.tossi.mcx.core.DataStatus
import org.tossi.mcx.core.McxClient
import org.tossi.mcx.core.McxException
import org.tossi.mcx.core.McxLog
import org.tossi.mcx.core.Registration
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * The microphone foreground service that owns the one [McxClient] of the app, one per signed-in user: it registers
 * with the [Session] from the [TokenVault], holds a partial wake lock and call audio only while in a call, and asks
 * for a new sign-in when the token expires or the server refuses it. The UI binds to [LocalBinder] and reads [state].
 *
 * Reconnect has one owner, the client: it retries a lost flow or a failed REGISTER with its own backoff and rejoins
 * the call the loss ended. The service never rebuilds the client to reconnect; it only tells it about a new default
 * network ([McxClient.networkChanged]) and acts when the client gives up (Failed with no retryAt): 401 and 403 ask
 * for a sign-in, anything else stops the service with the reason.
 */
class McxService : Service() {

    inner class LocalBinder : Binder() {
        val service: McxService get() = this@McxService
    }

    private val binder = LocalBinder()
    // an exception that escapes a service task is logged (class only) and ends that task, never the process
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> AppLog.failure("service task failed", e) },
    )
    private val _state = MutableStateFlow(McxUiState())
    val state: StateFlow<McxUiState> = _state.asStateFlow()

    private lateinit var vault: TokenVault
    private lateinit var affiliations: Affiliations
    private lateinit var network: NetworkWatcher
    private lateinit var notifications: ServiceNotifications
    private lateinit var audio: AudioRouting
    private lateinit var wakeLock: PowerManager.WakeLock

    private val control = Mutex()   // start and shutdown, one at a time
    private val operation = Mutex() // join and leave, one at a time

    @Volatile private var provisioning: Provisioning? = null
    @Volatile private var session: Session? = null
    @Volatile private var client: McxClient? = null
    private var clientScope: CoroutineScope? = null
    private var clientWatch: Job? = null
    private var starting: Job? = null // the first REGISTER of the client
    private var expiry: Job? = null
    private var inCall = false
    @Volatile private var lastStartId = 0 // stopSelf(lastStartId) never cancels a start that came after it

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        vault = TokenVault(this)
        affiliations = Affiliations(this)
        audio = AudioRouting(this)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TossiMcx:call")
            .apply { setReferenceCounted(false) }
        notifications = ServiceNotifications(this) { uri -> provisioning?.groupName(uri) ?: uri }
        network = NetworkWatcher(this) { client?.networkChanged() }
        network.start()
        running = true
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_OFFLINE -> goOffline()
            ACTION_LEAVE -> if (client != null) leaveGroup() else stopSelf(startId) // a stale notification
            ACTION_PTT -> if (client != null) togglePtt() else stopSelf(startId)
            else -> if (enterForeground()) {
                scope.launch { begin() }
            } else {
                stopSelf()
            }
        }
        // restarted by Android when its process was killed (a phone that clears the app from the background, low
        // memory): back online with no tap. Started from the background it receives only (no microphone) until the
        // app is opened (ensureMicrophone); Go offline and Sign out stop it for good (stopSelf)
        return START_STICKY
    }

    /**
     * The user swiped the app away: the phone stays online, as a radio put in a pocket does: its groups' calls still
     * ring in and play, messages still arrive. Only Go offline and Sign out take it off the network.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        AppLog.info("app swiped away: staying online")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        network.stop()
        starting?.cancel()
        expiry?.cancel()
        clientWatch?.cancel()
        client?.let { c ->
            try {
                c.close()
            } catch (e: Exception) {
                AppLog.failure("client close failed", e)
            }
        }
        client = null
        clientScope?.cancel()
        onCallChanged(null)
        scope.cancel()
        super.onDestroy()
    }

    // ---- the UI's commands ----

    fun joinGroup(uri: String) {
        val prov = provisioning ?: return
        if (!isKnownGroup(uri)) return // the UI only offers known groups
        scope.launch {
            if (!operation.tryLock()) return@launch // a second tap while joining
            try {
                val c = client ?: return@launch
                c.joinGroup(uri)
                _state.value.mcpttId?.let { affiliations.affiliate(it, uri) } // joined again after restarts
                AppLog.info("joined group")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("join failed", e)
                publish { it.copy(status = "Could not join ${prov.groupName(uri)}: ${describe(e)}") }
            } finally {
                operation.unlock()
            }
        }
    }

    /**
     * Starts a call that invites people: a pre-arranged group call of groupUri (broadcast: only this user talks), with
     * an urgency (an emergency call takes the floor from lower talkers); or, with a user's URI and private, a private
     * call. The server invites the others; this user holds the floor first.
     */
    fun startCall(uri: String, private: Boolean = false, broadcast: Boolean = false, urgency: Urgency = Urgency.Normal) {
        val prov = provisioning ?: return
        if (!private && !isKnownGroup(uri)) return
        scope.launch {
            if (!operation.tryLock()) return@launch
            try {
                val c = client ?: return@launch
                if (private) c.startPrivateCall(uri, urgency) else c.startGroupCall(uri, broadcast, urgency)
                AppLog.info("call started", "kind=${if (private) "private" else if (broadcast) "broadcast" else "prearranged"} urgency=$urgency")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("call start failed", e)
                showNotice("Could not start the call: ${describe(e)}")
            } finally {
                operation.unlock()
            }
        }
    }

    /** Raises (or cancels) an emergency alert to groupUri's members, and with raise also starts the emergency call. */
    fun emergency(groupUri: String, raise: Boolean = true) {
        val prov = provisioning ?: return
        if (!isKnownGroup(groupUri)) return
        scope.launch {
            val c = client ?: return@launch
            try {
                c.sendEmergencyAlert(groupUri, raise)
                AppLog.warn(if (raise) "emergency alert raised" else "emergency alert cancelled")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("emergency alert failed", e)
                publish { it.copy(status = "The emergency alert was not sent: ${describe(e)}") }
            }
            if (raise && c.state.value.call?.urgency != Urgency.Emergency) startCall(groupUri, urgency = Urgency.Emergency)
        }
    }

    // ---- live groups (GMS) and affiliation ----

    private var gmsJob: Job? = null
    private var gmsEtag: String? = null

    /** Fetches the user's groups now and every GROUPS_EVERY_MS while registered; publishes the affiliation. */
    private fun startGroupSync(c: McxClient) {
        gmsJob?.cancel()
        gmsJob = scope.launch {
            while (true) {
                syncGroups(c)
                delay(GROUPS_EVERY_MS)
            }
        }
    }

    private suspend fun syncGroups(c: McxClient) {
        val prov = provisioning ?: return
        val s = session ?: return
        try {
            GmsClient(prov).fetch(s, gmsEtag)?.let { r ->
                gmsEtag = r.etag
                publish { it.copy(groups = r.groups) }
                AppLog.info("groups from the server", "count=${r.groups.size}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.failure("group list not fetched", e) // the provisioned groups stay in use
        }
        applyAffiliation(c)
    }

    /**
     * Every known group the user did not switch off is listened to (the client publishes it, and again with each
     * registration), in the list's order (the scan order); the selected group is the one chosen, else the first.
     */
    private fun applyAffiliation(c: McxClient) {
        val id = _state.value.mcpttId ?: return
        val muted = affiliations.muted(id)
        val all = allGroups()
        val selected = affiliations.selected(id)?.takeIf { it in all } ?: all.firstOrNull()
        publish { it.copy(muted = muted, selected = selected) }
        val scan = all.filterNot { it in muted }
        c.setAffiliation(scan)
        c.setScan(selected, scan)
    }

    private fun allGroups(): List<String> =
        (_state.value.groups.map { it.uri } + (provisioning?.groups?.map { it.uri } ?: emptyList())).distinct()

    /** The group the PTT talks on (the channel knob): kept for this user on this phone. */
    fun selectGroup(groupUri: String) {
        val id = _state.value.mcpttId ?: return
        if (!isKnownGroup(groupUri)) return
        affiliations.setSelected(id, groupUri)
        client?.let { applyAffiliation(it) } ?: publish { it.copy(selected = groupUri) }
    }

    private fun selectedGroup(): String? = _state.value.selected ?: allGroups().firstOrNull()

    /** "Listen" for a group switched on or off: its group calls ring this phone, or not. */
    fun setListening(groupUri: String, on: Boolean) {
        val id = _state.value.mcpttId ?: return
        val muted = affiliations.muted(id).toMutableSet()
        if (on) muted.remove(groupUri) else muted.add(groupUri)
        affiliations.setMuted(id, muted)
        client?.let { applyAffiliation(it) } ?: publish { it.copy(muted = muted) }
    }

    /**
     * The user leaves a group: this phone stops hearing it (no longer affiliated: its calls do not ring here) and, if
     * in its call, hangs up. Membership stays the administrator's; Rejoin (setListening on) listens again.
     */
    fun leaveGroup(groupUri: String) {
        setListening(groupUri, false)
        if (_state.value.call?.groupUri == groupUri) leaveGroup()
    }

    /** A group the app may use: provisioned, or listed by the server. */
    private fun isKnownGroup(uri: String): Boolean =
        provisioning?.isProvisionedGroup(uri) == true || _state.value.groups.any { it.uri == uri }

    /** The user hangs up the call: the server does not ring them into it again (its next call, or their PTT, does). */
    fun leaveGroup() {
        _state.value.mcpttId?.let { affiliations.deaffiliate(it) }
        scope.launch {
            operation.withLock {
                val c = client ?: return@launch
                quietly("leave failed") { c.leaveGroup(byUser = true) }
            }
        }
    }

    /**
     * PTT, as on a radio: in a call it asks for (or lets go of) the floor of that call; in none, a press starts a
     * group call on the selected group, which rings in everyone listening to it, and this user talks first.
     */
    fun pushToTalk(pressed: Boolean) {
        val c = client ?: return
        c.pushToTalk(pressed)
        if (!pressed || c.state.value.call != null) return
        val g = selectedGroup()
        if (g == null) {
            showNotice("Choose a group to talk on.")
            return
        }
        startCall(g)
    }

    /** The notification's and a headset's Talk / Stop talking: the floor when the user has none, else lets it go. */
    private fun togglePtt() {
        val floor = client?.state?.value?.call?.floor
        pushToTalk(floor == null || floor == FloorState.NoPermission || floor == FloorState.PendingRelease)
    }

    /** Takes an alert off this phone's list (seen); an emergency is ended only by its raiser (emergency(raise=false)). */
    fun dismissAlert(groupUri: String, from: String) {
        client?.dismissAlert(groupUri, from)
    }

    /** Moves to the call going on in groupUri (one this phone was busy for), leaving the current one. */
    fun switchTo(groupUri: String) {
        if (!isKnownGroup(groupUri)) return
        scope.launch {
            if (!operation.tryLock()) return@launch
            try {
                client?.switchTo(groupUri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("switch failed", e)
                showNotice(if (e is McxException && e.code == 404) "That call has ended." else "Could not switch: ${describe(e)}")
            } finally {
                operation.unlock()
            }
        }
    }

    /**
     * SOS, always: an emergency alert to the group of the call this user is in (else the selected group), and an
     * emergency call there: the call in progress is raised to one (everyone in it sees it), or one starts. Their PTT
     * then takes the floor before anyone else's; the microphone is never opened without a press.
     */
    fun sos() {
        val inCall = _state.value.call?.groupUri?.takeIf { isKnownGroup(it) }
        val g = inCall ?: selectedGroup() ?: run {
            showNotice("No group to send the emergency to.")
            return
        }
        scope.launch {
            val c = client ?: return@launch
            try {
                c.sendEmergencyAlert(g, true)
                AppLog.warn("emergency alert raised")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("emergency alert failed", e)
                showNotice("The emergency alert was not sent: ${describe(e)}")
            }
            val call = c.state.value.call
            try {
                when {
                    call == null -> c.startGroupCall(g, urgency = Urgency.Emergency) // the floor is theirs as they press PTT
                    call.groupUri == g -> c.raiseUrgency(Urgency.Emergency)
                    else -> Unit // a private call: the alert went to the group; the call is not cut
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("emergency call failed", e)
                showNotice("The emergency call did not start: ${describe(e)}")
            }
        }
    }

    // a passing remark: shown for NOTICE_MS, then gone (an error that lasts stays in status)
    private var noticeJob: Job? = null
    private var lastNoticeAt = 0L

    private fun showNotice(text: String) {
        publish { it.copy(notice = text) }
        noticeJob?.cancel()
        noticeJob = scope.launch {
            delay(NOTICE_MS)
            publish { it.copy(notice = null) }
        }
    }

    /** Leaves, de-registers and stops; the session stays so the user can come back without the password. */
    fun goOffline() {
        setWantsOnline(this, false)
        OnlineJob.cancelAll(this)
        shutdown(ServicePhase.Stopped, null, clearSession = false)
    }

    /** Leaves, de-registers, forgets the session and stops. */
    /** Signs out: the session and this user's message history leave the phone (a device may change hands). */
    fun signOut() {
        setWantsOnline(this, false)
        OnlineJob.cancelAll(this)
        saveJob?.cancel()
        _state.value.mcpttId?.let { id -> scope.launch(Dispatchers.IO) { messageStore.clear(id) } }
        shutdown(ServicePhase.Stopped, null, clearSession = true)
    }

    // ---- PTT buttons (taught keys come from the activity; these work with the screen off too) ----

    private var mediaSession: android.media.session.MediaSession? = null
    private var vendorPtt: android.content.BroadcastReceiver? = null
    @Volatile private var pttKeys = PttKeyConfig()

    /** The button settings changed (the PTT button screen): the media button follows. */
    fun reloadPttKeys() {
        pttKeys = PttKeyStore(applicationContext).load()
        val prov = provisioning
        if (client != null && prov != null) {
            stopButtons()
            try {
                startButtons(prov)
            } catch (e: Exception) {
                AppLog.failure("PTT buttons not set up", e)
            }
        }
    }

    /** What a PTT button asks: hold-to-talk press and release, or a toggle. */
    fun pttAct(a: PttAct) = when (a) {
        PttAct.Press -> pushToTalk(true)
        PttAct.Release -> pushToTalk(false)
        PttAct.Toggle -> togglePtt()
    }

    private fun startButtons(prov: Provisioning) {
        pttKeys = PttKeyStore(applicationContext).load()
        if (pttKeys.mediaButton && mediaSession == null) {
            // a Bluetooth headset's or speaker-mic's button reaches the active media session, screen off or not
            val s = android.media.session.MediaSession(this, "tossi-mcx-ptt")
            // its callback on the main thread: this service's coroutines run on threads without a Looper
            s.setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val ev = intent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    val act = PttRules.onMediaButton(pttKeys, ev.keyCode, ev.action == android.view.KeyEvent.ACTION_DOWN, ev.repeatCount)
                    act?.let(::pttAct)
                    return act != null || PttRules.onMediaButton(pttKeys, ev.keyCode, true, 0) != null // its up too
                }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
            s.setPlaybackState(android.media.session.PlaybackState.Builder()
                .setActions(android.media.session.PlaybackState.ACTION_PLAY_PAUSE)
                .setState(android.media.session.PlaybackState.STATE_PLAYING, 0, 1f).build())
            s.isActive = true
            mediaSession = s
        }
        if (vendorPtt == null && (prov.pttDownActions.isNotEmpty() || prov.pttUpActions.isNotEmpty())) {
            val r = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context, intent: Intent) {
                    when (intent.action) {
                        in prov.pttDownActions -> pushToTalk(true)
                        in prov.pttUpActions -> pushToTalk(false)
                    }
                }
            }
            val filter = android.content.IntentFilter().apply { (prov.pttDownActions + prov.pttUpActions).forEach(::addAction) }
            androidx.core.content.ContextCompat.registerReceiver(this, r, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
            vendorPtt = r
            AppLog.warn("vendor PTT broadcasts on", "actions=${prov.pttDownActions.size + prov.pttUpActions.size}")
        }
    }

    private fun stopButtons() {
        mediaSession?.let {
            it.isActive = false
            it.release()
        }
        mediaSession = null
        vendorPtt?.let { runCatching { unregisterReceiver(it) } }
        vendorPtt = null
    }

    // ---- MCVideo ----

    private val videoSink = SurfaceVideoSink()
    private var camera: CameraVideoSource? = null

    /** The other camera (front <-> back), now if video is being sent. */
    fun flipCamera() {
        camera?.flip()
    }

    fun canFlipCamera(): Boolean = camera?.canFlip() == true

    /** Whether Android lets the emergency screen show over the lock screen (Android 14 asks the user). */
    fun canShowFullScreen(): Boolean = notifications.canShowFullScreen()

    /**
     * The Broadcast button, held like PTT: pressed with no call, a broadcast call starts on the talk group and this user
     * holds the floor; let go, the broadcast is over (the server ends it). In a call it is the PTT of that call.
     */
    fun broadcastPtt(pressed: Boolean) {
        val c = client ?: return
        c.pushToTalk(pressed)
        if (!pressed || c.state.value.call != null) return
        val g = selectedGroup() ?: run {
            showNotice("Choose a group to broadcast to.")
            return
        }
        startCall(g, broadcast = true)
    }

    /** Where this phone's own camera picture is drawn while it sends (the video screen's preview); null: none. */
    fun setCameraPreview(surface: android.view.Surface?) {
        camera?.setPreview(surface)
    }

    /** The video counters of the call: frames sent, frames shown, keyframes asked for (for the video screen). */
    fun videoStats() = client?.mediaStats()

    /** Where received video is drawn (the video screen's surface); null: not on screen now. */
    fun setVideoSurface(surface: android.view.Surface?) = videoSink.setSurface(surface)

    /** Joins the group's video call (startCall true: starts a pre-arranged one, the members invited). */
    fun joinVideo(groupUri: String, startCall: Boolean = false) {
        if (!isKnownGroup(groupUri)) return
        scope.launch {
            val c = client ?: return@launch
            try {
                if (startCall) c.startVideoCall(groupUri) else c.joinVideo(groupUri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("video call not joined", e)
                publish { it.copy(status = "Video call not joined: " + describe(e)) }
            }
        }
    }

    /** The send-video button: pressed (ask to transmit) or let go. Needs the camera permission. */
    fun transmitVideo(on: Boolean) {
        if (on && !cameraGranted()) {
            publish { it.copy(status = "Allow the camera to send video.") }
            return
        }
        if (on) runCatching { // the camera type joins the foreground service now that it is allowed
            startForeground(ServiceNotifications.ID, notifications.build(_state.value), foregroundTypes())
        }
        client?.transmitVideo(on)
    }

    fun leaveVideo() {
        scope.launch { client?.leaveVideo() }
    }

    // ---- MCData: short messages and files ----

    private val messageStore by lazy { MessageStore(applicationContext) }
    private var saveJob: Job? = null
    private var seenMessages = HashSet<String>() // messages already notified (or restored)
    @Volatile private var openThread: String? = null // the conversation the user is looking at

    /** Sends a text to a group the app knows, or to a person. */
    fun sendText(thread: String, group: Boolean, text: String) {
        val t = text.trim()
        if (t.isEmpty() || (group && !isKnownGroup(thread))) return
        scope.launch {
            val c = client ?: return@launch
            try {
                c.sendText(thread, group, t)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("message not sent", e)
                publish { it.copy(status = "Message not sent: " + describe(e)) }
            }
        }
    }

    /** Uploads the file the user picked (a content URI) and sends it to the group or person. */
    fun sendFile(thread: String, group: Boolean, uri: Uri) {
        if (group && !isKnownGroup(thread)) return
        scope.launch {
            val c = client ?: return@launch
            val prov = provisioning ?: return@launch
            val s = session ?: return@launch
            try {
                val (name, size) = withContext(Dispatchers.IO) { describeFile(uri) }
                if (size > FilesClient.MAX_FILE) {
                    publish { it.copy(status = "File too large: at most ${FilesClient.MAX_FILE shr 20} MiB") }
                    return@launch
                }
                val type = contentResolver.getType(uri) ?: "application/octet-stream"
                publish { it.copy(status = "Sending $name ...") }
                val up = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { FilesClient(prov).upload(s, it, size, name, type) }
                } ?: throw java.io.IOException("the file cannot be read")
                c.sendFile(thread, group, DataFile(up.url, name, type, up.size), up.sha256)
                publish { it.copy(status = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("file not sent", e)
                publish { it.copy(status = "File not sent: " + (e.message?.let(::clean)?.ifEmpty { null } ?: describe(e))) }
            }
        }
    }

    /** Saves the file of message id to dest (where the user chose); its sender hears it was downloaded. */
    fun download(id: String, dest: Uri) {
        scope.launch {
            val m = _state.value.messages.firstOrNull { it.id == id } ?: return@launch
            val f = m.file ?: return@launch
            val prov = provisioning ?: return@launch
            val s = session ?: return@launch
            try {
                publish { it.copy(status = "Downloading ${f.name} ...") }
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(dest, "wt")?.use { FilesClient(prov).download(s, f.url, it) }
                        ?: throw java.io.IOException("the place chosen cannot be written")
                }
                client?.fileDownloaded(id)
                publish { it.copy(status = "Saved ${f.name}") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure("file not downloaded", e)
                publish { it.copy(status = "Download failed: " + (e.message?.let(::clean)?.ifEmpty { null } ?: describe(e))) }
            }
        }
    }

    /** The user opened a conversation (null: closed it): its unread texts are read, and their senders told. */
    fun openThread(thread: String?) {
        openThread = thread
        if (thread == null) return
        notifications.cancelMessages()
        val c = client ?: return
        _state.value.messages.filter { it.thread == thread && !it.outgoing && it.status == DataStatus.Received && it.file == null }
            .forEach { c.markRead(it.id) }
    }

    /** Saves the history (a moment later, once for a burst of changes) and notifies new messages. */
    private fun onMessagesChanged(c: McxClient, list: List<DataMessage>) {
        val id = _state.value.mcpttId ?: session?.mcpttId ?: return
        saveJob?.cancel()
        saveJob = scope.launch(Dispatchers.IO) {
            delay(SAVE_DELAY_MS)
            messageStore.save(id, list)
        }
        for (m in list) {
            if (m.outgoing || !seenMessages.add(m.id) || m.status != DataStatus.Received) continue
            if (m.thread == openThread) {
                if (m.file == null) c.markRead(m.id)
                continue
            }
            val where = if (m.group) groupNameOf(m.thread) else contactName(m.from)
            val who = if (m.group) contactName(m.from) + ": " else ""
            notifications.message(where, who + (m.text ?: "File: ${m.file?.name}"))
        }
    }

    private fun groupNameOf(uri: String): String =
        _state.value.groups.firstOrNull { it.uri == uri }?.name ?: provisioning?.groupName(uri) ?: "a group"

    private fun contactName(uri: String): String =
        provisioning?.contacts?.firstOrNull { UserIds.sameUser(it.uri, uri) }?.name ?: UserIds.mask(uri)

    /** The display name and size of a picked file. */
    private fun describeFile(uri: Uri): Pair<String, Long> {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0)?.takeIf { it.isNotBlank() } ?: "file"
                val size = if (c.isNull(1)) -1L else c.getLong(1)
                return name to size
            }
        }
        return "file" to -1L
    }

    // ---- lifecycle ----

    /** The foreground service's types: the microphone always, the camera once the user allowed it (Android 14 asks). */
    private fun foregroundTypes(): Int = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
        (if (cameraGranted()) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)

    private fun cameraGranted() = checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED

    @Volatile private var micForeground = false // the foreground service holds the microphone type

    /**
     * Into the foreground: with the microphone (and camera) when Android allows it (the app is on screen), else, as
     * after a restart by the system, a boot or an update, receiving only: calls, alerts and messages still come in
     * and play; the microphone joins when the app is opened (ensureMicrophone).
     */
    private fun enterForeground(): Boolean {
        val n = notifications.build(_state.value.copy(registration = Registration.Registering))
        for ((types, mic) in listOf(foregroundTypes() to true, receiveOnlyTypes() to false)) {
            try {
                startForeground(ServiceNotifications.ID, n, types)
                notifications.posting = true
                micForeground = mic
                if (!mic) AppLog.warn("online without the microphone until the app is opened")
                return true
            } catch (e: Exception) { // without RECORD_AUDIO; the microphone from the background (Android 14)
                AppLog.failure(if (mic) "foreground start with the microphone refused" else "foreground start refused", e)
            }
        }
        publish { it.copy(phase = ServicePhase.Stopped, status = "Open the app and allow the microphone to go online.") }
        return false
    }

    /** The foreground type of a service started from the background: a long-running PTT client, no microphone. */
    private fun receiveOnlyTypes(): Int =
        if (android.os.Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

    /** The app is on screen: the service takes the microphone again if it runs without it. */
    fun ensureMicrophone() {
        if (micForeground || !notifications.posting) return
        try {
            startForeground(ServiceNotifications.ID, notifications.build(_state.value), foregroundTypes())
            micForeground = true
            AppLog.info("microphone back: the app was opened")
        } catch (e: Exception) {
            AppLog.failure("microphone not taken", e)
        }
    }

    private suspend fun begin() = control.withLock {
        // a shutdown that ran just before this start took the service out of the foreground: enter it again
        if (!notifications.posting && !enterForeground()) {
            stopSelf(lastStartId)
            return@withLock
        }
        val prov = provisioning ?: try {
            withContext(Dispatchers.IO) { Provisioning.load(applicationContext) }.also { provisioning = it }
        } catch (e: ProvisioningException) {
            shutdownLocked(ServicePhase.Stopped, e.message, clearSession = false)
            return@withLock
        }
        val stored = withContext(Dispatchers.IO) { vault.load() }
        if (stored == null) {
            shutdownLocked(ServicePhase.SignInRequired, "Sign in to continue.", clearSession = true)
            return@withLock
        }
        val s = fresh(stored, prov) ?: return@withLock
        val previous = session
        session = s
        scheduleExpiry(s)
        val current = client
        if (current != null && previous != null && UserIds.sameUser(previous.mcpttId, s.mcpttId) &&
            !givenUp(current.state.value)
        ) {
            try {
                current.updateToken(s.accessToken) // same user, fresh token: the flow and the call go on
                return@withLock
            } catch (e: IllegalArgumentException) {
                AppLog.failure("token update refused", e) // a new client below tries it and asks for a sign-in
            }
        }
        closeClient()
        setWantsOnline(this, true) // back by itself after a reboot or an update, until Go offline or Sign out
        OnlineJob.watch(this) // ... and when a network comes while the service is not running
        _state.value = McxUiState(phase = ServicePhase.Running, mcpttId = s.mcpttId, registration = Registration.Registering)
        notifications.update(_state.value)
        AppLog.info("service online", "id=${UserIds.mask(s.mcpttId)} groups=${prov.groups.size}")
        val c = newClient(prov)
        starting = scope.launch { firstRegister(c, s) }
    }

    /** The first REGISTER. From then on the client recovers by itself and [onClientState] follows it. */
    private suspend fun firstRegister(c: McxClient, s: Session) {
        try {
            c.register(s.accessToken, s.mcpttId)
            AppLog.info("registered", "id=${UserIds.mask(s.mcpttId)}")
            // the server rings this phone into the calls running in its groups (late entry): no chat call is joined
            // by itself any more (one could be left with nobody in it)
            affiliations.deaffiliate(s.mcpttId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McxException) {
            AppLog.warn("register failed", "code=${e.code}") // the client's state says whether it retries
        } catch (e: IllegalArgumentException) { // a stored token or ID the client cannot use
            AppLog.failure("register failed", e)
            shutdown(ServicePhase.SignInRequired, "Sign in again.", clearSession = true) { client === c }
        }
    }

    private fun newClient(prov: Provisioning): McxClient {
        val cs = CoroutineScope(SupervisorJob(scope.coroutineContext.job) + Dispatchers.Default)
        val c = McxClient(
            prov.clientConfig(),
            TlsConnector(prov.sslContext),
            AndroidUdpFactory(listOf(prov.sipHost)),
            MicInput(applicationContext),
            SpeakerOutput(),
            cs,
            log = McxLog { level, message -> AppLog.engine(level, message) },
            videoIn = (camera ?: CameraVideoSource(applicationContext).also { camera = it }),
            videoOut = videoSink,
        )
        clientScope = cs
        client = c
        session?.mcpttId?.let { id -> // the history kept on the phone; what it holds is not notified again
            val saved = messageStore.load(id)
            seenMessages = saved.mapTo(HashSet()) { it.id }
            c.restoreMessages(saved)
        }
        clientWatch = scope.launch { c.state.collect { onClientState(c, it) } }
        // the PTT accessories last, and never fatal: a button that cannot be set up must not keep PTT offline
        try {
            startButtons(prov)
        } catch (e: Exception) {
            AppLog.failure("PTT buttons not set up", e)
        }
        return c
    }

    private suspend fun closeClient() {
        stopButtons()
        gmsJob?.cancel()
        gmsJob = null
        starting?.cancel()
        starting = null
        clientWatch?.cancel()
        clientWatch = null
        val c = client ?: return
        client = null
        withContext(Dispatchers.IO + NonCancellable) {
            try {
                c.close()
            } catch (e: Exception) {
                AppLog.failure("client close failed", e)
            }
        }
        clientScope?.cancel()
        clientScope = null
        onCallChanged(null)
        publish { it.copy(registration = Registration.Unregistered, call = null) }
    }

    /** onlyIf runs under the control lock: a late trigger for a client or session already replaced does nothing. */
    private fun shutdown(phase: ServicePhase, status: String?, clearSession: Boolean, onlyIf: () -> Boolean = { true }) {
        scope.launch { control.withLock { if (onlyIf()) shutdownLocked(phase, status, clearSession) } }
    }

    private suspend fun shutdownLocked(phase: ServicePhase, status: String?, clearSession: Boolean) {
        expiry?.cancel()
        expiry = null
        starting?.cancelAndJoin() // it holds the client's operation lock that unregister() needs
        starting = null
        client?.let { c ->
            withContext(NonCancellable) {
                withTimeoutOrNull(GOODBYE_TIMEOUT_MS) {
                    if (c.state.value.call != null) quietly("leave failed") { c.leaveGroup(byUser = false) }
                    if (c.state.value.registration == Registration.Registered) quietly("unregister failed") { c.unregister() }
                }
            }
        }
        closeClient()
        val id = session?.mcpttId
        session = null
        if (clearSession) withContext(Dispatchers.IO) { vault.clear() }
        _state.value = McxUiState(phase = phase, mcpttId = if (clearSession) null else id, status = status)
        notifications.cancelRenewReminder()
        notifications.posting = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
        AppLog.info("service stopped", "phase=$phase")
        // stopped by itself (the server refused) while the user is still online by choice: back when a network is there
        if (phase == ServicePhase.Stopped && wantsOnline(this)) OnlineJob.retrySoon(this)
    }

    /**
     * A stored session ready to use: renewed first when its access token has run out (the app was closed for a
     * while). Null when it cannot be: the service has then stopped and said why (signed out, or try again).
     */
    private suspend fun fresh(s: Session, prov: Provisioning): Session? {
        if (s.isValid(System.currentTimeMillis(), RENEW_LEAD_MS) || !s.renewable) return s
        return try {
            val n = IdmsLogin(prov).refresh(s)
            withContext(Dispatchers.IO) { vault.save(n) }
            n
        } catch (e: IdmsRenewalRefused) {
            shutdownLocked(ServicePhase.SignInRequired, e.message, clearSession = true)
            null
        } catch (e: IdmsException) {
            if (s.isValid(System.currentTimeMillis())) return s // still good for a while: renewal is retried later
            shutdownLocked(ServicePhase.Stopped, "Could not renew the sign-in: ${e.message} Go online to try again.", clearSession = false)
            null
        }
    }

    /**
     * The server ends the registration and the call at token expiry. With a refresh token the app renews quietly
     * RENEW_LEAD_MS before it (retrying a passing failure every 30 s); the new token goes to updateToken(), which
     * re-registers on the same flow without dropping the call. Without one, or when the IdMS refuses the renewal,
     * the user is asked to sign in again (banner + notification), and at expiry the service stops for a sign-in.
     */
    private fun scheduleExpiry(s: Session) {
        expiry?.cancel()
        notifications.cancelRenewReminder()
        publish { it.copy(renewBy = null) }
        expiry = scope.launch {
            delay((s.expiresAtMillis - RENEW_LEAD_MS - System.currentTimeMillis()).coerceAtLeast(0))
            val prov = provisioning
            while (s.renewable && prov != null && s.isValid(System.currentTimeMillis(), RENEW_RETRY_STOP_MS)) {
                try {
                    val n = IdmsLogin(prov).refresh(s)
                    withContext(Dispatchers.IO) { vault.save(n) }
                    AppLog.info("session renewed quietly")
                    scope.launch { begin() } // takes the stored session: updateToken on the same flow, next renewal
                    return@launch
                } catch (e: IdmsRenewalRefused) {
                    AppLog.info("renewal refused: asking for a sign-in")
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IdmsException) {
                    delay(RENEW_RETRY_MS) // the network may be back soon
                }
            }
            AppLog.info("session ends soon, asking for a new sign-in")
            publish { it.copy(renewBy = s.expiresAtMillis) }
            notifications.renewReminder(s.expiresAtMillis)
            delay((s.expiresAtMillis - System.currentTimeMillis()).coerceAtLeast(0))
            AppLog.info("session expired")
            shutdown(ServicePhase.SignInRequired, EXPIRED, clearSession = true) { session === s }
        }
    }

    // ---- state ----

    private fun onClientState(c: McxClient, st: ClientState) {
        onCallChanged(st.call)
        val before = _state.value
        if (st.registration == Registration.Registered && before.registration != Registration.Registered) {
            startGroupSync(c)
            OnlineJob.registered(this)
        }
        publish { cur ->
            cur.copy(registration = st.registration, call = st.call, status = statusOf(st, cur.status), alerts = st.alerts,
                messages = st.messages, video = st.video, elsewhere = st.elsewhere)
        }
        st.notice?.let { n ->
            if (st.noticeAt != lastNoticeAt) {
                lastNoticeAt = st.noticeAt
                showNotice(n.replaceFirstChar { it.uppercaseChar() } + if (n.endsWith(".")) "" else ".")
            }
        }
        if (st.messages !== before.messages) onMessagesChanged(c, st.messages)
        // an emergency the user must notice even with the screen off: a new alert, or an emergency call they joined
        st.alerts.firstOrNull()?.let { a ->
            val mine = UserIds.sameUser(a.from, _state.value.mcpttId ?: "")
            val fresh = before.alerts.none { it.groupUri == a.groupUri && it.from == a.from && it.atMillis == a.atMillis }
            // the emergency of every group ended: the alarm stops
            if (!a.active && fresh && st.alerts.none { it.active && !UserIds.sameUser(it.from, _state.value.mcpttId ?: "") }) {
                notifications.cancelEmergency()
            }
            if (a.active && fresh && !mine) { // the raiser's own phone does not alarm
                notifications.emergency("Emergency alert", "${UserIds.mask(a.from)} in ${provisioning?.groupName(a.groupUri) ?: "a group"}")
            }
        }
        val call = st.call
        if (call != null && call.urgency == Urgency.Emergency && before.call?.urgency != Urgency.Emergency &&
            call.caller != null && !UserIds.sameUser(call.caller!!, _state.value.mcpttId ?: "")
        ) {
            notifications.emergency("Emergency call", "${UserIds.mask(call.caller)} in ${provisioning?.groupName(call.groupUri) ?: "a call"}")
        }
        if (givenUp(st)) onGivenUp(c, st)
    }

    /** The client stopped retrying: only the user can help. Retrying here would only repeat a refusal. */
    private fun onGivenUp(c: McxClient, st: ClientState) {
        AppLog.warn("registration given up", "code=${st.failureCode}")
        val (phase, text, clear) = when (st.failureCode) {
            401 -> Triple(
                ServicePhase.SignInRequired,
                if (session?.isValid(System.currentTimeMillis()) == false) EXPIRED
                else "The server did not accept your session. Sign in again.",
                true,
            )
            403 -> Triple(ServicePhase.SignInRequired, "This account may not use TOSSI Core MCX (SIP 403). Sign in with another account.", true)
            else -> Triple(
                ServicePhase.Stopped,
                "Registration stopped: ${st.lastError?.let(::clean)?.ifEmpty { null } ?: "refused"}. Go online to try again.",
                false,
            )
        }
        shutdown(phase, text, clearSession = clear) { client === c }
    }

    /** One line for the UI: the client's last error, and when it retries (it alone retries). */
    private fun statusOf(st: ClientState, previous: String?): String? {
        val error = st.lastError?.let(::clean)?.ifEmpty { null }?.replaceFirstChar { it.uppercaseChar() }
        val retryAt = st.retryAt
        return when {
            retryAt != null && !network.available.value -> "Waiting for a network"
            retryAt != null -> {
                val s = ((retryAt - System.currentTimeMillis()).coerceAtLeast(0) + 999) / 1000
                "${error ?: "Not connected"}. Retrying in $s s."
            }
            error != null -> error
            st.registration == Registration.Registered -> null
            else -> previous
        }
    }

    /** Call audio and the wake lock follow "in a call", nothing else. */
    private fun onCallChanged(call: CallState?) {
        val now = call != null
        synchronized(this) {
            if (now == inCall) return
            inCall = now
        }
        if (now) {
            audio.enterCall()
            wakeLock.acquire(WAKE_LOCK_MAX_MS)
        } else {
            audio.exitCall()
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun publish(change: (McxUiState) -> McxUiState) {
        notifications.update(_state.updateAndGet(change))
    }

    private inline fun quietly(event: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.failure(event, e)
        }
    }

    companion object {
        const val ACTION_START = "org.tossi.mcx.action.START"
        const val ACTION_OFFLINE = "org.tossi.mcx.action.OFFLINE"
        const val ACTION_LEAVE = "org.tossi.mcx.action.LEAVE"
        const val ACTION_PTT = "org.tossi.mcx.action.PTT"
        private const val GOODBYE_TIMEOUT_MS = 3_000L
        private const val WAKE_LOCK_MAX_MS = 4L * 3600 * 1000 // a safety cap: released when the call ends
        private const val EXPIRED = "Your session has expired. Sign in again."

        private const val PREFS = "tossi-mcx-service"

        /** This process runs the service now (OnlineJob starts it only when it does not). */
        @Volatile var running = false

        /** Whether the user is online by choice (not Go offline, not Sign out): a boot or an update brings it back. */
        fun wantsOnline(context: android.content.Context): Boolean =
            context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getBoolean("online", false)

        fun setWantsOnline(context: android.content.Context, on: Boolean) {
            context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putBoolean("online", on).apply()
        }

        /** The client has given up: Failed and no retry planned. */
        fun givenUp(st: ClientState): Boolean = st.registration == Registration.Failed && st.retryAt == null
        const val RENEW_LEAD_MS = 5L * 60 * 1000
        const val NOTICE_MS = 6_000L
        const val GROUPS_EVERY_MS = 120_000L
        const val SAVE_DELAY_MS = 1_000L
        const val RENEW_RETRY_MS = 30_000L
        const val RENEW_RETRY_STOP_MS = 60_000L // give up quiet renewal a minute before expiry: ask the user

        /** A one-line, user-facing reason; never echoes server text beyond a short, printable phrase. */
        fun describe(e: Throwable): String = when (e) {
            is McxException -> {
                val text = e.message?.let(::clean).orEmpty()
                if (e.code == 0) text.ifEmpty { "Not possible now" } else "SIP ${e.code}" + if (text.isEmpty()) "" else " ($text)"
            }
            is SSLException -> "TOSSI Core MCX could not be verified (certificate not from the provisioned CA)"
            is SocketTimeoutException -> "TOSSI Core MCX did not answer in time"
            is ConnectException, is NoRouteToHostException, is UnknownHostException -> "Cannot reach TOSSI Core MCX"
            is SecurityException -> "Microphone permission is missing"
            else -> "Connection error"
        }

        private fun clean(s: String): String = s.filter { it in ' '..'~' }.take(100).trim()
    }
}
