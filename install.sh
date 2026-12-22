#!/system/bin/sh
# Magisk module installer: ensure scripts executable and companion APK installed.
MODDIR=$2
if [ -n "$MODDIR" ] && [ -d "$MODDIR" ]; then
  chmod 755 "$MODDIR"/*.sh 2>/dev/null
  pm uninstall com.autocharger.service >/dev/null 2>&1
  if [ -f "$MODDIR/auto_charger.apk" ] && ! pm path com.autocharger.ble >/dev/null 2>&1; then
    cp "$MODDIR/auto_charger.apk" /data/local/tmp/auto_charger.apk 2>/dev/null
    chmod 644 /data/local/tmp/auto_charger.apk 2>/dev/null
    pm install -r /data/local/tmp/auto_charger.apk >/dev/null 2>&1
    rm -f /data/local/tmp/auto_charger.apk 2>/dev/null
  fi
fi
exit 0
