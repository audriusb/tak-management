#!/bin/bash
# Put the Let's Encrypt certificate of the internal zone on TAK Server's
# enrollment port 8446 (installed by tak-management/deploy).
#
# Why a public certificate there: devices enroll before they trust TAK's own
# CA, and TAK clients (ATAK "quick connect", TAK Onboard) accept a publicly
# trusted certificate for enrollment. Clients connect to ONBOARD_NAME /
# TAILNET_HOST, both covered by the wildcard.
#
# Usage: tak-stack-tak-cert [--no-restart]
set -euo pipefail
LE=/etc/letsencrypt/live/@@LE_INTERNAL@@
DST=@@STACK_DIR@@/takserver/certs
PASS=@@SECRETS_DIR@@/tak_cert_pass
IMAGE=$(cat @@STACK_DIR@@/takserver/image-takserver 2>/dev/null || true)
[[ -n $IMAGE ]] || { echo "TAK image not built yet"; exit 1; }

tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
openssl pkcs12 -export -in "$LE/fullchain.pem" -inkey "$LE/privkey.pem" \
    -name enroll -out "$tmp/enroll.p12" -passout "file:$PASS"
cp "$PASS" "$tmp/pass"
chmod -R a+rX "$tmp"
# keytool from the TAK image itself (same Java as TAK, nothing on the host).
docker run --rm -u 0 -v "$tmp:/w" --entrypoint keytool "$IMAGE" \
    -importkeystore -noprompt -srcstoretype PKCS12 -srckeystore /w/enroll.p12 \
    -srcstorepass:file /w/pass -destkeystore /w/enroll.jks -deststoretype JKS \
    -deststorepass:file /w/pass >/dev/null
install -m 0640 -o 1001 -g 0 "$tmp/enroll.jks" "$DST/tak-enroll.jks"
echo "TAK enrollment keystore updated"

if [[ ${1:-} != --no-restart ]] && docker inspect takserver >/dev/null 2>&1; then
    docker restart takserver >/dev/null
    echo "takserver restarted"
fi
