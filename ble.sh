#!/system/bin/sh
# Shared BLE executor; sourced by service.sh and action.sh.
# Uses the bundled companion APK so BluetoothAdapter works on Android 12+.
# Expects MODDIR (module path) to be set by caller.

PKG=com.autocharger.ble
APP_FILES=/data/user/0/$PKG/files
APP_CONF=$APP_FILES/settings.conf
RESULT_FILE=$APP_FILES/ble_result
DEBUG_FILE=$APP_FILES/debug.log

# UI settings take priority; fall back to /data/adb/auto_charger.conf for legacy installs.
resolve_conf() {
  if [ -f "$APP_CONF" ]; then
    CONF=$APP_CONF
  else
    CONF=/data/adb/auto_charger.conf
    if [ ! -f "$CONF" ] && [ -f "$MODDIR/config.template" ]; then
      cp "$MODDIR/config.template" "$CONF" 2>/dev/null
    fi
  fi
}

[ -n "${MODDIR:-}" ] && resolve_conf

ble_ensure_apk() {
  [ -f "$MODDIR/auto_charger.apk" ] || { echo "[AutoCharger] E auto_charger.apk missing"; return 91; }
  _need=1
  _installed=$(pm path "$PKG" 2>/dev/null | sed -n 's/^package://p' | head -n 1)
  if [ -n "$_installed" ] && [ -f "$_installed" ]; then
    _a=$(md5sum "$_installed" 2>/dev/null | cut -d' ' -f1)
    _b=$(md5sum "$MODDIR/auto_charger.apk" 2>/dev/null | cut -d' ' -f1)
    if [ -n "$_a" ] && [ -n "$_b" ] && [ "$_a" = "$_b" ]; then _need=0; fi
  fi
  if [ "$_need" = "1" ]; then
    cp "$MODDIR/auto_charger.apk" /data/local/tmp/auto_charger.apk 2>/dev/null
    chmod 644 /data/local/tmp/auto_charger.apk 2>/dev/null
    pm install -r /data/local/tmp/auto_charger.apk >/dev/null 2>&1 || {
      echo "[AutoCharger] E pm install failed"
      return 91
    }
    rm -f /data/local/tmp/auto_charger.apk 2>/dev/null
  fi
  # ColorOS / OEM battery optimizers may disable the app OR just the BleService
  # component after each run, so re-enable both before every BLE action.
  pm enable "$PKG" >/dev/null 2>&1
  pm enable "$PKG/.BleService" >/dev/null 2>&1
  pm grant "$PKG" android.permission.BLUETOOTH_SCAN 2>/dev/null
  pm grant "$PKG" android.permission.BLUETOOTH_CONNECT 2>/dev/null
  pm grant "$PKG" android.permission.ACCESS_FINE_LOCATION 2>/dev/null
  return 0
}

ble_exec() {
  _ble_action=$1
  resolve_conf
  . "$CONF" || { echo "[AutoCharger] E cannot read config: $CONF"; return 90; }
  ble_ensure_apk || return $?

  case "$_ble_action" in
    on|off|all_on|all_off|query) ;;
    *) echo "[AutoCharger] E unknown action: $_ble_action"; return 2 ;;
  esac

  _ids=$(printf '%s' "${DEVICE_IDS:-}" | tr ',' ' ' | tr ';' ' ')
  if [ -n "$_ids" ]; then
    _match="NONE"
  elif [ "${MATCH_ANY_SOCKET:-false}" = "true" ]; then
    _match="ANY"
  else
    _match=$(printf '%s' "${MAC_SUFFIXES:-${MAC_SUFFIX:-}}" | tr ',' ' ' | tr ';' ' ' | tr 'a-z' 'A-Z')
    if [ -z "$_match" ]; then
      echo "[AutoCharger] E DEVICE_IDS and MAC_SUFFIXES empty (enable auto-discovery in the app)"
      return 2
    fi
  fi

  if ! dumpsys bluetooth_manager 2>/dev/null | grep -q 'enabled: true'; then
    svc bluetooth enable >/dev/null 2>&1
    sleep 3
  fi

  rm -f "$RESULT_FILE" "$DEBUG_FILE" 2>/dev/null
  # ColorOS HANS may freeze the companion process or reject a background
  # service start after a previous run. Cold-start it cleanly every time.
  am force-stop "$PKG" >/dev/null 2>&1
  pm enable "$PKG" >/dev/null 2>&1
  pm enable "$PKG/.BleService" >/dev/null 2>&1
  _am_out=$(am start-foreground-service -n "$PKG/.BleService" \
    --es action "$_ble_action" --es match "$_match" --es deviceIds "$_ids" \
    --ei switch "${SWITCH_INDEX:-0}" --es productType "${PRODUCT_TYPE:-4951}" \
    --es directMac "${DIRECT_MAC:-}" 2>&1)
  _am_rc=$?
  if [ "$_am_rc" != "0" ]; then
    # ColorOS can re-disable the component between pm enable and am start.
    pm enable "$PKG" >/dev/null 2>&1
    pm enable "$PKG/.BleService" >/dev/null 2>&1
    sleep 1
    _am_out=$(am start-service -n "$PKG/.BleService" \
      --es action "$_ble_action" --es match "$_match" --es deviceIds "$_ids" \
      --ei switch "${SWITCH_INDEX:-0}" --es productType "${PRODUCT_TYPE:-4951}" \
    --es directMac "${DIRECT_MAC:-}" 2>&1)
    _am_rc=$?
  fi
  if [ "$_am_rc" != "0" ]; then
    # Early after boot, PackageManager may not have registered components yet.
    pm enable "$PKG" >/dev/null 2>&1
    pm enable "$PKG/.BleService" >/dev/null 2>&1
    sleep 5
    _am_out=$(am start-foreground-service -n "$PKG/.BleService" \
      --es action "$_ble_action" --es match "$_match" --es deviceIds "$_ids" \
      --ei switch "${SWITCH_INDEX:-0}" --es productType "${PRODUCT_TYPE:-4951}" \
    --es directMac "${DIRECT_MAC:-}" 2>&1)
    _am_rc=$?
  fi
  if [ "$_am_rc" != "0" ]; then
    echo "[AutoCharger] E service start failed (rc=$_am_rc): $_am_out"
    echo "[AutoCharger] Hint: open '自动充电设置' app and tap the button directly"
    return 6
  fi

  _i=0
  _max=${BLE_TIMEOUT:-40}
  while [ "$_i" -lt "$_max" ]; do
    if [ -s "$RESULT_FILE" ]; then
      _state=$(head -n 1 "$RESULT_FILE" 2>/dev/null)
      [ "$_state" != "RUNNING" ] && break
    fi
    sleep 1
    _i=$((_i + 1))
  done
  if [ ! -s "$RESULT_FILE" ] || [ "$(head -n 1 "$RESULT_FILE" 2>/dev/null)" = "RUNNING" ]; then
    rm -f "$RESULT_FILE" 2>/dev/null
    echo "[AutoCharger] E BLE service timed out (${_max}s): $_am_out"
    echo "--- debug.log ---"
    tail -n 30 "$DEBUG_FILE" 2>/dev/null
    return 7
  fi
  cat "$RESULT_FILE"
  grep -q '^OK' "$RESULT_FILE"
}
