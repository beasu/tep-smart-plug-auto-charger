#!/system/bin/sh
MODDIR=${0%/*}
STATE_DIR=/data/adb/auto_charger
. "$MODDIR/ble.sh"
resolve_conf

set_cfg() {
  _k=$(printf '%s' "$1" | tr 'a-z' 'A-Z')
  _v=$2
  [ -n "$_v" ] || { echo "E missing value for $_k"; return 2; }
  case "$_k" in
    ENABLE|LOW_THRESHOLD|HIGH_THRESHOLD|AUTO_OFF|IGNORE_WHEN_PLUGGED|CHARGED_PLUGGED_THRESHOLD|BATTERY_SOURCE|CHECK_INTERVAL|MIN_ACTION_INTERVAL|MATCH_ANY_SOCKET|DEVICE_IDS|MAC_SUFFIXES|DIRECT_MAC|PRODUCT_TYPE|SWITCH_INDEX|BLE_TIMEOUT) ;;
    *)
      echo "E unknown key: $_k"
      echo "keys: ENABLE LOW_THRESHOLD HIGH_THRESHOLD AUTO_OFF IGNORE_WHEN_PLUGGED CHARGED_PLUGGED_THRESHOLD BATTERY_SOURCE CHECK_INTERVAL MIN_ACTION_INTERVAL MATCH_ANY_SOCKET DEVICE_IDS MAC_SUFFIXES DIRECT_MAC PRODUCT_TYPE SWITCH_INDEX BLE_TIMEOUT"
      return 2 ;;
  esac
  case "$_k" in
    LOW_THRESHOLD|HIGH_THRESHOLD|CHARGED_PLUGGED_THRESHOLD)
      case "$_v" in ''|*[!0-9]*) echo "E $_k must be 0-100"; return 2 ;; esac
      [ "$_v" -le 100 ] || { echo "E $_k must be 0-100"; return 2; } ;;
    CHECK_INTERVAL|MIN_ACTION_INTERVAL|BLE_TIMEOUT)
      case "$_v" in ''|*[!0-9]*) echo "E $_k must be a positive integer"; return 2 ;; esac
      [ "$_v" -gt 0 ] || { echo "E $_k must be a positive integer"; return 2; } ;;
    ENABLE|AUTO_OFF|IGNORE_WHEN_PLUGGED|MATCH_ANY_SOCKET)
      case "$_v" in true|false) ;; *) echo "E $_k must be true|false"; return 2 ;; esac ;;
    BATTERY_SOURCE)
      case "$_v" in auto|sysfs|dumpsys) ;; *) echo "E $_k must be auto|sysfs|dumpsys"; return 2 ;; esac ;;
  esac
  if grep -q "^$_k=" "$CONF" 2>/dev/null; then
    sed -i "s|^$_k=.*|$_k=$_v|" "$CONF"
  else
    printf '\n%s=%s\n' "$_k" "$_v" >> "$CONF"
  fi
  echo "OK $_k=$_v (effective immediately)"
}

print_battery() {
  _level=$(cat /sys/class/power_supply/battery/capacity 2>/dev/null)
  [ -n "$_level" ] || _level=$(dumpsys battery 2>/dev/null | sed -n 's/.*level: \([0-9]*\).*/\1/p' | head -n 1)
  _plugged=0
  for _f in /sys/class/power_supply/ac/online /sys/class/power_supply/usb/online /sys/class/power_supply/wireless/online; do
    [ "$(cat "$_f" 2>/dev/null)" = "1" ] && _plugged=1
  done
  echo "BATTERY level=$_level% plugged=$_plugged"
}

case "$1" in
  set)
    [ "$#" -ge 3 ] || { echo "usage: $0 set <KEY> <VALUE>"; exit 2; }
    set_cfg "$2" "$3"
    exit $?
    ;;
  setlow)
    [ "$#" -ge 2 ] || { echo "usage: $0 setlow <percent>"; exit 2; }
    set_cfg LOW_THRESHOLD "$2"
    exit $?
    ;;
  sethigh)
    [ "$#" -ge 2 ] || { echo "usage: $0 sethigh <percent>"; exit 2; }
    set_cfg HIGH_THRESHOLD "$2"
    exit $?
    ;;
  on|off|all_on|all_off|query)
    OUT=$(ble_exec "$1" 2>&1)
    RC=$?
    echo "$OUT"
    if [ "$RC" = "0" ]; then
      . "$CONF" 2>/dev/null
      case "$1" in
        on|all_on) echo on > "$STATE_DIR/switch.state" ;;
        off|all_off) echo off > "$STATE_DIR/switch.state" ;;
      esac
      if [ "$1" != "query" ]; then date +%s > "$STATE_DIR/last_action"; fi
    fi
    echo "exit=$RC"
    exit "$RC"
    ;;
  battery)
    print_battery
    exit 0
    ;;
  status|"")
    . "$CONF" 2>/dev/null
    echo "=== Auto Charger (BLE) ==="
    echo "config=$CONF"
    echo "enable=$ENABLE batterySource=${BATTERY_SOURCE:-auto}"
    echo "battery: on<=${LOW_THRESHOLD}% off>=${HIGH_THRESHOLD}% autoOff=$AUTO_OFF ignorePlugged=${IGNORE_WHEN_PLUGGED:-true}"
    echo "device: ids=${DEVICE_IDS:-} matchAny=${MATCH_ANY_SOCKET:-false} suffixes=${MAC_SUFFIXES:-$MAC_SUFFIX} type=${PRODUCT_TYPE:-4951} switch=$SWITCH_INDEX"
    echo "switch.state=$(cat "$STATE_DIR/switch.state" 2>/dev/null || echo unknown)"
    print_battery
    echo "--- recent log ---"
    tail -n 10 "$STATE_DIR/daemon.log" 2>/dev/null
    echo "--- usage ---"
    echo "action.sh on|off|all_on|all_off|query|battery|status|set <KEY> <VALUE>|setlow <N>|sethigh <N>"
    exit 0
    ;;
  *)
    echo "usage: $0 on|off|all_on|all_off|battery|status|set <KEY> <VALUE>|setlow <N>|sethigh <N>"
    exit 2
    ;;
esac
