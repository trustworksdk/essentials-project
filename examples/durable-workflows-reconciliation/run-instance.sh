#!/usr/bin/env bash
#
# Run one instance of the reconciliation example (E1), so several can share a database.
#
#   ./run-instance.sh 1        # http://localhost:8080/reconciliation, sessions named recon-1
#   ./run-instance.sh 2        # http://localhost:8081/reconciliation, sessions named recon-2
#
# The point of running more than one is the durable workflow engine: the instances share the work of every import
# through the durable queues and the activity leases. Start an import on one instance, stop that instance with
# Ctrl-C mid-import, and watch the other finish it. Each instance's page and admin console show the same imports.
#
# WHAT THIS SCRIPT SETS UP
#
# 1. PostgreSQL, through compose.yml (host port 5433, so it can run beside the trading demo's on 5432). The first
#    instance starts it; later ones find it running. It outlives every instance:
#    `docker compose -f examples/durable-workflows-reconciliation/compose.yml down` stops it, add `-v` to also delete
#    the data.
#
# 2. ONE activity token key for every instance. Activity tokens are signed, and an instance must verify a token
#    another instance issued, so all of them need the same key. Unless RECONCILIATION_ACTIVITY_TOKEN_KEY is set, the
#    script generates a random key once and keeps it in target/run-instance/activity-token.key (deleted by
#    `mvn clean`; a new key then only invalidates tokens of imports already in flight).
#
# 3. A distinct HTTP port (8079 + n), or the second instance dies on bind, and a distinct PostgreSQL
#    application_name (recon-n), so pg_stat_activity tells the instances apart. The engine's worker id is the JVM's
#    pid@host, which already differs between two processes on one laptop.
#
# 4. The demo admin user (reconciliation.demo-admin.enabled=true): one local user with every admin role, so the
#    Essentials admin console at /essentials/admin works without a login. For a laptop only. Set
#    RECONCILIATION_DEMO_ADMIN_ENABLED=false to run with the secure default (the console's API then answers 401).
#
# BUILD FIRST: the instance runs from ~/.m2, offline, like the trading demo. The durable-workflows modules are not
# released, so install them once (and again after changing them):
#
#   ./mvnw -o install -DskipTests -DskipDependencyCheck=true -pl examples/durable-workflows-reconciliation -am
#
# FULL JIT: `spring-boot:run` adds -XX:TieredStopAtLevel=1 (C1 only, for a faster start) unless
# optimizedLaunch=false; this script turns that off, so an instance under load runs on a fully optimizing JVM.
#
# STOPPING: Ctrl-C is graceful: Spring's shutdown hook stops the engine, the queues and the event log. Maven then
# prints "Failed to execute goal ... Process terminated"; that is the plugin reporting that its child exited on a
# signal, not the application failing. To see a crash instead, kill the application JVM with `kill -9`.
set -euo pipefail

N="${1:?usage: run-instance.sh <instance-number>}"
[[ "$N" =~ ^[1-9][0-9]?$ ]] || { echo "run-instance: the instance number must be 1-99, got '$N'" >&2; exit 2; }
PORT=$((8079 + N))

MODULE_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$MODULE_DIR/../.."

if ! compgen -G "${HOME}/.m2/repository/dk/trustworks/essentials/components/spring-boot-starter-durable-workflows/*/spring-boot-starter-durable-workflows-*.jar" >/dev/null; then
    echo "run-instance: the durable-workflows modules are not in ~/.m2. Install them once with:" >&2
    echo "  ./mvnw -o install -DskipTests -DskipDependencyCheck=true -pl examples/durable-workflows-reconciliation -am" >&2
    exit 1
fi

docker compose -f "$MODULE_DIR/compose.yml" up -d --wait >&2

if [[ -z "${RECONCILIATION_ACTIVITY_TOKEN_KEY:-}" ]]; then
    KEY_FILE="$MODULE_DIR/target/run-instance/activity-token.key"
    if [[ ! -s "$KEY_FILE" ]]; then
        mkdir -p "$(dirname "$KEY_FILE")"
        (umask 077 && head -c 32 /dev/urandom | base64 | tr -d '\n' > "$KEY_FILE")
        echo "run-instance: generated a development activity token key in $KEY_FILE" >&2
    fi
    RECONCILIATION_ACTIVITY_TOKEN_KEY="$(cat "$KEY_FILE")"
fi
export RECONCILIATION_ACTIVITY_TOKEN_KEY
export RECONCILIATION_DB_URL="${RECONCILIATION_DB_URL:-jdbc:postgresql://localhost:5433/reconciliation}"
export RECONCILIATION_DB_USER="${RECONCILIATION_DB_USER:-reconciliation}"
export RECONCILIATION_DB_PASSWORD="${RECONCILIATION_DB_PASSWORD:-reconciliation}"
export RECONCILIATION_HTTP_PORT="$PORT"
DEMO_ADMIN="${RECONCILIATION_DEMO_ADMIN_ENABLED:-true}"

echo "run-instance: recon-${N} at http://localhost:${PORT}/reconciliation, console at http://localhost:${PORT}/essentials/admin" >&2
[[ "$DEMO_ADMIN" == "true" ]] && echo "run-instance: the demo admin user is ON (every admin role, no login): laptop only" >&2

if [[ -z "${JAVA_HOME:-}" ]]; then
    for jdk in /usr/lib/jvm/temurin-25-jdk-arm64 /usr/lib/jvm/temurin-25-jdk-amd64; do
        [[ -d "$jdk" ]] && { export JAVA_HOME="$jdk"; break; }
    done
fi

exec ./mvnw -o -pl examples/durable-workflows-reconciliation -DskipDependencyCheck=true \
    -Dspring-boot.run.optimizedLaunch=false \
    -Dspring-boot.run.arguments="--spring.datasource.hikari.data-source-properties.ApplicationName=recon-${N} --reconciliation.demo-admin.enabled=${DEMO_ADMIN}" \
    spring-boot:run
