#!/usr/bin/env bash
# Linux portable package: mailnode.jar + a jlink-trimmed Java runtime,
# so users do not need Java installed. Output: dist/mailnode-linux-v1.1.tar.gz
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VERSION="1.1"
OUT="$ROOT/dist/mailnode-linux-v$VERSION.tar.gz"
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/jlink" ]; then
  JLINK="$JAVA_HOME/bin/jlink"
else
  JLINK="$(command -v jlink || true)"
fi
bash "$ROOT/scripts/build-desktop.sh" "$ROOT/dist/mailnode.jar"

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
PKG="$STAGE/mailnode-linux-v$VERSION"
mkdir -p "$PKG"
cp "$ROOT/dist/mailnode.jar" "$PKG/"
cp "$ROOT/README.md" "$PKG/" 2>/dev/null || true
cp "$ROOT/LICENSE" "$PKG/" 2>/dev/null || true

if [ -n "${JLINK:-}" ]; then
  "$JLINK" --add-modules java.base,java.desktop,jdk.crypto.ec \
    --strip-debug --no-header-files --no-man-pages --compress=2 \
    --output "$PKG/runtime"
  JAVA_BIN='"$DIR/runtime/bin/java"'
else
  echo "jlink not found; package will require a system Java 8+" >&2
  JAVA_BIN='java'
fi

cat > "$PKG/mailnode.sh" <<EOF
#!/usr/bin/env bash
# 邮聊 MailNode (Linux 便携版)：数据保存在本目录 data/ 下
DIR="\$(cd "\$(dirname "\$0")" && pwd)"
export MAILNODE_HOME="\$DIR/data"
mkdir -p "\$MAILNODE_HOME"
exec $JAVA_BIN -jar "\$DIR/mailnode.jar" "\$@"
EOF
chmod +x "$PKG/mailnode.sh"
mkdir -p "$ROOT/dist"
tar -czf "$OUT" -C "$STAGE" "mailnode-linux-v$VERSION"
ls -lh "$OUT"
echo "LINUX_PACKAGE_OK $OUT"
