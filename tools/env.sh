# SPDX-FileCopyrightText: 2026 TOSSI Foundation
# SPDX-License-Identifier: Apache-2.0
#
# Where the Android client is built, sourced by every tool here. Nothing in this file names a server: a site's values
# live in tools/site.env (git-ignored; start from tools/site.env.example). Without one, everything runs on this machine
# (Docker needed) with the defaults below.
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck disable=SC1091
[ -f "$HERE/tools/site.env" ] && . "$HERE/tools/site.env"

BUILD_HOST="${BUILD_HOST:-}"                         # user@address to build on over SSH; empty: this machine
BUILD_DIR="${BUILD_DIR:-tossi-mcx-android}"           # the project's folder on BUILD_HOST, under its home
KEYS_DIR="${KEYS_DIR:-.tossi-mcx-android/keys}"      # the release keystore, under the build machine's home
LOGS_DIR="${LOGS_DIR:-.tossi-mcx-android/logs}"      # gradle logs, under the build machine's home
DOCKER="${DOCKER:-docker}"                           # e.g. "sudo -n docker" where the user is not in the docker group
BUILDER_IMAGE="${BUILDER_IMAGE:-tossi-android-builder:1111}"
SSH_OPTS=(-o ConnectTimeout=10 -o BatchMode=yes)

# The project's folder on the build machine: this checkout when building here.
if [ -n "$BUILD_HOST" ]; then PROJECT_DIR="$BUILD_DIR"; else PROJECT_DIR="$HERE"; fi

# run_there <args...> < script : runs the script on the build machine (BUILD_HOST over SSH, else here), its arguments
# as $1, $2, ... (quoted for the remote shell)
run_there() {
    if [ -n "$BUILD_HOST" ]; then
        ssh "${SSH_OPTS[@]}" "$BUILD_HOST" "bash -s --$(printf ' %q' "$@")"
    else
        bash -s -- "$@"
    fi
}
