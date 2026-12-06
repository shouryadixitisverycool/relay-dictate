#!/usr/bin/env bash
# Pair Relay Dictate (Android) with the T3 Code server on this computer.
#
# Issues a bearer token limited to the orchestration:operate scope (the scope T3 Code's
# /api/voice endpoints check) and prints a relaydictate://add link as a QR code.
# Scan it with the phone's camera and tap the link; Relay Dictate asks before adding it.
#
# Usage: ./pair-t3.sh [--name NAME] [--url http://HOST:PORT] [--ttl 365d] [--tailscale|--lan]
set -euo pipefail

name="$(hostname -s)"
url=""
ttl="365d"
prefer="tailscale"
port="${T3_PORT:-3773}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --name) name="$2"; shift 2 ;;
    --url) url="$2"; shift 2 ;;
    --ttl) ttl="$2"; shift 2 ;;
    --tailscale) prefer="tailscale"; shift ;;
    --lan) prefer="lan"; shift ;;
    -h|--help) sed -n 2,9p "$0"; exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
done

t3="$(command -v t3 || echo "$HOME/.t3/bin/t3")"
[[ -x "$t3" ]] || { echo "Could not find the t3 CLI. Is T3 Code installed here?" >&2; exit 1; }

if [[ -z "$url" ]]; then
  ts_ip="$(tailscale ip -4 2>/dev/null | head -1 || true)"
  lan_ip="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<NF;i++) if($i=="src"){print $(i+1); exit}}' || true)"
  if [[ "$prefer" == "tailscale" && -n "$ts_ip" ]]; then ip="$ts_ip"; else ip="${lan_ip:-$ts_ip}"; fi
  [[ -n "$ip" ]] || { echo "Could not work out this machine's IP; pass --url." >&2; exit 1; }
  url="http://$ip:$port"
fi

# The phone can only reach the server if it listens beyond loopback.
if command -v ss >/dev/null && ss -ltn "sport = :$port" 2>/dev/null | grep -q "127.0.0.1:$port"; then
  echo "Warning: T3 Code is listening only on 127.0.0.1:$port. Start it with --lan (or enable" >&2
  echo "network access in T3 Code) so your phone can reach it." >&2
fi

token="$("$t3" auth session issue --scope orchestration:operate --ttl "$ttl" \
  --label "Relay Dictate ($name)" --token-only 2>/dev/null | grep -v '^[[:space:]]*$' | tail -1)"
[[ -n "$token" ]] || { echo "t3 did not return a token. Is the T3 Code server running?" >&2; exit 1; }

enc() { python3 -c 'import sys,urllib.parse;print(urllib.parse.quote(sys.argv[1],safe=""))' "$1"; }
link="relaydictate://add?name=$(enc "$name")&url=$(enc "$url")&token=$(enc "$token")"

echo "Server: $name at $url (token valid for $ttl)"
echo
if command -v qrencode >/dev/null; then
  qrencode -t ansiutf8 "$link"
elif command -v uvx >/dev/null; then
  uvx --quiet --from qrcode qr "$link"
else
  echo "Install qrencode (or uv) to get a QR code. Otherwise open this link on the phone:"
fi
echo
echo "$link"
echo
echo "Revoke later with: t3 auth session list   then   t3 auth session revoke <id>"
