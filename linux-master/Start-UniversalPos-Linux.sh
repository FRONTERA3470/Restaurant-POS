#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
chmod +x "$SCRIPT_DIR/UniversalPos-Master-linux" 2>/dev/null || true
PORT="${PORT:-8080}"
DATA_DIR="${DATA_DIR:-$HOME/.universalpos}"
echo "Starting Universal Restaurant POS Linux Master Server on port $PORT (data: $DATA_DIR)..."
exec "$SCRIPT_DIR/UniversalPos-Master-linux" --port "$PORT" --data "$DATA_DIR" "$@"
