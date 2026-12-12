#!/bin/bash
# Install the internal zone's Let's Encrypt certificate into FreeIPA's web
# server (httpd) and directory server (LDAPS 636 / StartTLS 389). Installed
# by tak-management/deploy; run by the certbot hook and on first install.
#
# FreeIPA keeps its own copies of its service certificates and never sees
# renewals. ipa-server-certinstall is not used: it needs the Directory
# Manager password interactively and refuses to run once the current
# certificate has expired. This does the same file swap directly, as root
# inside the container, with the passphrases FreeIPA keeps on disk.
#
# Safety: everything replaced is backed up inside the container and restored
# if the service does not come back; at the end LDAPS must serve the new
# certificate (guards against the in-container part silently not running).
set -u
C=@@IPA_CONTAINER@@
L=/etc/letsencrypt/live/@@LE_INTERNAL@@
STAGE=/root/lecert
BK=$STAGE/backup-$(date +%Y%m%d-%H%M%S)
log() { logger -t tak-stack-ipa-cert -- "$*"; echo "$*"; }

podman container exists "$C" || { log "ERROR: container $C not found"; exit 1; }

podman exec "$C" mkdir -p "$STAGE" "$BK" || exit 1
for f in cert chain privkey; do
    podman cp "$(readlink -f "$L/$f.pem")" "$C:$STAGE/$f.pem" || { log "ERROR: copy $f.pem"; exit 1; }
done

# NOTE: "exec -i": without it the here-document never reaches the container
# and the script "succeeds" without doing anything.
podman exec -i -e BK="$BK" -e STAGE="$STAGE" "$C" bash -s <<'EOF'
set -u
rc=0
cd "$STAGE" || exit 1
chmod 600 privkey.pem
# One file per CA certificate of the chain.
rm -f ca*.pem
awk '/BEGIN CERT/{n++} {print > ("ca" n ".pem")}' chain.pem

# 1. trust the chain's CAs. chain.pem ends with a CA signed by a root that
#    is NOT in the file (e.g. ISRG Root X2 cross-signed by ISRG Root X1).
#    FreeIPA only adds a CA whose issuer it already knows, so take that
#    root from the container's system trust store and install top-down.
top=$(ls ca[0-9]*.pem | sort -V | tail -1)
anchor=$(openssl x509 -in "$top" -noout -issuer -nameopt RFC2253 | sed 's/^issuer=//')
if [ "$anchor" != "$(openssl x509 -in "$top" -noout -subject -nameopt RFC2253 | sed 's/^subject=//')" ]; then
    rm -rf sys; mkdir sys
    (cd sys && awk '/BEGIN CERT/{n++} n{print > ("s" n ".pem")}' /etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem)
    for f in sys/s*.pem; do
        [ "$(openssl x509 -in "$f" -noout -subject -nameopt RFC2253 | sed 's/^subject=//')" = "$anchor" ] \
            && { cp "$f" ca99root.pem; break; }
    done
    rm -rf sys
    [ -f ca99root.pem ] || echo "WARN: root '$anchor' not in the system trust store"
fi
for c in $(ls ca*.pem | sort -rV); do
    out=$(ipa-cacert-manage install "$c" -t C,, 2>&1) \
        || echo "$out" | grep -qi "already" \
        || { echo "ERROR: FreeIPA refused CA $(openssl x509 -in "$c" -noout -subject -nameopt RFC2253)"; rc=1; }
done
# The ipa tools trust only /etc/ipa/ca.crt: add the chain right away, so
# they keep talking to this server once httpd serves the new certificate.
cat ca*.pem >> /etc/ipa/ca.crt

# 2. httpd
HCRT=/var/lib/ipa/certs/httpd.crt
HKEY=/var/lib/ipa/private/httpd.key
HPW=$(ls /var/lib/ipa/passwds/*-443-RSA | head -1)
cp -p "$HCRT" "$HKEY" "$BK"/
cat cert.pem chain.pem > httpd.crt.new
openssl pkcs8 -topk8 -v2 aes256 -in privkey.pem -passout "file:$HPW" -out httpd.key.new
if [ "$(openssl pkey -in httpd.key.new -passin "file:$HPW" -pubout | sha256sum)" \
   = "$(openssl x509 -in cert.pem -noout -pubkey | sha256sum)" ]; then
    install -m 0600 -o root -g root httpd.crt.new "$HCRT"
    install -m 0600 -o root -g root httpd.key.new "$HKEY"
    restorecon "$HCRT" "$HKEY" 2>/dev/null || true
    if systemctl restart httpd && sleep 3 && systemctl is-active -q httpd; then
        echo "httpd: new certificate installed"
    else
        echo "ERROR: httpd failed with the new certificate, rolling back"
        cp -p "$BK"/httpd.crt "$HCRT"; cp -p "$BK"/httpd.key "$HKEY"
        systemctl restart httpd; rc=1
    fi
else
    echo "ERROR: httpd key/certificate mismatch, httpd untouched"; rc=1
fi
rm -f httpd.key.new

# 3. dirsrv: NSS database; keep the nickname dirsrv is configured with
DB=$(ls -d /etc/dirsrv/slapd-*/ | head -1); DB=${DB%/}
INST=${DB##*/slapd-}
NICK=$(sed -n 's/^nsSSLPersonalitySSL: //Ip' "$DB/dse.ldif" | head -1)
NICK=${NICK:-Server-Cert}
PWF="$DB/pwdfile.txt"
mkdir -p "$BK/nssdb" && cp -p "$DB"/cert9.db "$DB"/key4.db "$DB"/pkcs11.txt "$BK/nssdb"/ 2>/dev/null
for c in ca*.pem; do
    n=$(openssl x509 -in "$c" -noout -subject -nameopt RFC2253 | sed 's/^subject=//')
    certutil -L -d "$DB" -n "$n" >/dev/null 2>&1 || certutil -A -d "$DB" -n "$n" -t "C,," -a -i "$c" -f "$PWF"
done
P12PW=$(openssl rand -hex 16)
openssl pkcs12 -export -in cert.pem -inkey privkey.pem -name "$NICK" -out server.p12 -passout "pass:$P12PW"
certutil -F -d "$DB" -n "$NICK" -f "$PWF" 2>/dev/null || certutil -D -d "$DB" -n "$NICK" 2>/dev/null
if pk12util -i server.p12 -d "$DB" -k "$PWF" -W "$P12PW" >/dev/null \
   && chown dirsrv:dirsrv "$DB"/*.db \
   && systemctl restart "dirsrv@$INST" && sleep 5 && systemctl is-active -q "dirsrv@$INST"; then
    echo "dirsrv: new certificate installed (nickname $NICK)"
else
    echo "ERROR: dirsrv failed with the new certificate, rolling back"
    cp -p "$BK"/nssdb/* "$DB"/
    systemctl restart "dirsrv@$INST"; rc=1
fi
rm -f server.p12 privkey.pem
# Rebuild FreeIPA's local CA bundles from the directory (runs as root, no
# login needed; needs the chain trusted, see step 1).
ipa-certupdate >/dev/null 2>&1 || { echo "ERROR: ipa-certupdate failed"; rc=1; }
exit $rc
EOF
rc=$?

if [ $rc -eq 0 ]; then
    want=$(openssl x509 -in "$L/cert.pem" -noout -fingerprint -sha256)
    got=$(echo | timeout 10 openssl s_client -connect 127.0.0.1:636 2>/dev/null | openssl x509 -noout -fingerprint -sha256 2>/dev/null)
    if [ "$want" = "$got" ]; then
        log "FreeIPA: LDAPS serves the new certificate"
    else
        log "ERROR: FreeIPA LDAPS still serves another certificate (${got:-none})"; rc=1
    fi
else
    log "ERROR: FreeIPA certificate update failed, backups in $C:$BK"
fi
exit $rc
