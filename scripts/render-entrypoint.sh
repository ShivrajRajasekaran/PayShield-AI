#!/bin/sh
# Render container entrypoint: the simulated UPI provider (loopback only) and the PayShield app (public $PORT) in one
# container. If either process exits, stop the other and exit non-zero so the platform restarts the container: a half-alive
# pair (app without its provider) is never left serving traffic.
set -eu

PORT="${PORT:-10000}"
export PAYSHIELD_ASSETS_VERSION="$(cat assets.version)"
export SIM_BASE_URL="http://127.0.0.1:8090"
export SIM_WEBHOOK_URL="http://127.0.0.1:${PORT}/api/v1/webhooks/simupi"

# shellcheck disable=SC2086  # JAVA_FLAGS_COMMON / *_JAVA_OPTS are intentionally word-split
java $JAVA_FLAGS_COMMON ${SIM_JAVA_OPTS:--Xmx48m -XX:MaxMetaspaceSize=80m} -XX:SharedArchiveFile=simulator/simulator.jsa \
     -Dserver.address=127.0.0.1 -Dserver.port=8090 -Dspring.profiles.active=default \
     -jar simulator/simulator.jar &
SIM=$!
java $JAVA_FLAGS_COMMON ${APP_JAVA_OPTS:--Xmx200m -XX:MaxMetaspaceSize=160m} -XX:SharedArchiveFile=app/app.jsa \
     -jar app/app.jar &
APP=$!

stop() { kill -TERM "$APP" "$SIM" 2>/dev/null || true; wait "$APP" 2>/dev/null || true; wait "$SIM" 2>/dev/null || true; }
trap 'stop; exit 0' TERM INT

while kill -0 "$APP" 2>/dev/null && kill -0 "$SIM" 2>/dev/null; do sleep 2; done
echo "payshield: a process exited; stopping the container so the platform restarts it" >&2
stop
exit 1
