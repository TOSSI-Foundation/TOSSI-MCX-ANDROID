// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** The screen switch. [onGoOnline] comes from the activity: going online may first need the permission dialog. */
@Composable
fun McxApp(vm: McxViewModel, onGoOnline: () -> Unit, onAllowBackground: () -> Unit = {}, onAllowFullScreen: () -> Unit = {}) {
    val screen by vm.screen.collectAsStateWithLifecycle()
    Scaffold { padding ->
        val modifier = Modifier.padding(padding)
        when (val s = screen) {
            Screen.Loading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    TossiLogo()
                    CircularProgressIndicator()
                }
            }
            is Screen.ConfigError -> ConfigError(s.message, modifier)
            Screen.Setup -> {
                val setup by vm.setup.collectAsStateWithLifecycle()
                SetupScreen(setup, onCheck = vm::checkSetup, onConnect = vm::connect, onBack = vm::setupBack, modifier = modifier)
            }
            Screen.Login -> {
                val login by vm.login.collectAsStateWithLifecycle()
                LoginScreen(login, onSignIn = vm::signIn, onCancel = vm::cancelRenewal, onChangeServer = vm::changeServer, modifier = modifier)
            }
            Screen.Home -> {
                val home by vm.home.collectAsStateWithLifecycle()
                val actions = remember(vm, onGoOnline, onAllowBackground, onAllowFullScreen) {
                    HomeActions(
                        onLeave = vm::leave,
                        onPtt = vm::pushToTalk,
                        onGoOnline = onGoOnline,
                        onGoOffline = vm::goOffline,
                        onSignOut = vm::signOut,
                        onRenew = vm::startRenewal,
                        onChangePassword = vm::openPasswordChange,
                        onBroadcastPtt = vm::broadcastPtt,
                        onAllowFullScreen = onAllowFullScreen,
                        onSos = vm::sos,
                        onCallPerson = vm::callPerson,
                        onListen = vm::setListening,
                        onSelect = vm::select,
                        onSwitch = vm::switchTo,
                        onLeaveGroup = vm::leaveGroup,
                        onDismissCrash = vm::dismissCrash,
                        onEndEmergency = vm::cancelEmergency,
                        onHideAlert = vm::dismissAlert,
                        onAllowBackground = onAllowBackground,
                        onMessages = vm::openMessages,
                        onVideo = vm::openVideo,
                        onPttButtons = vm::openPttButtons,
                    )
                }
                HomeScreen(home, actions, modifier)
            }
            Screen.PttButtons -> {
                val p by vm.pttButtons.collectAsStateWithLifecycle()
                PttButtonsScreen(p, PttButtonsActions(vm::pttButtonsBack, vm::teachPttKey, vm::removePttKey, vm::setPttMode,
                    vm::setPttMediaButton, vm::cancelTeachPttKey), modifier)
            }
            Screen.Video -> {
                val v by vm.video.collectAsStateWithLifecycle()
                VideoScreen(v, VideoActions(vm::videoBack, vm::joinVideo, vm::startVideo, vm::transmitVideo, vm::leaveVideo,
                    vm::setVideoSurface, onPreview = vm::setCameraPreview, onFlip = vm::flipCamera), modifier)
            }
            Screen.Messages -> {
                val m by vm.messages.collectAsStateWithLifecycle()
                MessagesScreen(m, MessagesActions(vm::openThread, vm::messagesBack, vm::sendText, vm::attach, vm::download), modifier)
            }
            Screen.Password -> {
                val pw by vm.password.collectAsStateWithLifecycle()
                PasswordScreen(pw, onChange = vm::changePassword, onCancel = vm::closePasswordChange, modifier = modifier)
            }
        }
    }
}

@Composable
private fun ConfigError(message: String, modifier: Modifier) {
    Column(modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("This build is not provisioned correctly", style = MaterialTheme.typography.titleLarge)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    }
}
