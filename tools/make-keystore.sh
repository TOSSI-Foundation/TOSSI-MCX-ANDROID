#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 TOSSI Foundation
# SPDX-License-Identifier: Apache-2.0

# Create the release signing keystore on the build machine (tools/env.sh: BUILD_HOST, else here), once:
#   ~/<KEYS_DIR>/release.jks   PKCS12, RSA 3072, alias tossi-mcx, 0600
#   ~/<KEYS_DIR>/release.pass  its random password (192 bits), 0600 (directory 0700)
#
#   tools/make-keystore.sh            refuse when a keystore exists
#   tools/make-keystore.sh --force    replace it (APKs signed with the old key can then not be updated in place)
#
# keytool runs in the builder image and reads the password from the file; the password is never printed, never put
# on a command line or in an environment variable, and never leaves the build machine. tools/gradle-build.sh picks
# the files up.
set -euo pipefail
# shellcheck source=env.sh
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"

force="${1:-}"
case "$force" in
"" | --force) ;;
*) echo "usage: $0 [--force]" >&2; exit 2 ;;
esac

run_there "$force" "$KEYS_DIR" "$DOCKER" "$BUILDER_IMAGE" <<'REMOTE'
set -euo pipefail
umask 077
force=$1 docker=$3 image=$4
case "$2" in /*) keys=$2 ;; *) keys="$HOME/$2" ;; esac
mkdir -p "$keys"
chmod 700 "$keys"
if [ -e "$keys/release.jks" ] && [ "$force" != "--force" ]; then
    echo "keystore exists: $keys/release.jks (kept; pass --force to replace it)"
    exit 0
fi
rm -f "$keys/release.jks" "$keys/release.pass.new"
openssl rand -hex 24 > "$keys/release.pass.new" # 192 random bits
mv -f "$keys/release.pass.new" "$keys/release.pass"
chmod 600 "$keys/release.pass"

$docker run --rm -v "$keys":/keys -e OWNER="$(id -u):$(id -g)" "$image" sh -c '
    set -e
    keytool -genkeypair -noprompt -storetype PKCS12 -keystore /keys/release.jks \
        -storepass:file /keys/release.pass -keypass:file /keys/release.pass \
        -alias tossi-mcx -keyalg RSA -keysize 3072 -sigalg SHA256withRSA -validity 10000 \
        -dname "CN=TossiCore MCX Android, O=TOSSI Foundation" > /dev/null 2>&1
    chown "$OWNER" /keys/release.jks
    chmod 600 /keys/release.jks' < /dev/null
fp="$($docker run --rm -v "$keys":/keys:ro "$image" \
    keytool -list -keystore /keys/release.jks -storepass:file /keys/release.pass -alias tossi-mcx 2>/dev/null \
    | sed -n 's/.*SHA-256): //p')"
echo "keystore created: $keys/release.jks (alias tossi-mcx, cert SHA-256 $fp)"
REMOTE
