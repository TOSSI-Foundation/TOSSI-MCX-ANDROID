<!-- SPDX-FileCopyrightText: 2026 TOSSI Foundation -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# TossiCore MCX Android client

Android push-to-talk client for TossiCore MCX. The phone reaches TossiCore MCX over the internet DNN (it cannot use the
IMS APN or SIM AKA without carrier privileges), logs in to the TossiCore IdMS (OIDC authorization code + PKCE S256) and
talks SIP over TLS to the client access on `<server>:5071` with `Authorization: Bearer <access token>`.

| Module | What it is |
|---|---|
| `:core` | Pure Kotlin JVM library `org.tossi.mcx.core`: SIP over a stream, SDP/MCPTT info, floor control (TS 24.380), RTP, PKCE. No Android imports; JUnit 5 tests. |
| `:app` | Android app `org.tossi.mcx`: Compose UI, IdMS login, pinned TLS, audio, foreground service `McxService` (microphone). |

Fixed versions (in `gradle/libs.versions.toml`): Gradle 8.10.2, AGP 8.7.3, Kotlin 2.0.21, Compose BOM 2024.10.01,
JDK 17, compileSdk/targetSdk 35, minSdk 30, build-tools 35.0.0.

## Build

Every build runs in the builder image (Docker), on this machine or on a build server: the tools read
`tools/site.env` (git-ignored; start from `tools/site.env.example`). With `BUILD_HOST=user@address` the project is synced
there and built there; without it, it is built here.

```sh
cp tools/site.env.example tools/site.env     # then set your values (all optional for a build; see Provisioning)

# once: the builder image (JDK 17, Android SDK 35, Gradle 8.10.2; downloads checked by SHA-256), on the build machine
docker build -t tossi-android-builder:1111 tools/builder

# once: the release keystore on the build machine (KEYS_DIR, 0700/0600; never in the repo)
tools/make-keystore.sh

# any gradle task: syncs the project (BUILD_HOST), regenerates provisioning.json, runs gradle, keeps its exit code
tools/gradle-build.sh :core:test :app:assembleDebug
tools/gradle-build.sh :app:assembleRelease
```

APKs land in `app/build/outputs/apk/{debug,release}/` of the project on the build machine. Builds there run one at a
time (flock); the full log of each run is in `LOGS_DIR`. Gradle's cache is the docker volume `tossi-gradle-cache`.
`./gradlew` (8.10.2, distribution SHA-256 pinned) is there for Android Studio. (`tools/gradle-on-one.sh` is the
earlier name of `tools/gradle-build.sh`.)

## Provisioning

`app/src/main/assets/provisioning.json` is generated on the build machine by `tools/make-provisioning.sh` (also run
by `gradle-build.sh`) and is git-ignored. It needs `MCX_SIP_HOST` (where phones reach TossiCore MCX) and `MCX_CA_PEM`
(its CA on the build machine; the deploy keeps it in `/var/lib/tossi/mcx/certs/ca.pem`). For 192.0.2.10:

```json
{"sipHost": "192.0.2.10", "sipPort": 5071, "idmsBaseUrl": "https://192.0.2.10:8443/idms",
 "clientId": "tossi-mcx-android", "redirectUri": "org.tossi.mcx:/oauth2redirect",
 "domain": "ims.mnc001.mcc001.3gppnetwork.org", "mcpttPsi": "sip:mcptt@ims.mnc001.mcc001.3gppnetwork.org",
 "groups": [], "contacts": [],
 "caPem": "<the TossiCore MCX CA from MCX_CA_PEM>"}
```

The script refuses a CA file that holds key material, more than one certificate, no `CA:TRUE` or an expired cert.
Values can be overridden with `MCX_SIP_HOST`, `MCX_SIP_PORT`, `MCX_IDMS_BASE_URL`, `MCX_CLIENT_ID`, `MCX_REDIRECT_URI`,
`MCX_DOMAIN`, `MCX_PSI`, `MCX_GROUP_URI`, `MCX_GROUP_NAME` (one group), `MCX_CONTACTS` (`name=sip:uri|...`).

## Security choices

- TLS: the SIP and IdMS clients pin the TossiCore MCX CA from provisioning.json and check the IP SAN; no system trust
  store, no cleartext. The network security config forbids cleartext and user-installed CAs for anything else.
- Login is first-party native: the app POSTs the login form itself and reads the `302 Location` code without following
  it, so no browser or redirect intent filter is involved (no other app can catch the code). No refresh token in v1.
- No backup and no device transfer (`allowBackup=false`, `fullBackupContent=false`, data extraction rules exclude all).
- Only `MainActivity` is exported (launcher); `McxService` is not exported.
- Release signing: keystore and password stay on the build machine (0600). The build sees only the file paths
  (`TOSSI_MCX_KEYSTORE`, `TOSSI_MCX_KEYSTORE_PASSWORD_FILE`) through a read-only mount; without them a release APK is
  unsigned. Minify is off in v1.

## License

Copyright 2026 TOSSI Foundation. Licensed under the Apache License, Version 2.0 (see [LICENSE](LICENSE)).
Third-party notices are in [NOTICE.txt](NOTICE.txt).
