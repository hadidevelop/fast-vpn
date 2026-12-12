#!/usr/bin/env bash
# Fast VPN DNS tunnel server: dnstt-server in front of a local SOCKS5 proxy.
#
#   curl -fsSL https://raw.githubusercontent.com/hadidevelop/fast-vpn/main/server/dnstt-setup.sh | sudo bash -s -- t.example.com
#
# Needs a fresh Ubuntu 20.04+ or Debian 11+ server with a public IPv4 and
# these DNS records at the domain's DNS host:
#   ns.example.com  A   <server IP>
#   t.example.com   NS  ns.example.com
#
# Options (environment): MTU (default 1232), SOCKS_PORT (1080), DNSTT_PORT
# (5300), GO_VERSION (1.24.4), NO_AUTH=1 for a proxy without login.
# Running it again keeps the key and the proxy login and rebuilds the rest.
# Remove everything: sudo bash dnstt-setup.sh --uninstall
set -euo pipefail

DOMAIN="${1:-}"
MTU="${MTU:-1232}"
SOCKS_PORT="${SOCKS_PORT:-1080}"
DNSTT_PORT="${DNSTT_PORT:-5300}"
GO_VERSION="${GO_VERSION:-1.24.4}"
DIR=/etc/fastvpn-dnstt
BIN=/usr/local/bin

say() { printf '\033[1;32m==>\033[0m %s\n' "$*"; }
die() { printf '\033[1;31mError:\033[0m %s\n' "$*" >&2; exit 1; }

[ "$(id -u)" = 0 ] || die "run as root (sudo)"

if [ "$DOMAIN" = "--uninstall" ]; then
	systemctl disable --now fastvpn-dnstt fastvpn-socks fastvpn-dnstt-nat 2>/dev/null || true
	rm -f /etc/systemd/system/fastvpn-dnstt.service /etc/systemd/system/fastvpn-socks.service \
		/etc/systemd/system/fastvpn-dnstt-nat.service "$BIN/dnstt-server" "$BIN/fastvpn-dnstt-nat"
	systemctl daemon-reload
	rm -rf "$DIR"
	say "removed"
	exit 0
fi

[ -n "$DOMAIN" ] || die "give the tunnel domain, e.g.: bash dnstt-setup.sh t.example.com"
DOMAIN="${DOMAIN%.}"
case "$DOMAIN" in
	*.*) ;;
	*) die "the tunnel domain looks wrong: $DOMAIN" ;;
esac

case "$(uname -m)" in
	x86_64 | amd64) GOARCH=amd64 ;;
	aarch64 | arm64) GOARCH=arm64 ;;
	armv7l | armv6l) GOARCH=armv6l ;;
	*) die "unsupported CPU: $(uname -m)" ;;
esac

say "installing packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq curl ca-certificates git iptables build-essential qrencode >/dev/null

mkdir -p "$DIR"
chmod 700 "$DIR"

# dnstt-server, built from its source with a recent Go.
if [ ! -x "$BIN/dnstt-server" ] || [ "${REBUILD:-0}" = 1 ]; then
	say "building dnstt-server"
	TMP="$(mktemp -d)"
	trap 'rm -rf "$TMP"' EXIT
	curl -fsSL --retry 3 "https://go.dev/dl/go${GO_VERSION}.linux-${GOARCH}.tar.gz" -o "$TMP/go.tgz" ||
		curl -fsSL --retry 3 "https://dl.google.com/go/go${GO_VERSION}.linux-${GOARCH}.tar.gz" -o "$TMP/go.tgz"
	tar -C "$TMP" -xzf "$TMP/go.tgz"
	git clone -q --depth 1 https://www.bamsoftware.com/git/dnstt.git "$TMP/dnstt" ||
		git clone -q --depth 1 https://github.com/net4people/dnstt.git "$TMP/dnstt" 2>/dev/null ||
		die "could not download the dnstt source"
	(cd "$TMP/dnstt/dnstt-server" && GOPATH="$TMP/gopath" GOCACHE="$TMP/cache" CGO_ENABLED=0 "$TMP/go/bin/go" build -trimpath -ldflags=-s -o "$BIN/dnstt-server" .)
fi

# A small SOCKS5 proxy on localhost only; dnstt-server hands it each stream.
if [ ! -x /usr/bin/microsocks ] && [ ! -x "$BIN/microsocks" ]; then
	say "installing microsocks"
	if ! apt-get install -y -qq microsocks >/dev/null 2>&1; then
		TMP2="$(mktemp -d)"
		git clone -q --depth 1 https://github.com/rofl0r/microsocks.git "$TMP2/m"
		make -s -C "$TMP2/m"
		install -m 755 "$TMP2/m/microsocks" "$BIN/microsocks"
		rm -rf "$TMP2"
	fi
fi
MICROSOCKS="$(command -v microsocks || echo "$BIN/microsocks")"

# Keys and the proxy login, kept across runs.
if [ ! -s "$DIR/server.key" ]; then
	say "generating the server key"
	"$BIN/dnstt-server" -gen-key -privkey-file "$DIR/server.key" -pubkey-file "$DIR/server.pub" >/dev/null
fi
chmod 600 "$DIR/server.key"
PUBKEY="$(tr -d ' \n' <"$DIR/server.pub")"

SOCKS_USER=""
SOCKS_PASS=""
if [ "${NO_AUTH:-0}" != 1 ]; then
	if [ ! -s "$DIR/socks.login" ]; then
		printf 'fv%s:%s\n' "$(head -c 4 /dev/urandom | od -An -tx1 | tr -d ' \n')" \
			"$(head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n')" >"$DIR/socks.login"
		chmod 600 "$DIR/socks.login"
	fi
	SOCKS_USER="$(cut -d: -f1 "$DIR/socks.login")"
	SOCKS_PASS="$(cut -d: -f2 "$DIR/socks.login")"
fi
echo "$DOMAIN" >"$DIR/domain"

id fastvpn >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin fastvpn
chown -R fastvpn: "$DIR"

AUTH_ARGS=""
[ -n "$SOCKS_USER" ] && AUTH_ARGS="-u $SOCKS_USER -P $SOCKS_PASS"

cat >/etc/systemd/system/fastvpn-socks.service <<EOF
[Unit]
Description=Fast VPN SOCKS5 proxy for the DNS tunnel
After=network.target

[Service]
User=fastvpn
ExecStart=$MICROSOCKS -i 127.0.0.1 -p $SOCKS_PORT $AUTH_ARGS
Restart=always
RestartSec=2
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
EOF

cat >/etc/systemd/system/fastvpn-dnstt.service <<EOF
[Unit]
Description=Fast VPN DNS tunnel (dnstt-server)
After=network-online.target fastvpn-socks.service
Wants=network-online.target fastvpn-socks.service

[Service]
User=fastvpn
ExecStart=$BIN/dnstt-server -udp :$DNSTT_PORT -privkey-file $DIR/server.key -mtu $MTU $DOMAIN 127.0.0.1:$SOCKS_PORT
Restart=always
RestartSec=2
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
EOF

# Port 53 is redirected to dnstt-server, so it runs without root and does
# not clash with a local resolver on 127.0.0.53.
cat >"$BIN/fastvpn-dnstt-nat" <<EOF
#!/bin/sh
for t in iptables ip6tables; do
	command -v \$t >/dev/null 2>&1 || continue
	\$t -C INPUT -p udp --dport $DNSTT_PORT -j ACCEPT 2>/dev/null || \$t -I INPUT -p udp --dport $DNSTT_PORT -j ACCEPT
	\$t -C INPUT -p udp --dport 53 -j ACCEPT 2>/dev/null || \$t -I INPUT -p udp --dport 53 -j ACCEPT
	\$t -t nat -C PREROUTING -p udp --dport 53 -j REDIRECT --to-ports $DNSTT_PORT 2>/dev/null ||
		\$t -t nat -I PREROUTING -p udp --dport 53 -j REDIRECT --to-ports $DNSTT_PORT 2>/dev/null || true
done
EOF
chmod 755 "$BIN/fastvpn-dnstt-nat"

cat >/etc/systemd/system/fastvpn-dnstt-nat.service <<EOF
[Unit]
Description=Fast VPN DNS tunnel: port 53 to $DNSTT_PORT
After=network.target
Before=fastvpn-dnstt.service

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=$BIN/fastvpn-dnstt-nat

[Install]
WantedBy=multi-user.target
EOF

if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q active; then
	ufw allow 53/udp >/dev/null
	ufw allow "$DNSTT_PORT/udp" >/dev/null
fi

say "starting services"
systemctl daemon-reload
systemctl enable --now fastvpn-dnstt-nat >/dev/null 2>&1
systemctl enable fastvpn-socks fastvpn-dnstt >/dev/null 2>&1
systemctl restart fastvpn-socks fastvpn-dnstt
sleep 1
systemctl is-active --quiet fastvpn-dnstt || die "dnstt-server did not start: journalctl -u fastvpn-dnstt"
systemctl is-active --quiet fastvpn-socks || die "the SOCKS proxy did not start: journalctl -u fastvpn-socks"

urlenc() {
	local s="$1" out="" c i
	for ((i = 0; i < ${#s}; i++)); do
		c="${s:i:1}"
		case "$c" in
			[a-zA-Z0-9.~_-]) out+="$c" ;;
			*) out+="$(printf '%%%02X' "'$c")" ;;
		esac
	done
	printf '%s' "$out"
}

LINK="dnstt://$DOMAIN?pubkey=$PUBKEY"
[ -n "$SOCKS_USER" ] && LINK="$LINK&user=$(urlenc "$SOCKS_USER")&pass=$(urlenc "$SOCKS_PASS")"
LINK="$LINK#$(urlenc "Fast VPN $DOMAIN")"
echo "$LINK" >"$DIR/link.txt"
chmod 600 "$DIR/link.txt"

IP="$(curl -fsS4 --max-time 5 https://api.ipify.org 2>/dev/null || hostname -I | awk '{print $1}')"
NS_HOST="ns.${DOMAIN#*.}"

echo
say "done"
echo
echo "DNS records at your domain's DNS host:"
echo "  $NS_HOST   A    $IP"
echo "  $DOMAIN    NS   $NS_HOST"
echo
echo "Public key: $PUBKEY"
echo
echo "Import this link in Fast VPN (DNS tunnel > Paste server link):"
echo
echo "$LINK"
echo
if command -v qrencode >/dev/null 2>&1; then
	qrencode -t ANSIUTF8 "$LINK"
fi
echo "The link is saved in $DIR/link.txt. Check the records with:"
echo "  dig +short NS $DOMAIN"
echo "Logs: journalctl -u fastvpn-dnstt -f"
