#!/usr/bin/env bash
# Core end-to-end tests against fake IMAP/SMTP servers.
#
# MAILNODE_TEST_MODE=pipe (default): fake servers run in-memory over piped
#   streams; the production SMTP/IMAP protocol code is exercised unchanged,
#   and the node HTTP server is tested over real TCP via a python client.
#   Works in sandboxes that block outbound TCP from the JVM.
# MAILNODE_TEST_MODE=tcp: fake servers are real TCP sockets
#   (tests/fake_mail_servers.py) and the JVM connects to them directly.
#   Used in CI.
# Each mode runs twice: IMAP HEADER search, and the fallback search path.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${MAILNODE_TEST_MODE:-pipe}"
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"; JAVA="$JAVA_HOME/bin/java"
else
  JAVAC="$(command -v javac)"; JAVA="$(command -v java)"
fi
WORK="$(mktemp -d)"
SERVER_PID=""
trap 'rm -rf "$WORK"; [ -n "$SERVER_PID" ] && kill $SERVER_PID 2>/dev/null || true' EXIT

mkdir -p "$WORK/classes"
find "$ROOT/core" -name '*.java' > "$WORK/sources.txt"
echo "$ROOT/tests/java/TestHarness.java" >> "$WORK/sources.txt"
echo "$ROOT/tests/java/FakeMailServers.java" >> "$WORK/sources.txt"
echo "$ROOT/tests/java/FakeMqttBroker.java" >> "$WORK/sources.txt"
"$JAVAC" -encoding UTF-8 -d "$WORK/classes" @"$WORK/sources.txt"

run_case() {
  local name="$1" smtp_port="$2" imap_port="$3" search_mode="${4:-}"
  echo "=== $MODE / $name ==="
  if [ "$MODE" = "tcp" ]; then
    rm -f "$WORK/ready"
    python3 "$ROOT/tests/fake_mail_servers.py" "$smtp_port" "$imap_port" "$WORK/ready" $search_mode &
    SERVER_PID=$!
    for i in $(seq 1 50); do [ -f "$WORK/ready" ] && break; sleep 0.1; done
    "$JAVA" -Dmailnode.httpClient="$ROOT/tests/http_client.py" \
      -cp "$WORK/classes" TestHarness "$smtp_port" "$imap_port" "$WORK/data-$name" tcp $search_mode
    kill $SERVER_PID 2>/dev/null || true
    wait $SERVER_PID 2>/dev/null || true
    SERVER_PID=""
  else
    "$JAVA" -Dmailnode.httpClient="$ROOT/tests/http_client.py" \
      -cp "$WORK/classes" TestHarness "$smtp_port" "$imap_port" "$WORK/data-$name" pipe $search_mode
  fi
}

run_case header-search 12525 12143
run_case fallback-search 12526 12144 no-header-search

echo "=== self-hosted relay (real TCP, python MQTT client) ==="
mkdir -p "$WORK/relay-classes"
"$JAVAC" -encoding UTF-8 -d "$WORK/relay-classes" "$ROOT/relay/MailNodeRelay.java"
"$JAVA" -cp "$WORK/relay-classes" MailNodeRelay 11883 > "$WORK/relay.log" 2>&1 &
RELAY_PID=$!
sleep 1
python3 "$ROOT/tests/relay_test.py" 11883
kill $RELAY_PID 2>/dev/null || true
echo "ALL TESTS PASSED ($MODE)"
