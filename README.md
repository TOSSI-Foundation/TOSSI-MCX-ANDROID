<!-- SPDX-FileCopyrightText: 2026 TOSSI Foundation -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

<p align="center">
  <img src="app/src/main/res/drawable-nodpi/tossi_logo.webp" width="96" alt="TOSSI logo">
</p>

<h1 align="center">TOSSI Core MCX for Android</h1>

<p align="center">
  The Android client for TOSSI Core MCX, the mission critical communication service of TOSSI Core.
</p>

<p align="center">
  <a href="https://tossi.org/downloads/mcx/latest/"><b>Download the latest release</b></a>
  &nbsp;·&nbsp;
  <a href="https://github.com/TOSSI-Foundation/TOSSI-MCX-ANDROID/releases">Release notes</a>
  &nbsp;·&nbsp;
  <a href="https://tossi.org/docs/core/mcx/android-app/">User guide</a>
  &nbsp;·&nbsp;
  <a href="#build-from-source">Build from source</a>
</p>

<p align="center">
  <img src="docs/images/showcase.webp" width="820" alt="Four screens of the app: the home screen, a group call while talking, a message conversation, and the full-screen emergency alarm">
</p>

## Overview

TOSSI Core MCX lets a group of users talk to each other over a 5G network in the same way as with two-way radios.
One person talks at a time, and the other members of the group hear that person. The server side runs on TOSSI Core
and is started by an administrator in TOSSI NMS. This app is the client that runs on each phone.

The same app is used at every site. It does not contain a server address. A phone is connected to a site with a
setup code that TOSSI NMS shows as a QR code and as text, and the user confirms the server before the app keeps it.

| Item | Value |
|---|---|
| Version | 1.0.0 (version code 15) |
| Phones | Android 11 (API 30) or later; built for Android 15 (API 35) |
| Package | `org.tossi.mcx`, listed on the phone as **TOSSI Core MCX** |
| Server | TOSSI Core MCX on TOSSI Core |
| Licence | Apache-2.0, as declared in the SPDX headers of the source files |

## Features

| Feature | Description |
|---|---|
| Group push-to-talk | Press and hold the PTT button to talk to a group. The server lets one person talk at a time and queues other requests. |
| Talk groups | Select the group you talk in. You receive calls from every group you listen to, also when the app is closed. |
| Private calls | Call one person directly. The People list shows the members of your groups. |
| Broadcast | Talk to everyone who is listening to your talk group. Other users cannot talk during a broadcast. |
| Emergencies | The SOS button sends an emergency alert and starts an emergency call. Your requests to talk have priority. Other phones show a full-screen alarm, also when locked. |
| Messages and files | Text messages to groups and to individual users, with delivery and read status. Files up to 50 MB. |
| Group video | Start or join a video call in a group. One person sends video at a time. |
| PTT buttons | Use the PTT key of a rugged phone, a small Bluetooth button, or the button of a Bluetooth headset. |
| Background operation | The app stays connected when the screen is off and after the phone restarts. Its notification has Talk and Leave buttons. |
| Encryption | Sign-in, signalling and media are encrypted, and are sent only to the site's server. |

## How it works

<p align="center">
  <img src="docs/images/architecture.webp" width="820" alt="Connections between the app and TOSSI Core: sign-in to the IdMS, SIP over TLS to the MCX server, SRTP media, and QoS requested from the PCF">
</p>

The phone uses its internet data connection on the 5G network. It cannot use the IMS APN or SIM authentication,
because these need carrier privileges on Android. The app:

- signs in to the identity management server (IdMS) with OpenID Connect (authorization code with PKCE S256);
- keeps one SIP over TLS 1.3 connection to the MCX server, authenticated with the access token;
- sends voice, video and floor control as SRTP media to the MCX server;
- transfers files over HTTPS.

For each call, the MCX server requests mission critical QoS from the PCF.

| Connection | Address |
|---|---|
| Sign-in (IdMS) | `https://<server>:8443/idms` |
| SIP over TLS | `<server>:5071` |
| Domain | `ims.mnc<MNC>.mcc<MCC>.3gppnetwork.org` |
| MCPTT ID of a user | `sip:<IMSI>@<domain>` |

## Getting started

### Administrator, in TOSSI NMS

1. Go to **TOSSI Core › MCX** and select **Start MCX**. MCX takes about one minute to start.
2. Add a SIM for each phone under **Subscribers**.
3. Create one MCX user for each SIM under **MCX › Users**. The password is shown only once, so give it to the user at that time.
4. Give users the app download and the setup code. Both are on the MCX page, under **Get the app** and **Connect a phone**.

### User, on the phone

<p align="center">
  <img src="docs/images/setup-steps.webp" width="820" alt="The four setup screens: enter the setup code, confirm the server, sign in, and the home screen showing Registered">
</p>
<p align="center"><sub>From left: enter the setup code, confirm the server, sign in, ready to use.</sub></p>

1. **Install the app.** On the phone, open [tossi.org/downloads/mcx/latest](https://tossi.org/downloads/mcx/latest/)
   to download the latest release, or use **Get the app** in TOSSI NMS. Then open the downloaded file to install it.
2. **Enter the setup code.** Scan the QR code in TOSSI NMS with the phone's camera, or paste the code.
3. **Confirm the server.** The app asks *Connect to this server?* and shows the address. Tap **Connect** only if it is your site's server.
4. **Sign in** with the username and password from your administrator. When the status shows **Registered**, the phone is ready.

On first use, allow the microphone and notifications. The home screen may also ask to allow the app in the background
and, on Android 14 and later, to allow full-screen emergencies.

## Using the app

### Home screen

<p align="center">
  <img src="docs/images/home-annotated.webp" width="360" alt="The home screen with numbered parts: status, Messages, Video and Buttons, groups, people, radio panel, PTT button, SOS, Broadcast and the hold or tap switch">
</p>

1. **Status.** The connection state with a coloured dot: green for Registered, amber for Connecting..., grey for
   Offline, and your user ID (last digits only). *Go offline* disconnects the app until you go online again. The
   Password and Sign out buttons are also here.
2. **Messages, Video, Buttons.** Open messages and files, video calls, and the PTT button settings.
3. **Groups.** Tap a group to make it your talk group. *Listening* means that you receive its calls. *Leave* stops
   this phone from receiving the group's calls, and *Rejoin* starts them again. Your administrator decides which
   groups you belong to.
4. **People.** The members of your groups. Tap *Private call* to call one of them.
5. **Radio panel.** Your talk group when you are not in a call. During a call: the call type, the group, who started
   the call and who is talking. The panel stays in place while the cards above it scroll.
6. **PTT button.** Press and hold to talk. If no call is in progress, pressing it starts a group call in your talk group.
7. **SOS.** Sends an emergency alert after you confirm.
8. **Broadcast.** Hold to talk to everyone who is listening to your talk group. Other users cannot talk during a
   broadcast. During a call, this button is replaced by *Hang up*.
9. **Hold or tap.** Sets whether you hold the PTT button to talk, or tap once to start and tap again to stop.

### Talking in a group

Press and hold the PTT button, and wait until it shows **TALKING** before you speak. The permission to talk is called
the *floor*. The button shows the current state:

| Button | State | Meaning |
|:---:|---|---|
| <img src="docs/images/ptt-ready.webp" width="64" alt="PUSH TO TALK, on blue"> | Ready | Press and hold to request the floor. |
| <img src="docs/images/ptt-wait.webp" width="64" alt="WAIT, on amber"> | Waiting | Your request is waiting, or the floor is being released. |
| <img src="docs/images/ptt-talk.webp" width="64" alt="TALKING, on green"> | Talking | You have the floor and can speak. |
| <img src="docs/images/ptt-listen.webp" width="64" alt="LISTEN ONLY, on grey"> | Listen only | You are receiving a broadcast. Only the caller can talk. |
| <img src="docs/images/ptt-off.webp" width="64" alt="PTT unavailable, on grey"> | Unavailable | Not connected, no microphone permission, or no talk group. |

With *Tap to talk* on, the button shows **TAP TO TALK** when ready, and **TALKING tap to stop** while you talk.

The MCX server decides who gets the floor and informs every phone in the call. If another user already has the floor,
your request is placed in a queue.

<p align="center">
  <img src="docs/images/floor-control.webp" width="820" alt="Floor control messages: Floor Request, Floor Granted, Floor Taken, voice through the MCX server, Floor Release and Floor Idle">
</p>

### Emergencies

<p align="center">
  <img src="docs/images/emergency-flow.webp" width="700" alt="Sending an emergency: the confirmation dialog, the emergency call, and the full-screen alarm on other phones">
</p>
<p align="center"><sub>From left: the confirmation, the emergency call on your phone, and the alarm on other phones.</sub></p>

Tap **SOS** and confirm with **Send emergency**. An emergency alert goes to your talk group and an emergency call
starts in that group. The emergency stays active until you end it with **End emergency**. The full-screen alarm is a
notification: if the app's notifications or its *Emergencies* channel are turned off, the phone does not sound the alarm.

### Messages, video and PTT buttons

<p align="center">
  <img src="docs/images/more-screens.webp" width="700" alt="The message conversation, a group video call, and the PTT button settings">
</p>
<p align="center"><sub>From left: a message conversation, a group video call, and the PTT button settings.</sub></p>

The [user guide](https://tossi.org/docs/core/mcx/android-app/) describes every screen, the notifications and the
troubleshooting messages.

## Security

- **Server trust.** The app connects only to the server in the site's setup code. It trusts only that site's certificate
  authority, included in the code, and checks the server's address in the certificate. It does not use the phone's other
  certificates and never connects without encryption.
- **Setup codes.** A setup code contains the server address and its public certificate, and no passwords or keys. A
  setup link can come from any app or web page, so the app always shows the server and asks the user to confirm it
  before it keeps the code.
- **Sign-in.** The app signs in without a browser: it sends the sign-in form itself and reads the authorization code
  from the redirect without following it, so no other app can receive the code. The session is renewed with a refresh
  token and is stored encrypted (AES-256-GCM) with a non-exportable key in the Android Keystore.
- **Media.** Voice and video use SRTP (AES_CM_128_HMAC_SHA1_80) with new keys for each call. The MCX server forwards
  the media, so calls are encrypted on the network but are not encrypted end to end between users.
- **Data on the phone.** The app's data is excluded from Android backups and device transfers.
- **Exported components.** Only `MainActivity` is exported: the launcher and the setup link scheme `org.tossi.mcx.setup`.

## Build from source

### Requirements

The build runs in a Docker builder image, on this machine or on a build server. The image holds every tool at a fixed
version, and each download is checked against its SHA-256:

| Tool | Version |
|---|---|
| JDK | 17 |
| Gradle | 8.10.2 |
| Android Gradle Plugin | 8.7.3 |
| Kotlin | 2.0.21 |
| Compose BOM | 2024.10.01 |
| Android SDK | compileSdk and targetSdk 35, minSdk 30, build-tools 35.0.0 |

### Modules

| Module | Description |
|---|---|
| `:core` | Plain Kotlin JVM library `org.tossi.mcx.core`: SIP, SDP, floor control (3GPP TS 24.380), RTP and SRTP, MCData, PKCE. No Android imports; JUnit 5 tests. |
| `:app` | Android app `org.tossi.mcx`: Compose UI, IdMS sign-in, pinned TLS, audio and video, setup codes, and the foreground service `McxService`. |

### Build commands

```sh
cp tools/site.env.example tools/site.env     # optional: build host and site values

# once, on the build machine: the builder image
docker build -t tossi-android-builder:1111 tools/builder

# once, on the build machine: the release keystore (kept in KEYS_DIR, never in the repository)
tools/make-keystore.sh

# tests and builds
tools/gradle-build.sh :core:test :app:testDebugUnitTest
tools/gradle-build.sh :app:assembleDebug
tools/gradle-build.sh :app:assembleRelease
```

With `BUILD_HOST=user@address` in `tools/site.env`, the project is copied to that machine and built there; without it,
it is built on this machine. APKs are written to `app/build/outputs/apk/{debug,release}/` on the build machine. Builds
run one at a time, and the full log of each build is kept in `LOGS_DIR`. A release APK is signed only when the
keystore exists; the build sees only the paths of the keystore and its password file, through a read-only mount.
`./gradlew` is included for Android Studio.

### Builds for one site (optional)

The normal app holds no server and is set up with a setup code. For phones that should connect to one site without
a setup code, a build can include the site's provisioning: `tools/make-provisioning.sh` (also run by `tools/gradle-build.sh`)
writes `app/src/main/assets/provisioning.json` from `MCX_SIP_HOST` and `MCX_CA_PEM` in `tools/site.env`. The file is
not committed. The script refuses a CA file that contains a private key, more than one certificate, no `CA:TRUE`, or
an expired certificate. A setup code entered on the phone takes precedence over the bundled file.

### Setup code format

TOSSI NMS creates the code; the app decodes it in `SetupCode.kt` and checks the content in `Provisioning.kt`.

```text
TOSSIMCX1.<base64url of the provisioning JSON>                  pasted as text
org.tossi.mcx.setup:v1?c=<base64url of the provisioning JSON>   opened from a QR code
```

## Releases

Each release on GitHub carries the signed APK. The download link [tossi.org/downloads/mcx/latest](https://tossi.org/downloads/mcx/latest/)
and the [user guide](https://tossi.org/docs/core/mcx/android-app/) offer the latest release automatically, and fall
back to a copy on tossi.org when GitHub has no release or cannot be reached. To publish a release:

1. Increase `versionCode` and set `versionName` in `app/build.gradle.kts`.
2. Build with `tools/gradle-build.sh :app:assembleRelease`, using the same release keystore as before. Android installs
   an update over the existing app only when it is signed with the same key.
3. Create a GitHub release with the tag `v<versionName>`, for example `v1.0.1`.
4. Attach the APK with the file name **`tossi-core-mcx.apk`**. The download on tossi.org looks for this name.

Release APKs are signed by `CN=TossiCore MCX Android, O=TOSSI Foundation`. Certificate SHA-256:

```text
b3165f206702b86af9aa258ea8679c6f0b1223596672666fc4aa8ec177616b6a
```

## Project layout

```text
app/                  Android app (org.tossi.mcx)
  src/main/java/org/tossi/mcx/android/   service, sign-in, provisioning, setup codes, audio, video, notifications
  src/main/java/org/tossi/mcx/ui/        Compose screens and theme
  src/test/                              unit tests
core/                 Kotlin library (org.tossi.mcx.core): sip, sdp, floor, media, mcdata, scan
docs/images/          images used in this README
tools/                build scripts, builder image, keystore and provisioning tools
gradle/               version catalogue and wrapper
```

## Documentation

The user guide is at [tossi.org/docs/core/mcx/android-app](https://tossi.org/docs/core/mcx/android-app/). It covers
setup, every screen, emergencies, messages, video, PTT buttons, notifications, security, troubleshooting and reference
values.

## License

Copyright 2026 TOSSI Foundation. Licensed under the Apache License, Version 2.0 (see [LICENSE](LICENSE)).
Third-party notices are in [NOTICE.txt](NOTICE.txt).

## References

| Project | Use in this repository | Licence |
|---|---|---|
| [AndroidX](https://developer.android.com/jetpack/androidx) (core, activity, lifecycle) | Android support libraries linked into the app | Apache-2.0 |
| [Jetpack Compose](https://developer.android.com/jetpack/compose) (Compose BOM, Material 3) | UI of the app | Apache-2.0 |
| [Material Components for Android](https://github.com/material-components/material-components-android) | App theme and components | Apache-2.0 |
| [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) | Coroutines in `:core` and `:app` | Apache-2.0 |
| [JUnit 5](https://junit.org/junit5/) | Unit tests only, not shipped in the app | EPL-2.0 |
| [Gradle](https://gradle.org/) wrapper | `gradlew`, `gradlew.bat` and `gradle/wrapper/`, included unmodified | Apache-2.0 |
| [TOSSI Core MCX](https://github.com/TOSSI-Foundation/tossi-mcx) | The MCX server this app connects to | Apache-2.0 |
| 3GPP TS 24.379 | MCPTT call control: registration, group, private, broadcast and emergency calls | Specification |
| 3GPP TS 24.380 | MCPTT media plane control: floor control | Specification |
| 3GPP TS 24.282 | MCData signalling control: messages and file distribution | Specification |
| 3GPP TS 24.281 | MCVideo signalling control: group video calls | Specification |
| 3GPP TS 24.581 | MCVideo media plane control: transmission control | Specification |
| 3GPP TS 26.281 | MCVideo codecs and media handling (H.264) | Specification |
| 3GPP TS 33.180 | Security of the mission critical service: IdMS sign-in and scopes | Specification |
| IETF RFC 3261, RFC 5626 | SIP, and SIP outbound over one TLS flow | Specification |
| IETF RFC 3550, RFC 3711, RFC 4568 | RTP, SRTP and SDES keys in SDP | Specification |
| IETF RFC 7636 | PKCE for the OpenID Connect sign-in | Specification |
