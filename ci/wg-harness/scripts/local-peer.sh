#!/usr/bin/env bash
# Sets up a throwaway WireGuard peer on this machine and writes a client
# config for it to $WORK/client.conf. Keys are generated here, live only in
# $WORK (a fresh temp directory) and are never printed.
#
# Uses kernel WireGuard if the module is there, otherwise wireguard-go.
# Needs root. Usage: WORK=$(mktemp -d) scripts/local-peer.sh
set -euo pipefail
: "${WORK:?set WORK to an empty temp directory}"
IFACE=${IFACE:-wgpeer0}
PORT=${PORT:-51820}
PEER_IP=10.77.0.1
CLIENT_IP=10.77.0.2
umask 077

wg genkey > "$WORK/peer.key"
wg pubkey < "$WORK/peer.key" > "$WORK/peer.pub"
wg genkey > "$WORK/client.key"
wg pubkey < "$WORK/client.key" > "$WORK/client.pub"
wg genpsk > "$WORK/psk"

ip link del "$IFACE" 2>/dev/null || true
if ip link add "$IFACE" type wireguard 2>/dev/null; then
  echo "peer: kernel WireGuard"
else
  echo "peer: wireguard-go (no kernel module)"
  WG_GO=${WG_GO:-wireguard-go}
  if ! command -v "$WG_GO" >/dev/null; then WG_GO=wireguard; fi
  "$WG_GO" "$IFACE"
fi
# wg reads key files itself. On Ubuntu runners it can't open files under
# /tmp (an AppArmor profile, as far as I can tell), so hand it copies in a
# root-only directory under /etc/wireguard and remove them right after.
KEYDIR=/etc/wireguard/tunnel-test.$$
mkdir -p "$KEYDIR"
cp "$WORK/peer.key" "$WORK/psk" "$KEYDIR/"
trap 'rm -rf "$KEYDIR"' EXIT
if ! wg set "$IFACE" listen-port "$PORT" private-key "$KEYDIR/peer.key" \
  peer "$(cat "$WORK/client.pub")" preshared-key "$KEYDIR/psk" allowed-ips "$CLIENT_IP/32"; then
  dmesg 2>/dev/null | grep -i apparmor | tail -5 || true
  exit 1
fi
ip addr add "$PEER_IP/24" dev "$IFACE"
ip link set "$IFACE" up mtu 1420

cat > "$WORK/client.conf" <<CONF
[Interface]
PrivateKey = $(cat "$WORK/client.key")
Address = $CLIENT_IP/32
DNS = $PEER_IP

[Peer]
PublicKey = $(cat "$WORK/peer.pub")
PresharedKey = $(cat "$WORK/psk")
AllowedIPs = 10.77.0.0/24
Endpoint = 127.0.0.1:$PORT
CONF
# Same peer, but everything goes through it. Used with NAT on the peer so a
# real site (ipinfo.io) can be reached through the tunnel.
sed 's#^AllowedIPs = .*#AllowedIPs = 0.0.0.0/0#' "$WORK/client.conf" > "$WORK/client-internet.conf"
echo "peer ready on $IFACE, $PEER_IP, udp $PORT"
