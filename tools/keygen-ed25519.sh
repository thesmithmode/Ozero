#!/usr/bin/env bash
set -euo pipefail
umask 077
OUT="${1:-./out-keys}"
mkdir -p "$OUT"
PRIV="$OUT/private.pem"
PUB="$OUT/public.pem"

if [[ -f "$PRIV" ]]; then
  echo "[ERROR] $PRIV already exists — remove it before regenerating" >&2
  exit 1
fi

openssl genpkey -algorithm ed25519 -out "$PRIV"
openssl pkey -in "$PRIV" -pubout -out "$PUB"
chmod 600 "$PRIV"

echo "[OK] private: $PRIV (chmod 600 — keep offline)"
echo "[OK] public:  $PUB"
echo
echo "Use the private key to sign a bootstrap snapshot:"
echo "  python3 tools/harvest_snapshot.py --sign-key $PRIV"
echo "Copy the public key into the app's bundled bootstrap trust asset:"
echo "  cp $PUB app/src/main/assets/bootstrap-pubkey.pem"
echo "Commit only the public key. Verify with:"
echo "  git status   # private.pem must NOT appear"
