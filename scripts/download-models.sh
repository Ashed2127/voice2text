#!/usr/bin/env bash
# Downloads ONLY the model files this app needs (English-family ASR, Amharic ASR,
# Silero VAD, tinylid language ID) at the pinned TinyASR commit, verifies their
# SHA-256 checksums, and decompresses them into app/src/main/assets/models/.
#
# Usage: scripts/download-models.sh
# Env:   MODELS_DIR (default: <repo>/models), SKIP_VERIFY=1 to skip checksum check.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
UPSTREAM_REPOSITORY="https://github.com/dkaraush/tinyasr"
TINYASR_COMMIT="c2e03f26442ab2e4b9e14c3919a85eede2f86d84"
MODELS_DIR="${MODELS_DIR:-$ROOT/models}"
ASSETS_DIR="$ROOT/app/src/main/assets/models"
SUMS_FILE="$MODELS_DIR/SHA256SUMS"

MODELS=(en-es-it-pt.tzf.gz am.tzf.gz silero_vad.onnx.gz tinylid.bin.gz)

need() { command -v "$1" >/dev/null 2>&1 || { echo "error: '$1' is required" >&2; exit 1; }; }
need curl; need sha256sum; need gzip

mkdir -p "$MODELS_DIR" "$ASSETS_DIR"
cd "$MODELS_DIR"

# Fetch via raw.githubusercontent at the pinned commit. If raw is unavailable
# (e.g. file too large), fall back to a sparse git checkout.
fetch() {
    local name="$1"
    local url="https://raw.githubusercontent.com/dkaraush/tinyasr/${TINYASR_COMMIT}/models/${name}"
    if [ -f "$name" ]; then
        echo "== $name already present"
        return 0
    fi
    echo "== downloading $name"
    if ! curl -fL --retry 3 --connect-timeout 30 -o "$name" "$url"; then
        echo "raw download failed; falling back to sparse git checkout" >&2
        fetch_via_git "$name"
    fi
}

fetch_via_git() {
    local name="$1"
    local tmp
    tmp="$(mktemp -d)"
    git clone --quiet --filter=blob:none --no-checkout "$UPSTREAM_REPOSITORY" "$tmp/repo"
    git -C "$tmp/repo" sparse-checkout init --cone
    git -C "$tmp/repo" sparse-checkout set models
    git -C "$tmp/repo" checkout --quiet "$TINYASR_COMMIT"
    cp "$tmp/repo/models/$name" "$name"
    rm -rf "$tmp"
}

# SHA256SUMS lives next to the downloads but is not itself a download.
if [ ! -f "$SUMS_FILE" ]; then
    # bootstrap: compute sums from the already-present reference clone if available
    REF="$ROOT/upstream-tinyasr/models"
    if [ -d "$REF" ]; then
        (cd "$REF" && sha256sum "${MODELS[@]}") > "$SUMS_FILE"
        echo "generated $SUMS_FILE from reference clone"
    else
        echo "error: $SUMS_FILE missing and no reference clone to derive it from" >&2
        exit 1
    fi
fi

for m in "${MODELS[@]}"; do fetch "$m"; done

if [ "${SKIP_VERIFY:-0}" != "1" ]; then
    echo "== verifying checksums"
    (cd "$MODELS_DIR" && sha256sum -c <(grep -F -f <(printf '%s\n' "${MODELS[@]}") "$SUMS_FILE") )
fi

echo "== decompressing into $ASSETS_DIR"
for m in "${MODELS[@]}"; do
    out="$ASSETS_DIR/${m%.gz}"
    if [ ! -f "$out" ]; then
        gzip -dc "$m" > "$out"
    else
        echo "   $out exists, skipping"
    fi
done

echo "== done"
ls -lh "$ASSETS_DIR"
