#!/system/bin/sh
STATE_DIR=/data/adb/auto_charger
PIDFILE=$STATE_DIR/service.pid
if [ -f "$PIDFILE" ]; then
  _pid=$(cat "$PIDFILE" 2>/dev/null)
  [ -n "$_pid" ] && kill "$_pid" 2>/dev/null
  rm -f "$PIDFILE"
fi
echo "auto_charger: daemon stopped; config kept at /data/adb/auto_charger.conf"
exit 0
