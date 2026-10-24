#!/usr/bin/env bash
# Provisions the OnlyMe call-signalling backend on the Azure VM.
#
# Idempotent: safe to re-run. Installs Node, creates an unprivileged service
# user, wires systemd, and adds Caddy path routing so the API goes to the
# backend while LiveKit signalling keeps going to LiveKit.
#
# Secrets: the LiveKit key/secret are read out of /etc/livekit.yaml (the single
# source of truth on the box) and written to /etc/onlyme-backend.env, root-owned
# and group-readable only by the service user. Nothing secret is in the repo.
#
# Usage (from the laptop):
#   scp -i key.pem -r server/backend azureuser@<ip>:/tmp/
#   ssh -i key.pem azureuser@<ip> "sudo bash /tmp/backend/provision-vm.sh <FIREBASE_PROJECT_ID>"
#
# The Firebase project ID is required on first run. On later runs it is reused
# from the existing env file if omitted.

set -euo pipefail

APP_DIR=/opt/onlyme-backend
ENV_FILE=/etc/onlyme-backend.env
UNIT=/etc/systemd/system/onlyme-backend.service
CADDYFILE=/etc/caddy/Caddyfile
SRC_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FIREBASE_PROJECT_ID_ARG="${1:-}"
# Second argument: the app's SHA-256 signing fingerprint, for App Links.
# Reused from the existing env file when omitted.
ANDROID_SHA256_ARG="${2:-}"

echo "==> 1/7 Installing Node.js from the distro repo"
if ! command -v node >/dev/null 2>&1; then
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y -qq nodejs
fi
NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]')"
if [ "$NODE_MAJOR" -lt 18 ]; then
  echo "FATAL: Node 18+ required (global fetch, crypto.X509Certificate). Found $(node -v)." >&2
  exit 1
fi
echo "    node $(node -v)"

echo "==> 2/7 Creating unprivileged service user 'onlyme'"
if ! id -u onlyme >/dev/null 2>&1; then
  useradd --system --no-create-home --shell /usr/sbin/nologin onlyme
  echo "    created"
else
  echo "    already exists"
fi

echo "==> 3/7 Installing application files to $APP_DIR"
mkdir -p "$APP_DIR/lib"
install -m 0644 "$SRC_DIR/server.mjs" "$APP_DIR/server.mjs"
for f in mint-token verify-firebase store fcm app; do
  install -m 0644 "$SRC_DIR/lib/$f.mjs" "$APP_DIR/lib/$f.mjs"
done
# Strip any CRLF that survived the trip from Windows.
sed -i 's/\r$//' "$APP_DIR/server.mjs" "$APP_DIR"/lib/*.mjs
chown -R root:onlyme "$APP_DIR"
chmod 0750 "$APP_DIR" "$APP_DIR/lib"
echo "    installed server.mjs + lib/{mint-token,verify-firebase,store,fcm,app}.mjs"

echo "==> 4/7 Building $ENV_FILE"
# Pull the live LiveKit credentials straight out of its config so the two can
# never drift apart.
KEYS_LINE="$(awk '/^keys:/{getline; print; exit}' /etc/livekit.yaml)"
LK_KEY="$(echo "$KEYS_LINE" | sed 's/^[[:space:]]*//; s/:.*//')"
LK_SECRET="$(echo "$KEYS_LINE" | sed 's/.*:[[:space:]]*//')"
if [ -z "$LK_KEY" ] || [ -z "$LK_SECRET" ]; then
  echo "FATAL: could not parse keys from /etc/livekit.yaml" >&2
  exit 1
fi
echo "    livekit api key: $LK_KEY (secret ${#LK_SECRET} chars, not shown)"

# FCM service account. Contains a private key that can send push as this
# project, so it is installed outside the app directory with tight permissions
# and never lives in the repo. Copy it to /tmp/onlyme-sa.json before running.
SA_DEST=/etc/onlyme-fcm-sa.json
SA_STAGED=/tmp/onlyme-sa.json
if [ -f "$SA_STAGED" ]; then
  install -m 0640 -o root -g onlyme "$SA_STAGED" "$SA_DEST"
  shred -u "$SA_STAGED" 2>/dev/null || rm -f "$SA_STAGED"
  echo "    FCM service account installed to $SA_DEST (staged copy shredded)"
elif [ -f "$SA_DEST" ]; then
  chown root:onlyme "$SA_DEST"
  chmod 0640 "$SA_DEST"
  echo "    FCM service account already present at $SA_DEST"
else
  SA_DEST=""
  echo "    WARNING: no FCM service account. Calls will NOT ring;"
  echo "             the callee must keep the app open to poll."
  echo "             To enable: scp the service-account JSON to /tmp/onlyme-sa.json and re-run."
fi

# Firebase project ID: prefer the argument, else reuse what is already deployed.
if [ -n "$FIREBASE_PROJECT_ID_ARG" ]; then
  FB_PROJECT="$FIREBASE_PROJECT_ID_ARG"
  echo "    firebase project: $FB_PROJECT (from argument)"
elif [ -f "$ENV_FILE" ] && grep -q '^FIREBASE_PROJECT_ID=' "$ENV_FILE"; then
  FB_PROJECT="$(grep '^FIREBASE_PROJECT_ID=' "$ENV_FILE" | cut -d= -f2-)"
  echo "    firebase project: $FB_PROJECT (reused from existing env)"
else
  echo "FATAL: no Firebase project ID." >&2
  echo "Pass it as the first argument: sudo bash provision-vm.sh <FIREBASE_PROJECT_ID>" >&2
  exit 1
fi

# App Links fingerprint: prefer the argument, else reuse what is deployed.
if [ -n "$ANDROID_SHA256_ARG" ]; then
  ANDROID_SHA256="$ANDROID_SHA256_ARG"
  echo "    android cert sha256: supplied"
elif [ -f "$ENV_FILE" ] && grep -q '^ONLYME_ANDROID_CERT_SHA256=' "$ENV_FILE"; then
  ANDROID_SHA256="$(grep '^ONLYME_ANDROID_CERT_SHA256=' "$ENV_FILE" | cut -d= -f2-)"
  echo "    android cert sha256: reused from existing env"
else
  ANDROID_SHA256=""
  echo "    WARNING: no signing fingerprint. Invite links will open the BROWSER,"
  echo "             not the app. Pass it as the second argument to fix:"
  echo "             sudo bash provision-vm.sh <PROJECT_ID> <SHA256>"
fi

cat > "$ENV_FILE" <<EOF
# Generated by provision-vm.sh - do not edit by hand.
# Consumed by onlyme-backend.service via EnvironmentFile.
LIVEKIT_API_KEY=$LK_KEY
LIVEKIT_API_SECRET=$LK_SECRET
FIREBASE_PROJECT_ID=$FB_PROJECT
# Service-account key used to send FCM pushes. Absent => calls cannot ring and
# the callee has to keep the app open to poll.
FIREBASE_SERVICE_ACCOUNT_FILE=$SA_DEST
ONLYME_WS_URL=wss://onlyme-manav.duckdns.org
ONLYME_PUBLIC_URL=https://onlyme-manav.duckdns.org
# Signing-certificate fingerprint(s) published at /.well-known/assetlinks.json.
# Android only opens invite links directly in the app when one of these matches
# the installed build. A release build needs its release fingerprint added.
ONLYME_ANDROID_PACKAGE=com.onlyme.call
ONLYME_ANDROID_CERT_SHA256=$ANDROID_SHA256
# Short TTL: a LiveKit token cannot be revoked, so this is the window in which a
# leaked one is useful.
ONLYME_TOKEN_TTL=900
ONLYME_RATE_MAX=30
ONLYME_USERS_FILE=/var/lib/onlyme/users.json
ONLYME_INVITES_FILE=/var/lib/onlyme/invites.json
HOST=127.0.0.1
PORT=8080
EOF
chown root:onlyme "$ENV_FILE"
chmod 0640 "$ENV_FILE"
echo "    written (root:onlyme, 0640)"

echo "==> 5/7 Installing systemd unit"
install -m 0644 "$SRC_DIR/onlyme-backend.service" "$UNIT"
sed -i 's/\r$//' "$UNIT"
systemctl daemon-reload
systemctl enable onlyme-backend >/dev/null 2>&1 || true
systemctl restart onlyme-backend
sleep 3
if ! systemctl is-active --quiet onlyme-backend; then
  echo "FATAL: service failed to start. Recent logs:" >&2
  journalctl -u onlyme-backend -n 25 --no-pager >&2
  exit 1
fi
echo "    service active"

echo "==> 6/7 Adding Caddy path routing"
if ! grep -q "127.0.0.1:8080" "$CADDYFILE" 2>/dev/null; then
  cp "$CADDYFILE" "${CADDYFILE}.bak.$(date +%s)"
fi
if caddy list-modules 2>/dev/null | grep -q '^layer4' \
  && grep -q "turn-onlyme-manav.duckdns.org" "$CADDYFILE" 2>/dev/null; then
  cat > "$CADDYFILE" <<'EOF'
{
	servers :443 {
		listener_wrappers {
			layer4 {
				@turn_tls tls sni turn-onlyme-manav.duckdns.org
				route @turn_tls {
					proxy tcp/127.0.0.1:443
				}
			}
			tls
		}
	}
}

onlyme-manav.duckdns.org {
	bind 4.187.239.242
	# Backend API. Ordered before the catch-all so LiveKit never sees these.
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

turn-onlyme-manav.duckdns.org {
	bind 4.187.239.242
	tls {
		issuer acme {
			disable_tlsalpn_challenge
		}
	}
	respond "OnlyMe TURN endpoint" 200
}
EOF
else
  cat > "$CADDYFILE" <<'EOF'
onlyme-manav.duckdns.org {
	# Backend API. Ordered before the catch-all so LiveKit never sees these.
	# NOTE: Caddyfile does not allow single-line blocks - the opening brace must
	# end the line, or adaptation fails with "Unexpected next token after '{'".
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
	# Invite links opened in a browser.
	handle /i/* {
		reverse_proxy 127.0.0.1:8080
	}
	# Digital Asset Links: how Android verifies invite links belong to the app.
	handle /.well-known/* {
		reverse_proxy 127.0.0.1:8080
	}

	# Everything else is LiveKit: signalling websocket, /rtc/validate, etc.
	handle {
		reverse_proxy 127.0.0.1:7880
	}
}
EOF
fi
caddy validate --config "$CADDYFILE" --adapter caddyfile >/dev/null 2>&1 \
  && echo "    Caddyfile valid" \
  || { echo "FATAL: Caddyfile invalid" >&2; exit 1; }
systemctl reload caddy
echo "    caddy reloaded"

echo "==> 7/7 Smoke test"
sleep 1
echo -n "    local  /healthz: "
curl -fsS http://127.0.0.1:8080/healthz && echo
echo -n "    public /healthz: "
curl -fsS https://onlyme-manav.duckdns.org/healthz && echo
echo -n "    /me without a token (expect 401): "
curl -s -o /dev/null -w '%{http_code}\n' https://onlyme-manav.duckdns.org/me
echo "    FCM status from the service log:"
journalctl -u onlyme-backend -n 20 --no-pager | grep -iE "FCM|WARNING" | tail -4 | sed 's/^/      /' || true

echo
echo "======================================================================"
echo "Deployed. Auth is now Firebase ID tokens; there is no pre-shared key"
echo "and no public /token route. Clients cannot name rooms."
echo "Firebase project: $FB_PROJECT"
echo "======================================================================"
