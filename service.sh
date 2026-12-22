#!/system/bin/sh
MODDIR=${0%/*}
STATE_DIR=/data/adb/auto_charger
LOG=$STATE_DIR/daemon.log
PIDFILE=$STATE_DIR/service.pid
STATEFILE=$STATE_DIR/switch.state
LASTFILE=$STATE_DIR/last_action

mkdir -p "$STATE_DIR" 2>/dev/null
. "$MODDIR/ble.sh"
resolve_conf

log() {
  echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$LOG" 2>/dev/null
  _sz=$(wc -c < "$LOG" 2>/dev/null | tr -d ' ')
  if [ -n "$_sz" ] && [ "$_sz" -gt 200000 ]; then
    tail -n 100 "$LOG" > "$LOG.tmp" 2>/dev/null && mv -f "$LOG.tmp" "$LOG" 2>/dev/null
  fi
}

if [ -f "$PIDFILE" ]; then
  _old=$(cat "$PIDFILE" 2>/dev/null)
  if [ -n "$_old" ] && kill -0 "$_old" 2>/dev/null; then
    log "I daemon already running (pid=$_old), exit"
    exit 0
  fi
fi
echo $$ > "$PIDFILE"
log "I daemon started (pid=$$, module=$MODDIR)"
ble_ensure_apk >/dev/null 2>&1 || log "W companion APK not ready, will retry on next BLE action"

read_battery() {
  LEVEL=-1
  PLUGGED=0
  CHARGING=0

  if [ "${BATTERY_SOURCE:-auto}" != "dumpsys" ] && [ -r /sys/class/power_supply/battery/capacity ]; then
    read -r LEVEL < /sys/class/power_supply/battery/capacity 2>/dev/null
  fi
  case "$LEVEL" in ''|*[!0-9]*) LEVEL=-1 ;; esac
  if [ "$LEVEL" = "-1" ] || [ "${BATTERY_SOURCE:-auto}" = "dumpsys" ]; then
    LEVEL=$(dumpsys battery 2>/dev/null | sed -n 's/.*level: \([0-9]*\).*/\1/p' | head -n 1)
    case "$LEVEL" in ''|*[!0-9]*) LEVEL=-1 ;; esac
  fi

  for _f in /sys/class/power_supply/ac/online /sys/class/power_supply/usb/online /sys/class/power_supply/wireless/online; do
    [ -r "$_f" ] || continue
    [ "$(cat "$_f" 2>/dev/null)" = "1" ] && PLUGGED=1
  done
  _p=$(dumpsys battery 2>/dev/null | sed -n 's/.*plugged: \([0-9]*\).*/\1/p' | head -n 1)
  if [ -n "$_p" ] && [ "$_p" != "0" ]; then PLUGGED=1; fi

  _s=$(dumpsys battery 2>/dev/null | sed -n 's/.*status: \([0-9]*\).*/\1/p' | head -n 1)
  if [ "$_s" = "2" ] || [ "$_s" = "5" ] || [ "$PLUGGED" = "1" ]; then CHARGING=1; fi
}

while true; do
  resolve_conf
  . "$CONF" 2>/dev/null

  if [ "${ENABLE:-true}" != "true" ]; then
    sleep "${CHECK_INTERVAL:-60}"
    continue
  fi

  read_battery
  STATE=$(cat "$STATEFILE" 2>/dev/null || echo unknown)
  NOW=$(date +%s)
  LAST=$(cat "$LASTFILE" 2>/dev/null || echo 0)
  case "$LAST" in ''|*[!0-9]*) LAST=0 ;; esac
  ELAPSED=$((NOW - LAST))

  ACTION=""
  if [ "$LEVEL" -ge 0 ] && [ "$LEVEL" -le "${LOW_THRESHOLD:-20}" ] && [ "$STATE" != "on" ]; then
    if [ "${IGNORE_WHEN_PLUGGED:-true}" != "true" ] || [ "$PLUGGED" = "0" ]; then
      ACTION=on
    fi
  fi
  if [ -z "$ACTION" ] && [ "${AUTO_OFF:-true}" = "true" ] && [ "$STATE" = "on" ]; then
    if [ "$LEVEL" -ge "${HIGH_THRESHOLD:-90}" ]; then
      ACTION=off
    elif [ "$PLUGGED" = "1" ] && [ "$LEVEL" -ge "${CHARGED_PLUGGED_THRESHOLD:-95}" ]; then
      ACTION=off
    fi
  fi

  if [ -n "$ACTION" ]; then
    if [ "$ELAPSED" -ge "${MIN_ACTION_INTERVAL:-300}" ]; then
      log "I battery=${LEVEL}% plugged=$PLUGGED state=$STATE -> BLE $ACTION"
      OUT=$(ble_exec "$ACTION" 2>&1)
      RC=$?
      log "I ble exit=$RC out=$OUT"
      if [ "$RC" = "0" ]; then
        echo "$ACTION" > "$STATEFILE"
        date +%s > "$LASTFILE"
        log "I switch state -> $ACTION"
      else
        log "W action $ACTION failed, retry next cycle"
      fi
    else
      log "D action $ACTION deferred (elapsed=${ELAPSED}s < ${MIN_ACTION_INTERVAL:-300}s)"
    fi
  else
    log "D battery=${LEVEL}% plugged=$PLUGGED state=$STATE no action"
  fi

  sleep "${CHECK_INTERVAL:-60}"
done
