// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tossi.mcx.android.AppLog
import org.tossi.mcx.android.IdmsException
import org.tossi.mcx.android.IdmsLogin
import org.tossi.mcx.android.McxService
import org.tossi.mcx.android.McxUiState
import org.tossi.mcx.android.Provisioning
import org.tossi.mcx.android.ServicePhase
import org.tossi.mcx.android.TokenVault

/**
 * The screens' state and the user's intents. Signs in through [IdmsLogin], keeps the session in the [TokenVault],
 * starts the [McxService] and binds to it (without creating it: the service runs only while started), and maps the
 * service state to [HomeUi]. No blocking work on the main thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class McxViewModel(app: Application) : AndroidViewModel(app) {
    private val vault = TokenVault(app)
    private val provisioning = MutableStateFlow<Provisioning?>(null)
    private val micGranted = MutableStateFlow(hasMic())
    private val backgroundLimited = MutableStateFlow(isBackgroundLimited() || !fullScreenAllowed())
    private val lastCrash = MutableStateFlow(org.tossi.mcx.android.CrashLog.read(app)) // why it closed last time
    private val service = MutableStateFlow<McxService?>(null)

    private val _screen = MutableStateFlow<Screen>(Screen.Loading)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    private val _setup = MutableStateFlow(SetupUi())
    val setup: StateFlow<SetupUi> = _setup.asStateFlow()

    private val _login = MutableStateFlow(LoginUi())
    val login: StateFlow<LoginUi> = _login.asStateFlow()

    private val _password = MutableStateFlow(PasswordUi())
    val password: StateFlow<PasswordUi> = _password.asStateFlow()

    private val serviceState: StateFlow<McxUiState> = service
        .flatMapLatest { it?.state ?: flowOf(McxUiState()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, McxUiState())

    val home: StateFlow<HomeUi> = combine(serviceState, provisioning, micGranted, backgroundLimited, lastCrash) { s, p, mic, bg, crash ->
        HomeMapper.map(s, p?.groups.orEmpty(), mic, p?.contacts.orEmpty(), backgroundLimited = isBackgroundLimited(),
            fullScreenBlocked = !fullScreenAllowed()).copy(lastCrash = crash)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, HomeUi())

    private val videoTick = MutableStateFlow(0L) // once a second while the video screen is open: its counters
    private var videoTicker: kotlinx.coroutines.Job? = null
    val video: StateFlow<VideoUi> = combine(serviceState, provisioning, videoTick) { s, p, _ ->
        val v = HomeMapper.video(s, p?.groups.orEmpty())
        val svc = service.value
        v.copy(counters = v.call?.let { c -> svc?.videoStats()?.let { HomeMapper.videoCounters(c.sending, it) } },
            canFlip = svc?.canFlipCamera() == true)
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, VideoUi())

    private val openThread = MutableStateFlow<String?>(null)

    val messages: StateFlow<MessagesUi> = combine(serviceState, provisioning, openThread) { s, p, t ->
        HomeMapper.messages(s, p?.groups.orEmpty(), p?.contacts.orEmpty(), t)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, MessagesUi())

    private var bound = false
    private var startWhenMicGranted = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service.value = (binder as? McxService.LocalBinder)?.service
        }

        // keep the last service object: its final state says why it stopped (offline, sign in again)
        override fun onServiceDisconnected(name: ComponentName?) {}

        override fun onBindingDied(name: ComponentName?) {
            unbind()
            bind() // so the next start of the service connects again
        }
    }

    init {
        bind()
        viewModelScope.launch { boot() }
        viewModelScope.launch {
            var last: ServicePhase? = null
            serviceState.collect { s ->
                if (s.phase == ServicePhase.SignInRequired && last != ServicePhase.SignInRequired) onSignInRequired(s.status)
                last = s.phase
            }
        }
    }

    // ---- intents ----

    fun signIn(username: String, password: String) {
        val p = provisioning.value ?: return
        if (_login.value.busy) return
        val user = username.trim()
        if (user.isEmpty() || password.isEmpty()) {
            _login.value = LoginUi(error = "Enter your username and password.", username = user)
            return
        }
        val renewal = _login.value.renewal
        _login.value = LoginUi(busy = true, username = user, renewal = renewal)
        viewModelScope.launch {
            try {
                val session = IdmsLogin(p).login(user, password)
                withContext(Dispatchers.IO) {
                    vault.save(session)
                    vault.lastUsername = user
                }
                _login.value = LoginUi(username = user)
                _screen.value = Screen.Home
                goOnline() // a running service takes the new token with updateToken(): same flow, call kept
            } catch (e: CancellationException) {
                throw e
            } catch (e: IdmsException) {
                _login.value = LoginUi(error = e.message, username = user, renewal = renewal)
            } catch (e: Exception) {
                AppLog.failure("sign-in failed", e)
                _login.value = LoginUi(error = "Sign-in failed. Try again.", username = user, renewal = renewal)
            }
        }
    }

    fun openPasswordChange() {
        _password.value = PasswordUi()
        _screen.value = Screen.Password
    }

    fun closePasswordChange() {
        if (_password.value.busy) return
        _screen.value = Screen.Home
    }

    /**
     * Changes the password at the IdMS, then signs in again with the new one: the IdMS ends every sign-in of the
     * account on a change, this phone's too, and the new session keeps it online (same flow, call kept).
     */
    fun changePassword(current: String, new: String, repeat: String) {
        val p = provisioning.value ?: return
        if (_password.value.busy) return
        when {
            new != repeat -> { _password.value = PasswordUi(error = "The new passwords do not match."); return }
            new.length < 8 -> { _password.value = PasswordUi(error = "The new password needs at least 8 characters."); return }
            new == current -> { _password.value = PasswordUi(error = "The new password must differ from the current one."); return }
        }
        _password.value = PasswordUi(busy = true)
        viewModelScope.launch {
            try {
                val (session, user) = withContext(Dispatchers.IO) { vault.load() to vault.lastUsername }
                if (session == null || user.isNullOrEmpty()) {
                    _password.value = PasswordUi(error = "Sign in again first.")
                    return@launch
                }
                val login = IdmsLogin(p)
                login.changePassword(session, current, new)
                val renewed = login.login(user, new)
                withContext(Dispatchers.IO) { vault.save(renewed) }
                _password.value = PasswordUi()
                _screen.value = Screen.Home
                goOnline() // the running service takes the new session: same flow, call kept
            } catch (e: CancellationException) {
                throw e
            } catch (e: IdmsException) {
                _password.value = PasswordUi(error = e.message)
            } catch (e: Exception) {
                AppLog.failure("password change failed", e)
                _password.value = PasswordUi(error = "The password change failed. Try again.")
            }
        }
    }

    /** The session ends soon: show the sign-in form over the running service (it keeps the registration and call). */
    fun startRenewal() {
        _login.update { LoginUi(username = it.username, renewal = true) }
        _screen.value = Screen.Login
    }

    fun cancelRenewal() {
        if (!_login.value.renewal || _login.value.busy) return
        _login.update { it.copy(renewal = false, error = null) }
        _screen.value = Screen.Home
    }

    /** Starts (or refreshes) the service; waits for the microphone permission first (a microphone service needs it). */
    fun goOnline() {
        if (!micGranted.value) {
            startWhenMicGranted = true
            return
        }
        startWhenMicGranted = false
        val app = getApplication<Application>()
        try {
            app.startForegroundService(Intent(app, McxService::class.java).setAction(McxService.ACTION_START))
            bind()
        } catch (e: Exception) { // e.g. not allowed while the app is in the background
            AppLog.failure("service start refused", e)
        }
    }

    fun goOffline() {
        service.value?.goOffline()
    }

    fun signOut() {
        if (serviceState.value.phase == ServicePhase.Running) service.value?.signOut()
        viewModelScope.launch { withContext(Dispatchers.IO) { vault.clear() } }
        _login.update { LoginUi(username = it.username) }
        _screen.value = Screen.Login
    }

    /** A setup code (pasted, or a link opened from the NMS's QR code): checked, then the server it names is shown to confirm. */
    fun checkSetup(code: String) {
        _setup.update { it.copy(code = code, busy = true, error = null) }
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { org.tossi.mcx.android.Provisioning.preview(code) } }
            r.onSuccess { p -> _setup.update { it.copy(busy = false, confirmServer = p.sipHost, domain = p.domain) } }
            r.onFailure { e -> _setup.update { it.copy(busy = false, confirmServer = null, error = e.message ?: "This setup code is not valid.") } }
        }
    }

    /** The user confirmed the server: the setup is kept and the app starts with it (sign-in). */
    fun connect(code: String) {
        _setup.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { org.tossi.mcx.android.Provisioning.save(getApplication(), code) } }
            r.onSuccess {
                withContext(Dispatchers.IO) { vault.clear() } // a session of another server is never used with this one
                _setup.value = SetupUi()
                _screen.value = Screen.Loading
                boot()
            }
            r.onFailure { e -> _setup.update { it.copy(busy = false, error = e.message ?: "The setup could not be kept.") } }
        }
    }

    /** Change server (from the sign-in screen): the setup screen, the server in use kept until a new one is confirmed. */
    fun changeServer() {
        _setup.value = SetupUi(current = provisioning.value?.sipHost)
        _screen.value = Screen.Setup
    }

    /** Back from the setup screen: to sign-in when a server is set, else the screen stays (nothing to go back to). */
    fun setupBack() {
        if (_setup.value.confirmServer != null) {
            _setup.update { it.copy(confirmServer = null, domain = null, error = null) }
            return
        }
        if (provisioning.value != null) _screen.value = Screen.Login
    }

    /** A setup link opened from a QR code (MainActivity): never applied by itself, shown to confirm. */
    fun onSetupLink(link: String) {
        _setup.value = SetupUi(code = link, current = provisioning.value?.sipHost)
        _screen.value = Screen.Setup
        checkSetup(link)
    }

    fun join(groupUri: String) {
        service.value?.joinGroup(groupUri)
    }

    fun leave() {
        service.value?.leaveGroup()
    }

    fun callGroup(groupUri: String) {
        service.value?.startCall(groupUri)
    }

    fun broadcast(groupUri: String) {
        service.value?.startCall(groupUri, broadcast = true)
    }

    fun emergency(groupUri: String) {
        service.value?.emergency(groupUri, raise = true)
    }

    /** Ends this user's emergency in the group: everyone sees it ended, its call becomes a normal call. */
    fun cancelEmergency(groupUri: String) {
        service.value?.emergency(groupUri, raise = false)
    }

    fun dismissAlert(groupUri: String, from: String) {
        service.value?.dismissAlert(groupUri, from)
    }

    fun callPerson(userUri: String) {
        service.value?.startCall(userUri, private = true)
    }

    fun setListening(groupUri: String, on: Boolean) {
        service.value?.setListening(groupUri, on)
    }

    fun dismissCrash() {
        org.tossi.mcx.android.CrashLog.clear(getApplication())
        lastCrash.value = null
    }

    /** Stops hearing a group (and hangs up its call if in it); Rejoin is setListening(on). */
    fun leaveGroup(groupUri: String) {
        service.value?.leaveGroup(groupUri)
    }

    /** The talk group: where an idle PTT press talks (the radio's channel). */
    fun select(groupUri: String) {
        service.value?.selectGroup(groupUri)
    }

    /** To the call going on in another group (this phone was busy for it). */
    fun switchTo(groupUri: String) {
        service.value?.switchTo(groupUri)
    }

    /** SOS: raises the call in progress to an emergency, or starts one on the talk group; an alert either way. */
    fun sos() {
        service.value?.sos()
    }

    // ---- PTT buttons ----

    private val pttStore = org.tossi.mcx.android.PttKeyStore(app)
    private val _ptt = MutableStateFlow(pttUi(pttStore.load(), teaching = false))
    val pttButtons: StateFlow<PttButtonsUi> = _ptt.asStateFlow()

    private fun pttUi(c: org.tossi.mcx.android.PttKeyConfig, teaching: Boolean) = PttButtonsUi(
        keys = c.keyCodes.sorted().map { it to android.view.KeyEvent.keyCodeToString(it).removePrefix("KEYCODE_") },
        mode = c.mode, mediaButton = c.mediaButton, teaching = teaching,
        vendorIntents = provisioning.value?.let { it.pttDownActions.size + it.pttUpActions.size } ?: 0,
    )

    private fun savePtt(c: org.tossi.mcx.android.PttKeyConfig, teaching: Boolean = false) {
        pttStore.save(c)
        _ptt.value = pttUi(c, teaching)
        service.value?.reloadPttKeys()
    }

    fun openPttButtons() {
        _ptt.value = pttUi(pttStore.load(), teaching = false)
        _screen.value = Screen.PttButtons
    }

    fun pttButtonsBack() {
        _ptt.value = _ptt.value.copy(teaching = false)
        _screen.value = Screen.Home
    }

    fun teachPttKey() {
        _ptt.value = _ptt.value.copy(teaching = true)
    }

    fun cancelTeachPttKey() {
        _ptt.value = _ptt.value.copy(teaching = false)
    }

    fun removePttKey(code: Int) {
        val c = pttStore.load()
        savePtt(c.copy(keyCodes = c.keyCodes - code))
    }

    fun setPttMode(mode: org.tossi.mcx.android.PttMode) = savePtt(pttStore.load().copy(mode = mode))

    fun setPttMediaButton(on: Boolean) = savePtt(pttStore.load().copy(mediaButton = on))

    /**
     * A key from the activity: taught when the screen waits for one, a PTT act when it is a taught key. True: the key
     * was the app's (not passed on).
     */
    fun onKey(code: Int, down: Boolean, repeat: Int): Boolean {
        if (_ptt.value.teaching) {
            if (!org.tossi.mcx.android.PttRules.teachable(code)) return false
            if (down) {
                val c = pttStore.load()
                savePtt(c.copy(keyCodes = c.keyCodes + code))
            }
            return true
        }
        val cfg = pttStore.load()
        val act = org.tossi.mcx.android.PttRules.onKey(cfg, code, down, repeat)
        act?.let { service.value?.pttAct(it) }
        return act != null || code in cfg.keyCodes
    }

    // ---- video ----

    fun openVideo() {
        _screen.value = Screen.Video
        videoTicker?.cancel()
        videoTicker = viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(1_000)
                videoTick.value++
            }
        }
    }

    fun videoBack() {
        videoTicker?.cancel()
        videoTicker = null
        _screen.value = Screen.Home
    }

    fun flipCamera() {
        service.value?.flipCamera()
    }

    fun setCameraPreview(surface: android.view.Surface?) {
        service.value?.setCameraPreview(surface)
    }

    fun joinVideo(groupUri: String) {
        service.value?.joinVideo(groupUri)
    }

    fun startVideo(groupUri: String) {
        service.value?.joinVideo(groupUri, startCall = true)
    }

    fun transmitVideo(on: Boolean) {
        service.value?.transmitVideo(on)
    }

    fun leaveVideo() {
        service.value?.leaveVideo()
    }

    fun setVideoSurface(surface: android.view.Surface?) {
        service.value?.setVideoSurface(surface)
    }

    // ---- messages ----

    fun openMessages() {
        openThread.value = null
        _screen.value = Screen.Messages
    }

    fun openThread(thread: String) {
        openThread.value = thread
        service.value?.openThread(thread)
    }

    /** Back: from a conversation to the list, from the list to home. */
    fun messagesBack() {
        if (openThread.value != null) {
            openThread.value = null
            service.value?.openThread(null)
        } else {
            _screen.value = Screen.Home
        }
    }

    fun sendText(text: String) {
        val t = messages.value.open ?: return
        service.value?.sendText(t.id, t.group, text)
    }

    fun attach(uri: android.net.Uri) {
        val t = messages.value.open ?: return
        service.value?.sendFile(t.id, t.group, uri)
    }

    fun download(id: String, dest: android.net.Uri) {
        service.value?.download(id, dest)
    }

    fun pushToTalk(pressed: Boolean) {
        service.value?.pushToTalk(pressed)
    }

    /** The activity reports the permission state after a request and on every resume. */
    fun onPermissions(micAllowed: Boolean) {
        micGranted.value = micAllowed
        backgroundLimited.value = isBackgroundLimited() || !fullScreenAllowed() // back from the settings: re-read
        service.value?.ensureMicrophone() // the app is on screen: a service started in the background takes the mic
        if (micAllowed && startWhenMicGranted) goOnline()
    }

    // ---- internals ----

    private suspend fun boot() {
        val p = try {
            withContext(Dispatchers.IO) { Provisioning.load(getApplication()) }
        } catch (e: org.tossi.mcx.android.NotProvisioned) {
            _setup.value = SetupUi()
            _screen.value = Screen.Setup
            return
        } catch (e: Exception) {
            AppLog.failure("provisioning invalid", e)
            _screen.value = Screen.ConfigError(e.message ?: "The app's provisioning is invalid.")
            return
        }
        provisioning.value = p
        val (session, lastUser) = withContext(Dispatchers.IO) { vault.load() to vault.lastUsername }
        _login.update { it.copy(username = lastUser) }
        if (session == null) {
            _screen.value = Screen.Login
        } else {
            _screen.value = Screen.Home
            goOnline()
        }
    }

    private fun onSignInRequired(message: String?) {
        if (_screen.value == Screen.Login) {
            _login.update { if (it.busy) it else it.copy(renewal = false, error = message ?: it.error) } // too late to renew
            return
        }
        if (_screen.value != Screen.Home) return
        _login.update { if (it.busy) it else LoginUi(error = message ?: "Sign in again.", username = it.username) }
        _screen.value = Screen.Login
    }

    /** Whether Android lets the emergency screen show over the lock screen (Android 14 asks the user). */
    private fun fullScreenAllowed(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 34) return true
        val nm = getApplication<Application>().getSystemService(android.app.NotificationManager::class.java) ?: return true
        return nm.canUseFullScreenIntent()
    }

    /** The Broadcast button, held: a broadcast on the talk group while held (see McxService.broadcastPtt). */
    fun broadcastPtt(pressed: Boolean) {
        service.value?.broadcastPtt(pressed)
    }

    /** Android's battery saving holds the app back in the background: calls may not reach the phone, screen off. */
    private fun isBackgroundLimited(): Boolean {
        val app = getApplication<Application>()
        val pm = app.getSystemService(android.os.PowerManager::class.java) ?: return false
        return !pm.isIgnoringBatteryOptimizations(app.packageName)
    }

    private fun hasMic(): Boolean =
        getApplication<Application>().checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun bind() {
        if (bound) return
        val app = getApplication<Application>()
        bound = app.bindService(Intent(app, McxService::class.java), connection, 0) // 0: never creates the service
    }

    private fun unbind() {
        if (!bound) return
        bound = false
        try {
            getApplication<Application>().unbindService(connection)
        } catch (_: IllegalArgumentException) {
        }
    }

    override fun onCleared() {
        unbind()
        super.onCleared()
    }
}
