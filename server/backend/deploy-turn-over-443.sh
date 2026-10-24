#!/usr/bin/env bash
# Enables LiveKit TURN/TLS on public TCP/443 without breaking the existing
# HTTPS/WebSocket/API endpoint on the same VM.
#
# Topology after this script:
#   public 443 (Caddy + caddy-l4)
#     SNI onlyme-manav.duckdns.org       -> normal Caddy HTTP app -> backend/LiveKit WS
#     SNI turn-onlyme-manav.duckdns.org  -> raw TCP proxy -> LiveKit TURN/TLS on 127.0.0.1:443
#
# Prerequisite: turn-onlyme-manav.duckdns.org must point to this VM's public IP.

set -euo pipefail

MAIN_DOMAIN="${MAIN_DOMAIN:-onlyme-manav.duckdns.org}"
TURN_DOMAIN="${TURN_DOMAIN:-turn-onlyme-manav.duckdns.org}"
PUBLIC_IP="${PUBLIC_IP:-4.187.239.242}"
LIVEKIT_CONFIG="${LIVEKIT_CONFIG:-/etc/livekit.yaml}"
CADDYFILE="${CADDYFILE:-/etc/caddy/Caddyfile}"
CADDY_BIN="$(command -v caddy || true)"
LIVEKIT_SERVICE="${LIVEKIT_SERVICE:-livekit}"
TURN_CERT_DIR="${TURN_CERT_DIR:-/etc/livekit-turn}"
SYNC_SCRIPT="/usr/local/sbin/onlyme-sync-turn-cert.sh"
SYNC_SERVICE="/etc/systemd/system/onlyme-sync-turn-cert.service"
SYNC_TIMER="/etc/systemd/system/onlyme-sync-turn-cert.timer"

need_root() {
  if [ "$(id -u)" -ne 0 ]; then
    echo "FATAL: run as root: sudo bash $0" >&2
    exit 1
  fi
}

backup_file() {
  local file="$1"
  if [ -f "$file" ]; then
    cp "$file" "${file}.bak.$(date +%Y%m%d-%H%M%S)"
  fi
}

section() {
  echo
  echo "==> $*"
}

need_root

section "0/8 Preflight"
if [ -z "$CADDY_BIN" ]; then
  echo "FATAL: caddy is not installed or not on PATH" >&2
  exit 1
fi
if [ ! -f "$LIVEKIT_CONFIG" ]; then
  echo "FATAL: $LIVEKIT_CONFIG not found" >&2
  exit 1
fi
# Caddy must bind the VM's PRIVATE address, not the public one and not all
# addresses. The public IP lives on Azure's NAT and never exists on the VM, so
# binding it fails ("cannot assign requested address"). Binding everything
# would also grab 127.0.0.1:443, which LiveKit's TURN listener needs.
PRIVATE_IP="${PRIVATE_IP:-$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}')}"
if [ -z "$PRIVATE_IP" ] || ! ip -4 addr show | grep -q "inet $PRIVATE_IP/"; then
  echo "FATAL: could not determine this VM's private IP (got '${PRIVATE_IP:-nothing}')." >&2
  echo "Set it explicitly: sudo PRIVATE_IP=172.16.0.4 bash $0" >&2
  exit 1
fi
if ss -tlnH 'sport = :443' | grep -q '127.0.0.1:443'; then
  echo "    note: something already listens on 127.0.0.1:443 (expected only on a re-run)"
fi
echo "    main domain: $MAIN_DOMAIN"
echo "    TURN domain: $TURN_DOMAIN"
echo "    public IP:   $PUBLIC_IP"
echo "    private IP:  $PRIVATE_IP (Caddy binds this)"
echo "    caddy:       $CADDY_BIN ($("$CADDY_BIN" version 2>/dev/null || true))"
echo "    livekit:     $LIVEKIT_CONFIG"

section "1/8 Checking DNS"
DNS_IP="$(getent ahostsv4 "$TURN_DOMAIN" | awk '{print $1; exit}' || true)"
if [ "$DNS_IP" != "$PUBLIC_IP" ]; then
  echo "FATAL: $TURN_DOMAIN resolves to '${DNS_IP:-nothing}', expected $PUBLIC_IP." >&2
  echo "Create/update the DuckDNS A record first, then re-run." >&2
  exit 1
fi
echo "    $TURN_DOMAIN -> $DNS_IP"

section "2/8 Installing Go + xcaddy if needed"
export DEBIAN_FRONTEND=noninteractive
if ! command -v go >/dev/null 2>&1; then
  apt-get update -qq
  apt-get install -y -qq golang-go
fi
if ! command -v xcaddy >/dev/null 2>&1; then
  env GOBIN=/usr/local/bin go install github.com/caddyserver/xcaddy/cmd/xcaddy@latest
fi
echo "    go:     $(go version)"
echo "    xcaddy: $(xcaddy version 2>/dev/null || echo installed)"

section "3/8 Building Caddy with layer4"
CADDY_VERSION="$("$CADDY_BIN" version | awk '{print $1}')"
build_dir="$(mktemp -d)"
pushd "$build_dir" >/dev/null
xcaddy build "$CADDY_VERSION" --with github.com/mholt/caddy-l4
popd >/dev/null
backup_file "$CADDY_BIN"
install -m 0755 "$build_dir/caddy" "$CADDY_BIN"
sync
rm -rf "$build_dir"
echo "    installed: $("$CADDY_BIN" version)"
layer4_ok=0
for i in 1 2 3; do
  if "$CADDY_BIN" list-modules 2>/dev/null | grep -q '^layer4'; then
    layer4_ok=1
    break
  fi
  sleep 1
done
if [ "$layer4_ok" -ne 1 ]; then
  echo "FATAL: rebuilt Caddy does not list layer4 modules" >&2
  exit 1
fi

section "4/8 Writing Caddyfile with SNI mux"
# Render to a temp file and validate it BEFORE it replaces the live file, so a
# bad render can never sit on disk waiting for the next Caddy restart.
# Heredoc rule: this is an unquoted heredoc so variables expand. Never put
# backticks or command substitutions in the comments below - bash runs them.
CADDYFILE_NEW="${CADDYFILE}.new"
cat > "$CADDYFILE_NEW" <<EOF
{
	# Must match the sites' listener address EXACTLY. Sites bind the private
	# IP, so a plain ":443" here would silently match nothing.
	servers $PRIVATE_IP:443 {
		listener_wrappers {
			layer4 {
				@turn_tls tls sni $TURN_DOMAIN
				route @turn_tls {
					# LiveKit TURN/TLS listens on 127.0.0.1:443.
					# Caddy binds only the private IP and forwards TURN by SNI.
					proxy tcp/127.0.0.1:443
				}
			}
			tls
		}
	}
}

$MAIN_DOMAIN {
	# Bind the private IP: Azure NATs public traffic to it, and it leaves
	# 127.0.0.1:443 free for LiveKit TURN.
	bind $PRIVATE_IP
	handle /healthz {
		reverse_proxy 127.0.0.1:8080
	}
	handle /register {
		reverse_proxy 127.0.0.1:8080
	}
	handle /me {
		reverse_proxy 127.0.0.1:8080
	}
	handle /call/* {
		reverse_proxy 127.0.0.1:8080
	}
	handle /invite {
		reverse_proxy 127.0.0.1:8080
	}
	handle /invite/* {
		reverse_proxy 127.0.0.1:8080
	}
	handle /contacts {
		reverse_proxy 127.0.0.1:8080
	}
	handle /contacts/* {
		reverse_proxy 127.0.0.1:8080
	}
	handle /i/* {
		reverse_proxy 127.0.0.1:8080
	}
	handle /.well-known/* {
		reverse_proxy 127.0.0.1:8080
	}
	handle {
		reverse_proxy 127.0.0.1:7880
	}
}

$TURN_DOMAIN {
	bind $PRIVATE_IP
	# This site exists so Caddy obtains/renews a public cert for the TURN
	# hostname. The l4 SNI route above forwards real TURN connections before
	# they reach this HTTP handler.
	tls {
		issuer acme {
			disable_tlsalpn_challenge
		}
	}
	respond "OnlyMe TURN endpoint" 200
}
EOF
if ! "$CADDY_BIN" validate --config "$CADDYFILE_NEW" --adapter caddyfile; then
  echo "FATAL: rendered Caddyfile is invalid. Live Caddyfile NOT touched." >&2
  echo "Inspect the rejected render at $CADDYFILE_NEW" >&2
  exit 1
fi
echo "    Caddyfile valid"
# validate does not catch a "servers" block that matches no listener (the SNI
# router is then silently dropped). Check the adapted JSON really contains it.
if ! "$CADDY_BIN" adapt --config "$CADDYFILE_NEW" --adapter caddyfile 2>/dev/null \
  | grep -q '"wrapper":"layer4"'; then
  echo "FATAL: layer4 listener wrapper is not applied to any server. Live Caddyfile NOT touched." >&2
  exit 1
fi
echo "    layer4 SNI router present in adapted config"
backup_file "$CADDYFILE"
CADDYFILE_PREV="$(ls -1t "${CADDYFILE}".bak.* | head -1)"
mv "$CADDYFILE_NEW" "$CADDYFILE"
# A reload keeps the running process. If that process is an older binary than
# the one on disk (e.g. started before the layer4 rebuild), it cannot load the
# layer4 module, so do a full restart instead (a few seconds of downtime).
CADDY_PID="$(systemctl show -p MainPID --value caddy)"
if [ -n "$CADDY_PID" ] && [ "$CADDY_PID" != "0" ] && cmp -s "/proc/$CADDY_PID/exe" "$CADDY_BIN"; then
  CADDY_ACTION=reload
else
  CADDY_ACTION=restart
fi
echo "    applying with: systemctl $CADDY_ACTION caddy"
if ! systemctl "$CADDY_ACTION" caddy; then
  echo "FATAL: caddy $CADDY_ACTION failed. Restoring previous Caddyfile on disk." >&2
  cp "$CADDYFILE_PREV" "$CADDYFILE"
  systemctl restart caddy || true
  journalctl -u caddy -n 40 --no-pager >&2 || true
  exit 1
fi
sleep 3
if ! systemctl is-active --quiet caddy \
  || ! curl -fsS --max-time 10 --resolve "$MAIN_DOMAIN:443:$PRIVATE_IP" "https://$MAIN_DOMAIN/healthz" >/dev/null; then
  echo "FATAL: main domain unhealthy after reload. Restoring previous Caddyfile." >&2
  cp "$CADDYFILE_PREV" "$CADDYFILE"
  systemctl reload caddy || systemctl restart caddy
  journalctl -u caddy -n 40 --no-pager >&2 || true
  exit 1
fi
echo "    caddy reloaded, main domain healthy"

section "5/8 Installing TURN cert sync"
mkdir -p "$TURN_CERT_DIR"
cat > "$SYNC_SCRIPT" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

TURN_DOMAIN="${TURN_DOMAIN:-turn-onlyme-manav.duckdns.org}"
TURN_CERT_DIR="${TURN_CERT_DIR:-/etc/livekit-turn}"
LIVEKIT_SERVICE="${LIVEKIT_SERVICE:-livekit}"

find_cert() {
  find /var/lib/caddy/.local/share/caddy/certificates -type f -path "*/${TURN_DOMAIN}/${TURN_DOMAIN}.crt" 2>/dev/null | head -1
}

find_key() {
  find /var/lib/caddy/.local/share/caddy/certificates -type f -path "*/${TURN_DOMAIN}/${TURN_DOMAIN}.key" 2>/dev/null | head -1
}

cert="$(find_cert || true)"
key="$(find_key || true)"
if [ -z "$cert" ] || [ -z "$key" ]; then
  echo "FATAL: Caddy certificate for ${TURN_DOMAIN} not found yet" >&2
  exit 1
fi

mkdir -p "$TURN_CERT_DIR"
changed=0
if [ ! -f "$TURN_CERT_DIR/turn.crt" ] || ! cmp -s "$cert" "$TURN_CERT_DIR/turn.crt"; then
  install -m 0644 "$cert" "$TURN_CERT_DIR/turn.crt"
  changed=1
fi
if [ ! -f "$TURN_CERT_DIR/turn.key" ] || ! cmp -s "$key" "$TURN_CERT_DIR/turn.key"; then
  install -m 0600 "$key" "$TURN_CERT_DIR/turn.key"
  changed=1
fi

if [ "$changed" -eq 1 ]; then
  systemctl restart "$LIVEKIT_SERVICE"
  echo "synced TURN certificate and restarted ${LIVEKIT_SERVICE}"
else
  echo "TURN certificate already current"
fi
EOF
chmod 0755 "$SYNC_SCRIPT"

cat > "$SYNC_SERVICE" <<EOF
[Unit]
Description=Sync Caddy TURN certificate into LiveKit
After=caddy.service

[Service]
Type=oneshot
Environment=TURN_DOMAIN=$TURN_DOMAIN
Environment=TURN_CERT_DIR=$TURN_CERT_DIR
Environment=LIVEKIT_SERVICE=$LIVEKIT_SERVICE
ExecStart=$SYNC_SCRIPT
EOF

cat > "$SYNC_TIMER" <<'EOF'
[Unit]
Description=Daily OnlyMe TURN certificate sync

[Timer]
OnBootSec=5min
OnUnitActiveSec=12h
Persistent=true

[Install]
WantedBy=timers.target
EOF
systemctl daemon-reload
systemctl enable --now onlyme-sync-turn-cert.timer >/dev/null
echo "    sync timer enabled"

section "6/8 Waiting for Caddy TURN certificate"
for i in $(seq 1 24); do
  # Expected to fail for the first few tries while Caddy is still obtaining
  # the cert, so stay quiet until the last attempt.
  if "$SYNC_SCRIPT" 2>/dev/null; then
    break
  fi
  if [ "$i" -eq 24 ]; then
    echo "FATAL: TURN cert was not available after waiting. Check caddy logs." >&2
    journalctl -u caddy -n 80 --no-pager >&2 || true
    exit 1
  fi
  sleep 5
done

section "7/8 Configuring LiveKit embedded TURN"
backup_file "$LIVEKIT_CONFIG"
tmp_livekit="$(mktemp)"
awk '
  /^turn:/ { skip=1; next }
  /^[^[:space:]#][^:]*:/ { skip=0 }
  !skip { print }
' "$LIVEKIT_CONFIG" > "$tmp_livekit"
cat >> "$tmp_livekit" <<EOF

turn:
  enabled: true
  domain: $TURN_DOMAIN
  tls_port: 443
  bind_addresses:
    - 127.0.0.1
  cert_file: $TURN_CERT_DIR/turn.crt
  key_file: $TURN_CERT_DIR/turn.key
  ttl_seconds: 300
EOF
install -m 0644 "$tmp_livekit" "$LIVEKIT_CONFIG"
rm -f "$tmp_livekit"
systemctl restart "$LIVEKIT_SERVICE"
sleep 3
if ! systemctl is-active --quiet "$LIVEKIT_SERVICE"; then
  echo "FATAL: LiveKit failed after TURN config. Recent logs:" >&2
  journalctl -u "$LIVEKIT_SERVICE" -n 80 --no-pager >&2
  exit 1
fi
echo "    livekit restarted"

section "8/8 Smoke checks"
echo -n "    backend health: "
curl -fsS "https://$MAIN_DOMAIN/healthz" && echo
echo -n "    unauthenticated /me (expect 401): "
curl -s -o /dev/null -w '%{http_code}\n' "https://$MAIN_DOMAIN/me"
echo "    listeners:"
ss -tlnp | grep -E ':(443|7880|7881|7882|8080)\b' || true
echo "    livekit TURN log lines:"
journalctl -u "$LIVEKIT_SERVICE" -n 80 --no-pager | grep -i 'turn' | tail -10 || true

echo
echo "======================================================================"
echo "TURN-over-443 configured."
echo "Main endpoint: wss://$MAIN_DOMAIN"
echo "TURN endpoint: turns:$TURN_DOMAIN:443"
echo "Next: run a two-phone call, then force/block UDP to confirm relay fallback."
echo "======================================================================"
