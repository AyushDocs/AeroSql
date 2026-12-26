#!/usr/bin/env bash
# Build a sqlite3 CLI with SQLITE_ENABLE_DBPAGE_VTAB from the official
# amalgamation (version 3.45.1), so `sqlite3 <db> .recover` works on systems
# whose stock sqlite3 build lacks the dbpage virtual table.
#
# Usage: bench/build_sqlite3_recover.sh
#   Prints the resulting binary path on the last line of stdout.
#   Caches downloads/builds under ${SQLITE3_RECOVER_BUILD_DIR:-/tmp/aerosql-sqlite3-build};
#   re-running with an existing, version-verified binary is a no-op.
set -euo pipefail

VERSION="3450100"
VERSION_STRING="3.45.1"
ZIP_NAME="sqlite-amalgamation-${VERSION}.zip"
ZIP_URL="https://www.sqlite.org/2024/sqlite-amalgamation-${VERSION}.zip"
ZIP_SHA256="5592243caf28b2cdef41e6ab58d25d653dfc53deded8450eb66072c929f030c4"
CFLAGS=(-O2 -DSQLITE_ENABLE_DBPAGE_VTAB -DSQLITE_ENABLE_DBSTAT_VTAB -DSQLITE_THREADSAFE=0)

BUILD_DIR="${SQLITE3_RECOVER_BUILD_DIR:-${TMPDIR:-/tmp}/aerosql-sqlite3-build}"
BIN="$BUILD_DIR/sqlite3-dbpage"
SRC_DIR="$BUILD_DIR/sqlite-amalgamation-$VERSION"

mkdir -p "$BUILD_DIR"

# Reuse an existing verified binary.
if [[ -x "$BIN" ]]; then
  ver="$("$BIN" --version 2>/dev/null || true)"
  if [[ "$ver" == "$VERSION_STRING "* ]]; then
    echo "$BIN"
    exit 0
  fi
fi

ZIP="$BUILD_DIR/$ZIP_NAME"
if [[ ! -f "$ZIP" ]]; then
  echo "downloading $ZIP_URL" >&2
  curl -fsSL --max-time 300 -o "$ZIP.tmp" "$ZIP_URL"
  mv "$ZIP.tmp" "$ZIP"
fi

actual_sha="$(sha256sum "$ZIP" | awk '{print $1}')"
if [[ "$actual_sha" != "$ZIP_SHA256" ]]; then
  echo "error: $ZIP_NAME sha256 mismatch (got $actual_sha, want $ZIP_SHA256)" >&2
  exit 1
fi

if [[ ! -f "$SRC_DIR/sqlite3.c" ]]; then
  unzip -q -o "$ZIP" -d "$BUILD_DIR"
fi

echo "building sqlite3 $VERSION_STRING with ${CFLAGS[*]}" >&2
gcc "${CFLAGS[@]}" -o "$BIN.tmp" "$SRC_DIR/sqlite3.c" "$SRC_DIR/shell.c" -lm -ldl
mv "$BIN.tmp" "$BIN"
chmod +x "$BIN"

ver="$("$BIN" --version)"
if [[ "$ver" != "$VERSION_STRING "* ]]; then
  echo "error: built binary reports unexpected version: $ver" >&2
  exit 1
fi

# Smoke check: .recover requires the dbpage vtab; a missing vtab makes it fail.
smoke_db="$BUILD_DIR/.smoke.db"
rm -f "$smoke_db"
"$BIN" "$smoke_db" "CREATE TABLE t(x); INSERT INTO t VALUES (1);" >/dev/null
if ! "$BIN" "$smoke_db" ".recover" 2>/dev/null | grep -q "INSERT OR IGNORE INTO 't'"; then
  echo "error: built binary does not support .recover (dbpage vtab missing?)" >&2
  exit 1
fi
rm -f "$smoke_db"

echo "$BIN"
