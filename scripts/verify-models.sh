#!/usr/bin/env bash
# Verifies that the pinned model downloads exist and match models/SHA256SUMS.
# Usage: scripts/verify-models.sh [models_dir]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODELS_DIR="${1:-${MODELS_DIR:-$ROOT/models}}"
SUMS_FILE="$MODELS_DIR/SHA256SUMS"

need() { command -v "$1" >/dev/null 2>&1 || { echo "error: '$1' is required" >&2; exit 1; }; }
need sha256sum

if [ ! -f "$SUMS_FILE" ]; then
    echo "error: $SUMS_FILE not found" >&2
    exit 1
fi

cd "$MODELS_DIR"
missing=0
while read -r sum file; do
    case "$sum" in ''|\#*) continue ;; esac
    if [ ! -f "$file" ]; then
        echo "MISSING: $file"
        missing=1
        continue
    fi
    actual="$(sha256sum "$file" | awk '{print $1}')"
    if [ "$actual" != "$sum" ]; then
        echo "CHECKSUM MISMATCH: $file"
        echo "  expected $sum"
        echo "  actual   $actual"
        missing=1
    else
        echo "OK: $file"
    fi
done < "$SUMS_FILE"

[ "$missing" -eq 0 ] || { echo "model verification failed" >&2; exit 1; }
echo "all model checksums verified"
