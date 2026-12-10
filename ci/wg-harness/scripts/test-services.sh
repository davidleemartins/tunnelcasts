#!/usr/bin/env bash
# Starts what the tunnel tests talk to, on the peer's side of the tunnel:
# a DNS server (dnsmasq) that knows files.tunnel.test and forwards other
# names, and a web server with a 50 MiB file over HTTP and HTTPS. The HTTPS
# certificate comes from a throwaway CA made here; the harness trusts that CA
# through the JVM's trust store setting, the same check the phone does.
# Usage: WORK=... scripts/test-services.sh   (needs root for port 53)
set -euo pipefail
: "${WORK:?}"
HERE=$(cd "$(dirname "$0")" && pwd)
PEER_IP=10.77.0.1
mkdir -p "$WORK/www"
cd "$WORK"

openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=Tunnel test CA" \
  -keyout ca.key -out ca.pem -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign" 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj "/CN=files.tunnel.test" -keyout server.key -out server.csr 2>/dev/null
printf "subjectAltName=DNS:files.tunnel.test\nextendedKeyUsage=serverAuth\n" > ext.cnf
openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 2 -out server.pem -extfile ext.cnf 2>/dev/null
rm -f truststore.p12
keytool -importcert -noprompt -storetype PKCS12 -keystore truststore.p12 -storepass testtrust -alias tunnel-test-ca -file ca.pem >/dev/null

head -c $((50 * 1024 * 1024)) /dev/urandom > www/blob.bin
printf "small file for the overlap test\n" > www/small.txt
sha256sum www/blob.bin | cut -d' ' -f1 > blob.sha256

dnsmasq --interface=wgpeer0 --bind-interfaces --listen-address=$PEER_IP --no-hosts \
  --address=/files.tunnel.test/$PEER_IP --pid-file="$WORK/dnsmasq.pid" --log-facility="$WORK/dnsmasq.log"
nohup python3 "$HERE/serve.py" "$WORK/www" $PEER_IP "$WORK/server.pem" "$WORK/server.key" > "$WORK/serve.log" 2>&1 &
echo $! > "$WORK/serve.pid"
for i in $(seq 50); do
  if grep -q serving "$WORK/serve.log" 2>/dev/null; then break; fi
  sleep 0.2
done
echo "test services up"
