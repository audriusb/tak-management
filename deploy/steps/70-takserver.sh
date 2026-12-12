# shellcheck shell=bash disable=SC2034  # template variables, read by render()
# TAK Server (hardened Docker images) from the package YOU download from
# tak.gov (TAK_ZIP, e.g. takserver-docker-hardened-5.8-RELEASE-103.zip).
# This kit does not ship or download TAK Server.
#
#  1. unpack the package, build its two images (server, DB) for
#     this machine's architecture — once per TAK version
#  2. own certificate authority (root + intermediate) with TAK's scripts:
#     server certificate, admin client certificate. The intermediate signs
#     the client certificates devices get at enrollment.
#  3. Let's Encrypt certificate on the enrollment port 8446
#  4. CoreConfig.xml from the template: users from FreeIPA (LDAP, read-only
#     account svc-tak), groups GROUP_PREFIX*
#  5. start, wait until healthy, make the admin certificate a TAK admin

TAK_DIR() { echo "$STACK_DIR/takserver"; }

tak_build_images() {
    local dir; dir=$(TAK_DIR)
    local src=$dir/src
    if [[ ! -d $src/$TAK_PKG ]]; then
        new_dir -m 0750 "$src"
        run unzip -q -o "$TAK_ZIP" -d "$src"
    fi
    # Listing read in full first: with pipefail, "unzip | grep -q" fails at
    # random (grep stops reading, unzip dies of SIGPIPE).
    grep -qx "$TAK_PKG/docker/Dockerfile.hardened-takserver" <<<"$TAK_ZIP_LIST" \
        || die "$TAK_ZIP is not a TAK Server *hardened docker* package (no docker/Dockerfile.hardened-takserver)"
    # The build copies tak/ into the image; its files must be readable.
    run chmod -R u+rwX "$src/$TAK_PKG/tak"
    local img df tak_arch
    case $(uname -m) in
        x86_64) tak_arch=amd64 ;;
        aarch64) tak_arch=arm64 ;;
        *) die "unsupported architecture $(uname -m)" ;;
    esac
    # Two images only: the zip's Dockerfile.ca is not needed, the CA is made
    # with the takserver image (same cert scripts, openssl and keytool).
    for img in "$TAK_IMAGE:Dockerfile.hardened-takserver" "$TAK_DB_IMAGE:Dockerfile.hardened-takserver-db"; do
        df=${img##*:}; img=${img%:*}
        if docker image inspect "$img" >/dev/null 2>&1; then
            ok "image $img present"; continue
        fi
        log "building $img (several minutes)"
        # TARGETARCH explicitly: only BuildKit sets it, and the DB image's
        # Dockerfile builds package URLs from it (empty -> 404). Docker
        # without the buildx plugin uses the legacy builder.
        run docker build -q --build-arg TARGETARCH="$tak_arch" -t "$img" \
            -f "$src/$TAK_PKG/docker/$df" "$src/$TAK_PKG" >/dev/null \
            || die "building $img failed"
    done
    [[ $DRY_RUN == 1 ]] || echo "$TAK_IMAGE" >"$dir/image-takserver"
}

# Certificate authority + server/admin certificates, created once.
tak_make_certs() {
    local certs; certs=$(TAK_DIR)/certs
    new_dir -m 0750 -o 1001 -g 0 "$certs"
    if [[ -f $certs/takserver.jks && -f $certs/intermediate-signing.jks ]]; then
        ok "TAK certificate authority present"; return 0
    fi
    [[ $DRY_RUN == 1 ]] && { log "[dry-run] would create the TAK CA"; return 0; }
    local envf; envf=$(mktemp); chmod 600 "$envf"
    # Passwords go through an env file, never the command line.
    cat >"$envf" <<EOF
CAPASS=$(secret tak_cert_pass)
PASS=$(secret tak_cert_pass)
STATE=$TAK_CERT_STATE
CITY=$TAK_CERT_CITY
ORGANIZATION=$TAK_CERT_ORG
ORGANIZATIONAL_UNIT=$TAK_CERT_OU
CA_NAME=$TAK_CA_NAME
EOF
    # One-off container of the takserver image (user tak, uid 1001, as the
    # server later): its /opt/tak/certs scripts write into files/.
    docker run --rm -i --env-file "$envf" -v "$certs:/opt/tak/certs/files" \
        --entrypoint bash "$TAK_IMAGE" -s <<'EOF' || { rm -f "$envf"; die "TAK certificate creation failed"; }
set -e
cd /opt/tak/certs
./makeRootCa.sh --ca-name "$CA_NAME"
# The intermediate CA signs enrollment certificates; makeCert asks to
# confirm making it the signing CA.
echo y | ./makeCert.sh ca intermediate
./makeCert.sh server takserver
./makeCert.sh client admin
# Copy of admin.p12 for the image's health check: AES instead of legacy RC2.
openssl pkcs12 -export -in files/admin.pem -inkey files/admin.key -passin env:PASS \
    -name admin -out files/admin-health.p12 -passout env:PASS
EOF
    rm -f "$envf"
    ok "TAK certificate authority created (root $TAK_CA_NAME + intermediate)"
}

tak_ready() {
    [[ $(docker inspect -f '{{.State.Health.Status}}' takserver 2>/dev/null) == healthy ]]
}

step_takserver() {
    local dir; dir=$(TAK_DIR)
    [[ -f ${TAK_ZIP:-} ]] || die "TAK_ZIP not found: download the TAK Server hardened Docker package from tak.gov and set TAK_ZIP in deploy.conf"
    # Package name/version from the zip itself (top folder).
    # The zip's file list, read once and in full. (Not "unzip | head": with
    # pipefail that pipeline fails at random when head stops reading and
    # unzip dies of SIGPIPE, and the step then ended without a message.)
    TAK_ZIP_LIST=$(unzip -Z1 "$TAK_ZIP") || die "cannot read $TAK_ZIP"
    TAK_PKG=${TAK_ZIP_LIST%%$'\n'*}; TAK_PKG=${TAK_PKG%%/*}
    TAK_VERSION=${TAK_PKG##*-hardened-}
    [[ -n $TAK_VERSION && $TAK_VERSION != "$TAK_PKG" ]] || die "cannot tell the TAK version from $TAK_ZIP"
    TAK_IMAGE=tak-stack/takserver:$TAK_VERSION
    TAK_DB_IMAGE=tak-stack/takserver-db:$TAK_VERSION
    info "TAK Server $TAK_VERSION"

    new_dir -m 0750 "$dir"
    new_dir -m 0750 -o 1001 -g 0 "$dir/logs" "$dir/mission-archive" "$dir/lib" "$dir/plugins-conf"
    ensure_stack_network
    tak_build_images
    tak_make_certs
    # ./mission-archive is mounted over the image's folder and would hide
    # its default mission-store.yml (the retention service fails without
    # it): seed it from the image once; later TAK writes its own.
    if [[ ! -f $dir/mission-archive/mission-store.yml && $DRY_RUN != 1 ]]; then
        docker run --rm --entrypoint cat "$TAK_IMAGE" /opt/tak/mission-archive/mission-store.yml \
            >"$dir/mission-archive/mission-store.yml" || die "could not copy mission-store.yml from $TAK_IMAGE"
        chown 1001:0 "$dir/mission-archive/mission-store.yml"
    fi

    # Enrollment port certificate (Let's Encrypt, internal zone).
    if [[ $DRY_RUN != 1 && ! -f $dir/certs/tak-enroll.jks ]]; then
        /usr/local/sbin/tak-stack-tak-cert --no-restart || die "enrollment keystore failed"
    fi

    TAK_SERVER_ID=$(secret tak_server_id 32)
    SECRET_TAK_CERT_PASS=$(secret tak_cert_pass)
    SECRET_IPA_SVC_TAK=$(secret ipa_svc_tak_password)
    SECRET_TAK_DB=$(secret tak_db_password)
    RENDER_CHANGED=0
    render "$TPL/takserver/CoreConfig.xml" "$dir/CoreConfig.xml" 0640 1001:0
    # TAK edits this file itself: only created once.
    [[ -f $dir/UserAuthenticationFile.xml ]] \
        || render "$TPL/takserver/UserAuthenticationFile.xml" "$dir/UserAuthenticationFile.xml" 0640 1001:0
    write_file "$dir/takserver.env" "ADMIN_CERT_PASS=$(secret tak_cert_pass)"$'\n' 0600
    render "$TPL/takserver/compose.yaml" "$dir/compose.yaml"
    local changed=$RENDER_CHANGED
    compose_up "$dir"
    ((changed)) && [[ $DRY_RUN != 1 ]] && docker restart takserver >/dev/null
    log "waiting for TAK Server (first start: database setup, several minutes)"
    wait_for 900 "TAK Server healthy" tak_ready
    [[ $DRY_RUN == 1 ]] && return 0

    # The admin client certificate becomes a TAK admin (idempotent).
    docker exec takserver java -jar /opt/tak/utils/UserManager.jar certmod -A /opt/tak/certs/files/admin.pem >/dev/null \
        || warn "could not register admin.pem as TAK admin"
    ok "TAK Server running: streaming $TAILNET_HOST:8089, enrollment $TAILNET_HOST:8446, admin UI https://$TAILNET_HOST:8443 (admin.p12)"
}
