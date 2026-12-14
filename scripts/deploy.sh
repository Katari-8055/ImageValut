#!/usr/bin/env bash
# Deploys the ImageVault Worker and writes ONLY its URL to android/local.properties.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="$ROOT/.env"
KV_TITLE="imagevault-kv"

if [ ! -f "$ENV_FILE" ]; then
  echo "ERROR: $ENV_FILE not found. Copy .env.example to .env and fill it in." >&2
  exit 1
fi

# --- read .env without executing it -----------------------------------------
pattern='^[[:space:]]*([A-Z0-9_]+)=(.*)$'
while IFS= read -r line || [ -n "$line" ]; do
  line="${line%$'\r'}"
  [[ "$line" =~ ^[[:space:]]*# ]] && continue
  [[ "$line" =~ $pattern ]] || continue
  key="${BASH_REMATCH[1]}"
  val="${BASH_REMATCH[2]}"
  val="${val#\"}"; val="${val%\"}"
  val="${val#\'}"; val="${val%\'}"
  export "$key=$val"
done < "$ENV_FILE"

missing=0
for name in B2_KEY_ID B2_APPLICATION_KEY B2_BUCKET_NAME B2_ENDPOINT B2_REGION CLOUDFLARE_API_TOKEN CLOUDFLARE_ACCOUNT_ID; do
  if [ -z "${!name:-}" ]; then
    echo "ERROR: $name is empty in .env" >&2
    missing=1
  fi
done
[ "$missing" -eq 0 ] || exit 1
export CLOUDFLARE_API_TOKEN CLOUDFLARE_ACCOUNT_ID

command -v node >/dev/null || { echo "ERROR: node is required" >&2; exit 1; }
command -v npm >/dev/null || { echo "ERROR: npm is required" >&2; exit 1; }

cd "$ROOT/worker"
echo "==> Installing Worker dependencies"
npm install --no-audit --no-fund

# --- KV namespace (create if missing) ---------------------------------------
echo "==> Looking for KV namespace '$KV_TITLE'"
KV_ID="$(npx wrangler kv namespace list 2>/dev/null | node -e '
let s = "";
process.stdin.on("data", d => s += d).on("end", () => {
  const i = s.indexOf("[");
  const list = i >= 0 ? JSON.parse(s.slice(i)) : [];
  const t = process.argv[1];
  const m = list.find(x => x.title === t || x.title.endsWith("-" + t));
  process.stdout.write(m ? m.id : "");
});' "$KV_TITLE" || true)"

if [ -z "$KV_ID" ]; then
  echo "==> Creating KV namespace '$KV_TITLE'"
  CREATE_OUT="$(npx wrangler kv namespace create "$KV_TITLE" 2>&1)"
  KV_ID="$(printf '%s\n' "$CREATE_OUT" | grep -oE '[0-9a-f]{32}' | head -1 || true)"
  if [ -z "$KV_ID" ]; then
    echo "ERROR: could not create or parse KV namespace id. Output was:" >&2
    echo "$CREATE_OUT" >&2
    exit 1
  fi
fi
echo "    KV namespace id: $KV_ID"

# Home-screen pictures: image/ (git-ignored) -> worker/public/ui, served by the Worker as static assets
rm -rf public
node "$ROOT/scripts/prepare-ui.mjs" "$ROOT/image" "$ROOT/worker/public/ui"

# git-ignored copy of wrangler.toml carrying the real namespace id
sed "s/REPLACED_BY_DEPLOY_SH/$KV_ID/" wrangler.toml > wrangler.deploy.toml

# --- deploy the Worker -------------------------------------------------------
echo "==> Deploying Worker"
LOG="$(mktemp)"
npx wrangler deploy -c wrangler.deploy.toml 2>&1 | tee "$LOG"
WORKER_URL="$(grep -oE 'https://[A-Za-z0-9._-]+\.workers\.dev' "$LOG" | head -1 || true)"
rm -f "$LOG"
if [ -z "$WORKER_URL" ]; then
  echo "ERROR: could not find the Worker URL in the deploy output." >&2
  exit 1
fi

# --- push B2 values as Worker secrets ---------------------------------------
echo "==> Uploading B2 secrets to the Worker"
for name in B2_KEY_ID B2_APPLICATION_KEY B2_BUCKET_NAME B2_ENDPOINT B2_REGION; do
  printf '%s' "${!name}" | npx wrangler secret put "$name" -c wrangler.deploy.toml >/dev/null
  echo "    set $name"
done

# --- write ONLY the Worker URL into android/local.properties -----------------
LP="$ROOT/android/local.properties"
mkdir -p "$ROOT/android"
touch "$LP"
TMP="$(mktemp)"
grep -v '^WORKER_URL=' "$LP" > "$TMP" || true
printf 'WORKER_URL=%s\n' "$WORKER_URL" >> "$TMP"
mv "$TMP" "$LP"
echo "==> Wrote WORKER_URL=$WORKER_URL to android/local.properties"

# --- smoke test: unauthenticated calls must be rejected ----------------------
CODE="$(curl -s -o /dev/null -w '%{http_code}' "$WORKER_URL/status" || true)"
if [ "$CODE" = "401" ]; then
  echo "==> Smoke test OK (unauthenticated /status -> 401)"
else
  echo "WARNING: unauthenticated /status returned HTTP $CODE (expected 401)" >&2
fi

cat <<EOF

=============================================================================
Manual Backblaze B2 steps (do these once, in the B2 web console)
=============================================================================
1. Bucket: the bucket "$B2_BUCKET_NAME" must be PRIVATE (Files in Bucket: Private).
2. Application key: create an Application Key restricted to ONLY this bucket
   with capabilities: listFiles, readFiles, writeFiles, deleteFiles.
   (Do not use the master key.) Put its keyID / applicationKey in .env and
   re-run this script if you change them.
3. Lifecycle rule: Bucket Settings -> Lifecycle Settings ->
   "Keep only the last version of the file". Without this, deleted/overwritten
   files stay behind as hidden versions and keep costing storage.
4. For GitHub Actions builds, add a repository secret named WORKER_URL with:
   $WORKER_URL
=============================================================================
EOF
