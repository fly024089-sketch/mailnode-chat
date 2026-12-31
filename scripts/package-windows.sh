#!/usr/bin/env bash
# Windows portable package: mailnode.jar + launchers, plus a bundled
# Windows JRE when one is provided:
#   scripts/package-windows.sh /path/to/temurin-jre-windows-x64
# (the directory containing bin/javaw.exe). Without it, the package
# requires Java 8+ installed on Windows.
# Output: dist/mailnode-windows-v1.1.zip
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VERSION="1.1"
OUT="$ROOT/dist/mailnode-windows-v$VERSION.zip"
JRE_DIR="${1:-${WINDOWS_JRE_DIR:-}}"
bash "$ROOT/scripts/build-desktop.sh" "$ROOT/dist/mailnode.jar"

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
PKG="$STAGE/mailnode-windows-v$VERSION"
mkdir -p "$PKG"
cp "$ROOT/dist/mailnode.jar" "$PKG/"
cp "$ROOT/README.md" "$PKG/" 2>/dev/null || true
cp "$ROOT/LICENSE" "$PKG/" 2>/dev/null || true

if [ -n "$JRE_DIR" ] && [ -f "$JRE_DIR/bin/javaw.exe" ]; then
  mkdir -p "$PKG/runtime"
  cp -r "$JRE_DIR"/. "$PKG/runtime/"
  echo "bundled Windows JRE from $JRE_DIR"
  JAVA_CMD='runtime\bin\javaw.exe'
else
  echo "no Windows JRE provided; package will require Java 8+ on Windows" >&2
  JAVA_CMD='javaw'
fi

# Launchers (CRLF for Windows). Data lives in data\ beside the app (portable).
printf '@echo off\r\nchcp 65001 >nul\r\ncd /d "%%~dp0"\r\nset MAILNODE_HOME=%%~dp0data\r\nif not exist "%%MAILNODE_HOME%%" mkdir "%%MAILNODE_HOME%%"\r\nstart "" "%s" -jar mailnode.jar %%*\r\n' \
  "$JAVA_CMD" > "$PKG/MailNode.bat"
printf 'Set shell = CreateObject("WScript.Shell")\r\nshell.CurrentDirectory = CreateObject("Scripting.FileSystemObject").GetParentFolderName(WScript.ScriptFullName)\r\nshell.Run "MailNode.bat", 0, False\r\n' \
  > "$PKG/MailNode.vbs"
printf '邮聊 MailNode Windows 便携版\r\n双击 MailNode.bat 启动（或 MailNode.vbs 无黑窗启动）。\r\n数据保存在本目录 data 文件夹。\r\n' \
  > "$PKG/使用说明.txt"

mkdir -p "$ROOT/dist"
(cd "$STAGE" && zip -q -r "$OUT" "mailnode-windows-v$VERSION")
ls -lh "$OUT"
echo "WINDOWS_PACKAGE_OK $OUT"
