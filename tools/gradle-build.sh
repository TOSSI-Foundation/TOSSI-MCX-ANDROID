#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 TOSSI Foundation
# SPDX-License-Identifier: Apache-2.0
#
# Build the TossiCore MCX Android client inside the builder image, here or on BUILD_HOST (tools/env.sh, tools/site.env).
#
#   tools/gradle-build.sh <gradle args...>     e.g.  tools/gradle-build.sh :app:assembleDebug :core:test
#
# 1. with BUILD_HOST: rsyncs this project there (this checkout = source of truth, no --delete)
# 2. regenerates app/src/main/assets/provisioning.json when the TossiCore MCX CA is there
# 3. runs gradle --no-daemon <args> in the builder image (Gradle cache in volume tossi-gradle-cache), one build at a
#    time on that machine (flock), with the release keystore mounted read-only when it exists
# 4. prints the tail of the output and exits with gradle's exit code. APKs: app/build/outputs/apk/ there.
set -euo pipefail
# shellcheck source=env.sh
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"

if [ "$#" -eq 0 ]; then
    echo "usage: $0 <gradle args...>" >&2
    exit 2
fi

if [ -n "$BUILD_HOST" ]; then
    ssh "${SSH_OPTS[@]}" "$BUILD_HOST" "mkdir -p ~/$BUILD_DIR" < /dev/null
    rsync -a --exclude .git --exclude build/ --exclude .gradle/ --exclude .kotlin/ --exclude .idea/ \
        --exclude local.properties --exclude app/src/main/assets/provisioning.json --exclude /out/ \
        --exclude tools/site.env \
        --exclude '*.jks' --exclude '*.keystore' --exclude '*.p12' --exclude '*.pass' \
        -e "ssh ${SSH_OPTS[*]}" "$HERE/" "$BUILD_HOST:~/$BUILD_DIR/"
fi

"$HERE/tools/make-provisioning.sh" --if-ca

# The build machine gets its folders, docker command and image first, then the gradle arguments.
run_there "$PROJECT_DIR" "$KEYS_DIR" "$LOGS_DIR" "$DOCKER" "$BUILDER_IMAGE" "$@" <<'REMOTE'
set -uo pipefail
abs() { case "$1" in /*) echo "$1" ;; *) echo "$HOME/$1" ;; esac; }
proj="$(abs "$1")" keys="$(abs "$2")" logs="$(abs "$3")" docker=$4 image=$5
shift 5
mkdir -p "$logs" && chmod 700 "$logs"
find "$logs" -name 'gradle-*.log' -mtime +2 -delete 2>/dev/null || true
log="$(mktemp "$logs/gradle-$(date +%Y%m%d-%H%M%S)-XXXX.log")"

run=(--rm -v tossi-gradle-cache:/root/.gradle -v "$proj":/src -w /src)
if [ -f "$keys/release.jks" ] && [ -f "$keys/release.pass" ]; then
    # Only file paths go in the environment; the build reads the password from the read-only mount.
    run+=(-v "$keys":/keys:ro -e TOSSI_MCX_KEYSTORE=/keys/release.jks -e TOSSI_MCX_KEYSTORE_PASSWORD_FILE=/keys/release.pass)
fi
run+=(-e OWNER="$(id -u):$(id -g)") # build outputs go back to the build user, not root

# One gradle at a time on this machine: concurrent builds would share the project dir and its build/ outputs.
# shellcheck disable=SC2086 # $docker may be "sudo -n docker"
flock -w 1800 /tmp/tossi-android-gradle.lock \
    $docker run "${run[@]}" "$image" \
    sh -c 'gradle --no-daemon --console=plain "$@"; rc=$?; chown -R "$OWNER" /src; exit $rc' gradle-build "$@" \
    > "$log" 2>&1 < /dev/null
rc=$?
tail -n 40 "$log"
echo "gradle exit $rc; full log: $log"
exit "$rc"
REMOTE
