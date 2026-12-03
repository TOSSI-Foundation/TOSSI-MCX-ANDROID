#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 TOSSI Foundation
# SPDX-License-Identifier: Apache-2.0

# Generate app/src/main/assets/provisioning.json on the build machine (tools/env.sh: BUILD_HOST, else here); the APK
# bundles it at build time. What it is made for comes from tools/site.env or the environment: nothing is assumed.
#
#   tools/make-provisioning.sh           fail when the CA is missing
#   tools/make-provisioning.sh --if-ca   skip with a warning when the CA is missing (used by gradle-on-one.sh)
#
# The file holds the client's fixed access values and the TossiCore MCX CA (public cert) the app pins, read on the
# build machine from MCX_CA_PEM (the deploy keeps it in /var/lib/tossi/mcx/certs/ca.pem). It is git-ignored.
# Required: MCX_SIP_HOST and MCX_CA_PEM. Optional: the other MCX_* below.
set -euo pipefail
# shellcheck source=env.sh
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"

mode="${1:-}"
case "$mode" in
"" | --if-ca) ;;
*) echo "usage: $0 [--if-ca]" >&2; exit 2 ;;
esac

if [ -z "${MCX_SIP_HOST:-}" ] || [ -z "${MCX_CA_PEM:-}" ]; then
    msg="provisioning.json needs MCX_SIP_HOST (where phones reach TossiCore MCX) and MCX_CA_PEM (its CA on the build machine): set them in tools/site.env"
    if [ "$mode" = "--if-ca" ]; then echo "WARN $msg; not (re)generated" >&2; exit 0; fi
    echo "ERROR $msg" >&2
    exit 1
fi
DOMAIN="${MCX_DOMAIN:-ims.mnc001.mcc001.3gppnetwork.org}"
vals=(
    "$MCX_SIP_HOST"
    "${MCX_SIP_PORT:-5071}"
    "${MCX_IDMS_BASE_URL:-https://$MCX_SIP_HOST:8443/idms}"
    "${MCX_CLIENT_ID:-tossi-mcx-android}"
    "${MCX_REDIRECT_URI:-org.tossi.mcx:/oauth2redirect}"
    "$DOMAIN"
    "${MCX_PSI:-sip:mcptt@$DOMAIN}"                       # config psi.mcptt + domain (sipedge routes it to MCPTT)
    "${MCX_GROUP_URI:-}"                                   # optional: one group the app lists
    "${MCX_GROUP_NAME:-}"
    "$MCX_CA_PEM"
    "$PROJECT_DIR"
    "$mode"
    "${MCX_CONTACTS:-}" # optional private-call list: name=uri|...
)

run_there "${vals[@]}" <<'REMOTE'
set -euo pipefail
sip_host=$1 sip_port=$2 idms=$3 client_id=$4 redirect=$5 domain=$6 psi=$7 group_uri=$8 group_name=$9
ca=${10} mode=${12} contacts=${13}
case "${11}" in /*) proj=${11} ;; *) proj="$HOME/${11}" ;; esac
out="$proj/app/src/main/assets/provisioning.json"

if [ ! -f "$ca" ]; then
    if [ "$mode" = "--if-ca" ]; then
        echo "WARN provisioning.json not (re)generated: no CA at $ca (deploy TossiCore MCX, or run cmd/mcx-certs); the APK cannot connect without it" >&2
        exit 0
    fi
    echo "ERROR no TossiCore MCX CA at $ca: deploy TossiCore MCX (or run cmd/mcx-certs) first" >&2
    exit 1
fi
# The bundled file must hold exactly one public CA certificate and never key material.
if grep -q 'PRIVATE KEY' "$ca"; then
    echo "ERROR $ca contains a private key; refusing to bundle it" >&2
    exit 1
fi
if [ "$(grep -c -- '-----BEGIN CERTIFICATE-----' "$ca")" != 1 ]; then
    echo "ERROR $ca must hold exactly one PEM certificate" >&2
    exit 1
fi
openssl x509 -in "$ca" -noout -ext basicConstraints 2>/dev/null | grep -q 'CA:TRUE' || {
    echo "ERROR $ca is not a readable CA certificate (basicConstraints CA:TRUE)" >&2
    exit 1
}
if ! openssl x509 -in "$ca" -noout -checkend 0 > /dev/null; then
    echo "ERROR the CA certificate in $ca has expired" >&2
    exit 1
fi

mkdir -p "$(dirname "$out")"
tmp="$(mktemp "$out.XXXX")"
python3 -I - "$tmp" "$sip_host" "$sip_port" "$idms" "$client_id" "$redirect" "$domain" "$psi" "$group_uri" "$group_name" "$ca" "$contacts" <<'PY'
import json, sys
(out, sip_host, sip_port, idms, client_id, redirect, domain, psi, group_uri, group_name, ca, contacts) = sys.argv[1:]
people = []
for entry in filter(None, contacts.split("|")):
    name, _, uri = entry.partition("=")
    if not uri.startswith("sip:") or "@" not in uri:
        sys.exit("MCX_CONTACTS: %r is not name=sip:user@host" % entry)
    people.append({"uri": uri.strip(), "name": name.strip() or uri.strip()})
with open(ca, encoding="ascii") as f:
    ca_pem = f.read().strip() + "\n"
doc = {
    "sipHost": sip_host,
    "sipPort": int(sip_port),
    "idmsBaseUrl": idms,
    "clientId": client_id,
    "redirectUri": redirect,
    "domain": domain,
    "mcpttPsi": psi,
    "groups": [{"uri": group_uri, "name": group_name or group_uri}] if group_uri else [],
    "contacts": people,
    "caPem": ca_pem,
}
with open(out, "w", encoding="utf-8") as f:
    json.dump(doc, f, indent=2)
    f.write("\n")
PY
chmod 644 "$tmp"
mv -f "$tmp" "$out"
fp="$(openssl x509 -in "$ca" -noout -fingerprint -sha256 | cut -d= -f2)"
echo "provisioning.json written: $out (CA SHA-256 $fp)"
REMOTE
