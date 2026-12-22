package com.autocharger.ble;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import android.util.SparseArray;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Companion BLE executor for the Magisk auto-charger module.
 * Runs with a real application Context so BluetoothAdapter is always available.
 */
public final class BleService extends Service {
    private static final String TAG = "AutoChargerBLE";
    private static final String SERVICE_UUID_TOKEN = "9AF4";
    private static final int CMD_SINGLE_SWITCH = 0x3221;
    private static final int CMD_ALL_SWITCH = 0x3225;
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final long SCAN_TIMEOUT_MS = 15000L;
    private static final long CONNECT_TIMEOUT_MS = 12000L;
    private static final long SERVICES_TIMEOUT_MS = 10000L;
    private static final long WRITE_TIMEOUT_MS = 8000L;

    private final StringBuilder logBuffer = new StringBuilder();
    private File logFile;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        File dir = getFilesDir();
        if (!dir.exists()) dir.mkdirs();
        logFile = new File(dir, "debug.log");
        writeResult("RUNNING");
        startForegroundCompat();
        String action = intent == null ? "" : intent.getStringExtra("action");
        String matchSpec = intent == null ? "" : intent.getStringExtra("match");
        int switchIndex = intent == null ? 0 : intent.getIntExtra("switch", 0);
        String productType = intent == null ? "4951" : intent.getStringExtra("productType");
        if (productType == null || productType.isEmpty()) productType = "4951";
        String deviceIds = intent == null ? "" : intent.getStringExtra("deviceIds");
        if (deviceIds == null) deviceIds = "";
        String directMac = intent == null ? "" : intent.getStringExtra("directMac");
        if (directMac == null) directMac = "";
        String frameOverride = intent == null ? "" : intent.getStringExtra("frame");
        if (frameOverride == null) frameOverride = "";

        final String a = action, m = matchSpec, p = productType, d = deviceIds, dm = directMac;
        final String fo = frameOverride;
        final int s = switchIndex;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String result;
                try {
                    result = execute(a, m, s, p, d, dm, fo);
                } catch (Throwable t) {
                    log("E uncaught: " + t);
                    result = "ERR:99:uncaught " + t + "\n" + logBuffer;
                }
                writeResult(result);
                Log.i(TAG, "RESULT " + result);
                stopForeground(true);
                stopSelf();
            }
        }, "ble-worker").start();
        return START_NOT_STICKY;
    }

    private void startForegroundCompat() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel("auto_charger", "Auto Charger",
                    NotificationManager.IMPORTANCE_MIN);
            nm.createNotificationChannel(ch);
        }
        Notification n = new Notification.Builder(this, "auto_charger")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Auto Charger BLE")
                .setOngoing(false)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(1, n);
        }
    }

    private void writeResult(String result) {
        File file = new File(getFilesDir(), "ble_result");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(file, false);
            fos.write(result.getBytes("UTF-8"));
            fos.flush();
        } catch (Throwable t) {
            Log.e(TAG, "writeResult failed: " + t);
        } finally {
            if (fos != null) try { fos.close(); } catch (Throwable ignored) {}
        }
    }

    private void log(String message) {
        logBuffer.append(message).append('\n');
        Log.i(TAG, message);
        if (logFile == null) return;
        try {
            if (logFile.length() > 200000L) {
                FileOutputStream trunc = new FileOutputStream(logFile, false);
                trunc.write("(truncated)\n".getBytes("UTF-8"));
                trunc.close();
            }
            FileOutputStream fos = new FileOutputStream(logFile, true);
            fos.write((message + "\n").getBytes("UTF-8"));
            fos.flush();
            fos.close();
        } catch (Throwable ignored) {}
    }

    private String fail(int code, String message) {
        log("E " + message);
        return "ERR:" + code + ":" + message + "\n" + logBuffer;
    }

    private String execute(String action, String matchSpec, int switchIndex,
                           String productType, String deviceIdsRaw, String directMacRaw,
                           String frameOverride) {
        if (action == null || matchSpec == null) return fail(2, "missing arguments");
        String act = action.toLowerCase(Locale.US);
        boolean query = "query".equals(act) || "status".equals(act);
        boolean raw = "raw".equals(act);
        boolean on = "on".equals(act) || "all_on".equals(act);
        boolean all = "all_on".equals(act) || "all_off".equals(act);
        if (!query && !raw && !on && !"off".equals(act) && !"all_off".equals(act)) {
            return fail(2, "unknown action: " + act);
        }
        String spec = matchSpec.trim();
        final Set<String> deviceIds = parseDeviceIds(deviceIdsRaw);
        final boolean matchById = !deviceIds.isEmpty();
        final boolean matchAny = !matchById && "ANY".equalsIgnoreCase(spec);
        final Set<String> suffixes = (matchAny || matchById) ? new HashSet<String>() : parseSuffixes(spec);
        if (!matchAny && !matchById && suffixes.isEmpty()) {
            return fail(2, "empty device ID / MAC suffix list");
        }
        if (matchById) spec = "deviceIds=" + deviceIds;
        final String matchLabel = spec;
        if (switchIndex < 0 || switchIndex > 255) return fail(2, "switchIndex out of range");

        String pType = normalizeHex(productType);
        if (pType.length() != 4) return fail(2, "invalid productType: " + productType);
        final byte[] productBytes;
        try {
            productBytes = hexBytes(pType);
        } catch (NumberFormatException e) {
            return fail(2, "invalid productType hex: " + productType);
        }

        final int channel = switchIndex;
        byte[] frame;
        if (raw) {
            String h = frameOverride == null ? "" : frameOverride.replace(" ", "").toLowerCase(Locale.US);
            if (!h.matches("[0-9a-f]{8,}") || h.length() % 2 != 0) {
                return fail(2, "raw requires --es frame <hex>");
            }
            try {
                frame = hexBytes(h);
            } catch (NumberFormatException e) {
                return fail(2, "invalid frame hex");
            }
        } else if (query) {
            frame = buildFrame(0x3004, new byte[0]);
        } else {
            // SZCJ01 ("时控开关") uses 3007 mode 00/01 as its real relay switch.
            // 3221 / 3225 are ignored by this device (verified on hardware).
            frame = buildFrame(0x3007, new byte[] { (byte) (on ? 1 : 0) });
        }
        log("I action=" + act + " match=" + spec + " productType=" + pType
                + " switch=" + channel + " frame=" + hex(frame));

        log("D getSystemService(BLUETOOTH_SERVICE)");
        BluetoothManager manager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        log("D manager=" + manager);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        log("D adapter=" + adapter + " enabled=" + (adapter == null ? "?" : adapter.isEnabled()));
        if (adapter == null) return fail(4, "BluetoothAdapter unavailable");
        if (!adapter.isEnabled()) {
            log("I bluetooth disabled, trying adapter.enable()");
            try {
                adapter.enable();
            } catch (Throwable t) {
                log("W adapter.enable() rejected: " + t);
            }
            long until = System.currentTimeMillis() + 4000L;
            while (!adapter.isEnabled() && System.currentTimeMillis() < until) sleep(250L);
            if (!adapter.isEnabled()) return fail(4, "bluetooth still disabled");
        }

        // Scan first to mirror the mini-program's exact discovery -> connect path.
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        log("D scanner=" + scanner);
        if (scanner == null) return fail(4, "BluetoothLeScanner unavailable");

        final AtomicReference<BluetoothDevice> target = new AtomicReference<>();
        final AtomicInteger scanCount = new AtomicInteger();
        final AtomicInteger sampleCount = new AtomicInteger();
        final StringBuilder samples = new StringBuilder();
        final CountDownLatch scanLatch = new CountDownLatch(1);
        ScanCallback scanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice device = result.getDevice();
                if (device == null) return;
                int n = scanCount.incrementAndGet();
                ScanRecord rec = result.getScanRecord();
                if (sampleCount.get() < 20 && rec != null) {
                    SparseArray<byte[]> md = rec.getManufacturerSpecificData();
                    if (md != null && md.size() > 0) {
                        StringBuilder allMd = new StringBuilder();
                        boolean interesting = false;
                        for (int k = 0; k < md.size(); k++) {
                            byte[] d = md.valueAt(k);
                            allMd.append('[').append(md.keyAt(k)).append('=').append(hex(d)).append(']');
                            if (hex(d).contains("41") || hex(d).contains("535a43")) interesting = true;
                        }
                        if (interesting || sampleCount.get() < 6) {
                            sampleCount.incrementAndGet();
                            samples.append("sample#").append(n).append(" addr=")
                                    .append(device.getAddress()).append(" rssi=").append(result.getRssi())
                                    .append(" md=").append(allMd).append('\n');
                        }
                    }
                }
                if (!matchesTarget(result, matchAny, suffixes, deviceIds, productBytes)) return;
                log("I found target device: " + device.getAddress() + " ("
                        + result.getRssi() + " dBm, match=" + matchLabel + ")");
                saveCache(device.getAddress());
                target.set(device);
                scanLatch.countDown();
            }

            @Override
            public void onScanFailed(int errorCode) {
                log("E BLE scan failed, code=" + errorCode);
                scanLatch.countDown();
            }
        };
        try {
            log("D calling startScan");
            scanner.startScan(null, new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback);
            log("D startScan returned");
        } catch (Throwable t) {
            return fail(5, "startScan exception: " + t);
        }
        boolean found = false;
        long scanDeadline = System.currentTimeMillis() + 6000L;
        while (System.currentTimeMillis() < scanDeadline) {
            if (await(scanLatch, 2000L)) { found = true; break; }
            log("D scan wait callbacks=" + scanCount.get() + " samples=" + sampleCount.get());
        }
        log("I stopScan (callbacks=" + scanCount.get() + ", found=" + found + ")");
        try {
            scanner.stopScan(scanCallback);
        } catch (Throwable t) {
            log("W stopScan exception: " + t);
        }
        log("I stopScan done");
        BluetoothDevice device = target.get();
        if (found && device != null) {
            return connectAndWrite(device, frame, channel, on, query, raw);
        }

        // Fallback: socket stopped advertising while connected; use remembered MAC.
        log("W scan samples (" + sampleCount.get() + "):\n" + samples);
        String cachedMac = directMacRaw == null ? "" : directMacRaw.trim();
        if ("NONE".equalsIgnoreCase(cachedMac)) cachedMac = "";
        if (cachedMac.isEmpty()) cachedMac = readCache();
        if (!cachedMac.isEmpty() && isValidMac(cachedMac)) {
            try {
                BluetoothDevice cached = adapter.getRemoteDevice(formatMac(cachedMac));
                log("I direct connect fallback: " + cached.getAddress());
                String directResult = connectAndWrite(cached, frame, channel, on, query, raw);
                if (directResult.startsWith("OK")) {
                    saveCache(cached.getAddress());
                    return directResult;
                }
                log("W direct connect failed: " + firstLine(directResult));
            } catch (Throwable t) {
                log("W direct connect exception: " + t);
            }
        }
        return fail(5, "target device not found (match=" + matchLabel + ", productType=" + pType
                + "); hint: exit WeChat mini-program if connected");
    }

    private String connectAndWrite(BluetoothDevice device, byte[] frame, int channel,
                                   boolean on, boolean query, boolean raw) {
        final CountDownLatch connectLatch = new CountDownLatch(1);
        final CountDownLatch servicesLatch = new CountDownLatch(1);
        final CountDownLatch descriptorLatch = new CountDownLatch(1);
        final CountDownLatch handshakeLatch = new CountDownLatch(1);
        final AtomicReference<CountDownLatch> writeLatch = new AtomicReference<>(new CountDownLatch(1));
        final AtomicBoolean writeOk = new AtomicBoolean(false);
        final AtomicBoolean descriptorDone = new AtomicBoolean(true);
        final AtomicReference<BluetoothGattCharacteristic> writeCharRef = new AtomicReference<>();
        final AtomicReference<String> observed = new AtomicReference<>("");
        final AtomicReference<String> modeObserved = new AtomicReference<>("");
        final StringBuilder rxBuffer = new StringBuilder();
        final StringBuilder rxRaw = new StringBuilder();

        BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    log("I GATT connected, discovering services");
                    connectLatch.countDown();
                    gatt.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("W GATT disconnected (status=" + status + ")");
                    connectLatch.countDown();
                    servicesLatch.countDown();
                    writeLatch.get().countDown();
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("E discoverServices failed: " + status);
                    servicesLatch.countDown();
                    writeLatch.get().countDown();
                    return;
                }
                BluetoothGattService service = findService(gatt);
                if (service != null) {
                    for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
                        log("D char=" + c.getUuid() + " props=" + c.getProperties()
                                + " writeType=" + c.getWriteType());
                    }
                }
                BluetoothGattCharacteristic writeChar = service == null ? null : findWriteCharacteristic(service);
                BluetoothGattCharacteristic notifyChar = service == null ? null : findNotifyCharacteristic(service);
                if (writeChar == null) {
                    log("E service 9AF4 or writable characteristic not found");
                    servicesLatch.countDown();
                    writeLatch.get().countDown();
                    return;
                }
                log("I service=" + service.getUuid() + " write=" + writeChar.getUuid()
                        + " notify=" + (notifyChar == null ? "none" : notifyChar.getUuid()));

                writeCharRef.set(writeChar);
                boolean waitingDescriptor = false;
                if (notifyChar != null) {
                    try {
                        gatt.setCharacteristicNotification(notifyChar, true);
                        BluetoothGattDescriptor ccc = notifyChar.getDescriptor(CCCD);
                        log("D ccc=" + ccc);
                        if (ccc != null) {
                            descriptorDone.set(false);
                            ccc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                            boolean ok = gatt.writeDescriptor(ccc);
                            log("D writeDescriptor returned " + ok);
                            waitingDescriptor = ok;
                            if (!ok) descriptorDone.set(true);
                        }
                    } catch (Throwable t) {
                        log("W subscribe notification failed: " + t);
                        descriptorDone.set(true);
                    }
                }
                if (!waitingDescriptor) descriptorLatch.countDown();
                servicesLatch.countDown();
            }

            @Override
            public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
                descriptorDone.set(true);
                log(status == BluetoothGatt.GATT_SUCCESS
                        ? "I notification subscribed" : "W descriptor write failed: " + status);
                descriptorLatch.countDown();
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
                boolean ok = status == BluetoothGatt.GATT_SUCCESS;
                writeOk.set(ok);
                log(ok ? "I write command acknowledged" : "E write command failed: " + status);
                writeLatch.get().countDown();
            }

            @Override
            public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
                byte[] value = characteristic.getValue();
                if (value != null && value.length > 0) {
                    String h = hex(value);
                    log("I notify=" + h);
                    rxRaw.append(h).append(';');
                    if (h.contains("5012")) handshakeLatch.countDown();
                    handleNotification(h, channel, observed, modeObserved, rxBuffer);
                }
            }
        };

        BluetoothGatt gatt;
        try {
            gatt = device.connectGatt(BleService.this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (Throwable t) {
            return fail(6, "connectGatt exception: " + t);
        }
        if (gatt == null) return fail(6, "connectGatt returned null");

        String result;
        try {
            if (!await(connectLatch, CONNECT_TIMEOUT_MS)) {
                result = fail(7, "connect timeout");
            } else if (!await(servicesLatch, SERVICES_TIMEOUT_MS)) {
                result = fail(7, "service discovery timeout");
            } else if (!await(descriptorLatch, WRITE_TIMEOUT_MS)) {
                result = fail(7, "notification subscribe timeout");
            } else {
                BluetoothGattCharacteristic wc = writeCharRef.get();
                if (wc == null) {
                    result = fail(7, "write characteristic unavailable");
                } else {
                    // Exact mini-program notifySuccess() timing:
                    // 500ms after subscribe -> 5011 -> 100ms -> 5001
                    sleep(500L);
                    if (!writeSync(gatt, wc, buildFrame(0x5011, new byte[0]), writeLatch, writeOk)) {
                        result = fail(7, "5011 handshake write failed");
                    } else {
                        sleep(100L);
                        boolean got5012 = await(handshakeLatch, 2500L);
                        log("I handshake 5012 received=" + got5012);
                        if (!writeSync(gatt, wc, buildFrame(0x5001, currentTimeAscii()), writeLatch, writeOk)) {
                            result = fail(7, "5001 time sync write failed");
                        } else {
                            boolean preOk = true;
                            if (!query && !raw) {
                                // onShow(): wait for 5012 (500ms) then query 3004 before user taps switch
                                sleep(500L);
                                preOk = writeSync(gatt, wc, buildFrame(0x3004, new byte[0]), writeLatch, writeOk);
                                sleep(500L);
                            }
                            result = preOk
                                    ? executeWrites(gatt, wc, frame, on, query, raw,
                                            writeLatch, writeOk, observed, modeObserved, rxRaw)
                                    : fail(7, "pre-control 3004 write failed");
                        }
                    }
                }
            }
        } finally {
            try { gatt.disconnect(); } catch (Throwable ignored) {}
            try { gatt.close(); } catch (Throwable ignored) {}
        }
        return result;
    }

    /**
     * Send exactly the same single control frame as the mini-program's ctrlMode()
     * (3007 00/01 for SZCJ01) and wait for the device's 3005 status notification.
     * No extra frames are sent afterwards so the relay is never overridden.
     */
    private String executeWrites(BluetoothGatt gatt, BluetoothGattCharacteristic wc,
                                 byte[] frame, boolean on, boolean query, boolean raw,
                                 AtomicReference<CountDownLatch> writeLatch, AtomicBoolean writeOk,
                                 AtomicReference<String> observed, AtomicReference<String> modeObserved,
                                 StringBuilder rxRaw) {
        boolean control = !query && !raw;
        // The device pushes stale 3005 status packets on connect; discard them
        // so verification only considers notifications after our control frame.
        if (control) {
            observed.set("");
            modeObserved.set("");
        }
        if (!writeSync(gatt, wc, frame, writeLatch, writeOk)) {
            return fail(7, hex(frame) + " write not acknowledged");
        }
        sleep(1800L);
        String state = observed.get();
        String mode = modeObserved.get();
        String detail = (state.isEmpty() ? "" : " observedState=" + state)
                + (mode == null || mode.isEmpty() ? "" : " mode=" + mode)
                + (rxRaw.length() == 0 ? "" : " notifies=" + rxRaw);
        if (control) {
            String wanted = on ? "01" : "00";
            if (mode != null && !mode.isEmpty()) {
                if (!wanted.equals(mode)) return fail(8, "switch did not change" + detail);
            } else if (!state.isEmpty()) {
                boolean expected = on ? state.contains("on") : state.contains("off");
                if (!expected) return fail(8, "switch did not change" + detail);
            }
        }
        log("I SUCCESS" + detail);
        return "OK" + detail + "\n" + logBuffer;
    }

    private boolean writeSync(BluetoothGatt gatt, BluetoothGattCharacteristic c, byte[] frame,
                              AtomicReference<CountDownLatch> latchRef, AtomicBoolean ok) {
        CountDownLatch l = new CountDownLatch(1);
        ok.set(false);
        latchRef.set(l);
        sendWrite(gatt, c, frame, ok, l);
        if (!await(l, WRITE_TIMEOUT_MS)) {
            log("E write timeout: " + hex(frame));
            return false;
        }
        return ok.get();
    }

    /** Mini-program notifySuccess(): sendCMD("5001", stringToHex(getCurrentTime())). */
    private static byte[] currentTimeAscii() {
        String s = new SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(new Date());
        try {
            return s.getBytes("US-ASCII");
        } catch (Exception e) {
            return s.getBytes();
        }
    }

    private void sendWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
                           byte[] frame, AtomicBoolean writeOk, CountDownLatch writeLatch) {
        try {
            characteristic.setValue(frame);
            boolean ok = gatt.writeCharacteristic(characteristic);
            if (!ok) {
                writeOk.set(false);
                log("E writeCharacteristic returned false");
                writeLatch.countDown();
            } else {
                log("I writeCharacteristic sent");
            }
        } catch (Throwable t) {
            writeOk.set(false);
            log("E writeCharacteristic exception: " + t);
            writeLatch.countDown();
        }
    }

    private static BluetoothGattService findService(BluetoothGatt gatt) {
        for (BluetoothGattService service : gatt.getServices()) {
            String uuid = service.getUuid().toString().toUpperCase(Locale.US);
            if (uuid.length() >= 8 && SERVICE_UUID_TOKEN.equals(uuid.substring(4, 8))) return service;
        }
        return null;
    }

    /**
     * Match mini-program getBLEDeviceCharacteristics(): the LAST characteristic with
     * properties.write wins (the loop assigns without breaking).
     */
    private static BluetoothGattCharacteristic findWriteCharacteristic(BluetoothGattService service) {
        BluetoothGattCharacteristic fallback = null;
        BluetoothGattCharacteristic lastWrite = null;
        for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
            int p = c.getProperties();
            if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) lastWrite = c;
            if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) fallback = c;
        }
        return lastWrite != null ? lastWrite : fallback;
    }

    /** Match mini-program: last characteristic with notify or indicate wins. */
    private static BluetoothGattCharacteristic findNotifyCharacteristic(BluetoothGattService service) {
        BluetoothGattCharacteristic last = null;
        for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
            int p = c.getProperties();
            if ((p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                    || (p & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) last = c;
        }
        return last;
    }

    private static void handleNotification(String chunk, int switchIndex,
                                           AtomicReference<String> observed,
                                           AtomicReference<String> modeObserved, StringBuilder rx) {
        rx.append(chunk.toLowerCase(Locale.US));
        while (true) {
            String s = rx.toString();
            int head = s.indexOf("fe01");
            if (head < 0) {
                if (rx.length() > 128) rx.setLength(0);
                return;
            }
            if (head > 0) rx.delete(0, head);
            s = rx.toString();
            if (s.length() < 8) return;
            try {
                int len = Integer.parseInt(s.substring(4, 8), 16);
                int need = (4 + len) * 2;
                if (s.length() < need) return;
                String packet = s.substring(0, need);
                rx.delete(0, need);
                parseStatusPacket(packet, switchIndex, observed, modeObserved);
            } catch (NumberFormatException e) {
                rx.setLength(0);
                return;
            }
        }
    }

    private static void parseStatusPacket(String packet, int switchIndex,
                                          AtomicReference<String> observed,
                                          AtomicReference<String> modeObserved) {
        if (packet.length() < 14 || !packet.startsWith("fe01")) return;
        if (!"3005".equals(packet.substring(8, 12))) return;
        int cnt;
        try {
            cnt = Integer.parseInt(packet.substring(12, 14), 16);
        } catch (NumberFormatException e) {
            return;
        }
        String data = packet.substring(14);
        for (int i = 0; i < cnt; i++) {
            if (data.length() < 6) break;
            int tlen;
            try {
                tlen = Integer.parseInt(data.substring(0, 2), 16);
            } catch (NumberFormatException e) {
                break;
            }
            if (tlen < 2 || data.length() < tlen * 2) break;
            String type = data.substring(2, 6);
            String value = data.substring(6, tlen * 2);
            data = data.substring(tlen * 2);
            if ("3221".equals(type)) {
                for (int k = 0; k + 4 <= value.length(); k += 4) {
                    try {
                        int id = Integer.parseInt(value.substring(k, k + 2), 16);
                        int state = Integer.parseInt(value.substring(k + 2, k + 4), 16);
                        if (id == switchIndex) observed.set(state != 0 ? "on" : "off");
                    } catch (NumberFormatException ignored) {}
                }
            } else if ("3225".equals(type) && value.length() >= 2) {
                try {
                    observed.set(Integer.parseInt(value.substring(0, 2), 16) != 0 ? "all-on" : "all-off");
                } catch (NumberFormatException ignored) {}
            } else if ("3007".equals(type) && value.length() >= 2) {
                modeObserved.set(value.substring(0, 2));
            }
        }
    }

    private static Set<String> parseSuffixes(String spec) {
        Set<String> out = new HashSet<>();
        for (String part : spec.split("[,;\\s]+")) {
            String s = normalizeMac(part);
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    /**
     * Two adv layouts seen in the wild:
     *  A) type(2B=4951) + encode(0x41) + mac(6B) + productId(ASCII)
     *  B) encode(0x41) + mac(6B, reversed) + productId(ASCII), company id 0x5749
     */
    private static boolean isWanWuYiLianPayload(byte[] payload, byte[] product) {
        if (payload == null || payload.length < 3) return false;
        if (containsProductMarker(payload, product)) return true;
        return (payload[0] & 0xff) == 0x41 && payload.length >= 9;
    }

    /**
     * Exact replica of mini-program util.getRealDeviceId(macAddr):
     * take last 4 hex chars of the 12-char adv MAC, parse as hex integer,
     * then take last 4 decimal digits (zero-padded to 4 if shorter).
     * Example: 6A43FEEC6503 -> 0x6503 = 25859 -> display ID 5859.
     */
    private static String displayId(String mac12) {
        String clean = normalizeMac(mac12);
        if (clean.length() < 4) return "";
        String tail = clean.substring(clean.length() - 4);
        try {
            String dec = String.valueOf(Long.parseLong(tail, 16));
            if (dec.length() >= 5) return dec.substring(dec.length() - 4);
            StringBuilder padded = new StringBuilder(dec);
            while (padded.length() < 4) padded.insert(0, '0');
            return padded.toString();
        } catch (NumberFormatException e) {
            return "";
        }
    }

    private static Set<String> parseDeviceIds(String raw) {
        Set<String> out = new HashSet<>();
        if (raw == null) return out;
        for (String part : raw.split("[,;\\s]+")) {
            String s = part.trim();
            if (s.matches("\\d{1,4}")) {
                StringBuilder padded = new StringBuilder(s);
                while (padded.length() < 4) padded.insert(0, '0');
                out.add(padded.toString());
            }
        }
        return out;
    }

    private static boolean matchesTarget(ScanResult result, boolean matchAny,
                                         Set<String> suffixes, Set<String> deviceIds,
                                         byte[] productBytes) {
        Set<String> macs = macCandidates(result, productBytes);
        if (!deviceIds.isEmpty()) {
            for (String mac : macs) {
                String id = displayId(mac);
                if (!id.isEmpty() && deviceIds.contains(id)) return true;
            }
            return false;
        }
        if (!matchAny) {
            for (String mac : macs) {
                if (matchesAnySuffix(mac, suffixes)) return true;
            }
            return false;
        }
        ScanRecord record = result.getScanRecord();
        if (record == null) return false;
        SparseArray<byte[]> data = record.getManufacturerSpecificData();
        if (data == null) return false;
        for (int i = 0; i < data.size(); i++) {
            if (isWanWuYiLianPayload(data.valueAt(i), productBytes)) return true;
        }
        return false;
    }

    private static Set<String> macCandidates(ScanResult result, byte[] product) {
        Set<String> out = new HashSet<>();
        BluetoothDevice device = result.getDevice();
        if (device != null && device.getAddress() != null) {
            out.add(normalizeMac(device.getAddress()));
        }
        ScanRecord record = result.getScanRecord();
        if (record == null) return out;
        SparseArray<byte[]> data = record.getManufacturerSpecificData();
        if (data == null) return out;
        for (int i = 0; i < data.size(); i++) {
            byte[] p = data.valueAt(i);
            if (p == null || p.length < 9) continue;
            if ((p[0] & 0xff) == 0x41) {
                out.add(hexOf(p, 1, 6));
                out.add(reverseHexOf(p, 1, 6));
            }
            if (product != null && product.length >= 2) {
                for (int k = 0; k + 8 < p.length; k++) {
                    if (p[k] == product[0] && p[k + 1] == product[1]
                            && (p[k + 2] & 0xff) == 0x41) {
                        out.add(hexOf(p, k + 3, 6));
                        out.add(reverseHexOf(p, k + 3, 6));
                    }
                }
            }
        }
        return out;
    }

    private static boolean containsProductMarker(byte[] data, byte[] product) {
        if (data == null || product == null || product.length < 2) return false;
        for (int i = 0; i + 2 < data.length; i++) {
            if (data[i] == product[0] && data[i + 1] == product[1]
                    && (data[i + 2] & 0xff) == 0x41) return true;
        }
        return false;
    }

    private static boolean matchesAnySuffix(String address, Set<String> suffixes) {
        String clean = normalizeMac(address);
        for (String suffix : suffixes) if (clean.endsWith(suffix)) return true;
        return false;
    }

    private static String reverseHexOf(byte[] data, int offset, int length) {
        StringBuilder sb = new StringBuilder(length * 2);
        for (int i = length - 1; i >= 0; i--) {
            sb.append(String.format("%02x", data[offset + i] & 0xff));
        }
        return sb.toString();
    }

    private static String hexOf(byte[] data, int offset, int length) {
        StringBuilder sb = new StringBuilder(length * 2);
        for (int i = 0; i < length; i++) sb.append(String.format("%02x", data[offset + i] & 0xff));
        return sb.toString();
    }

    private static byte[] hexBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String normalizeMac(String value) {
        return value.replace(":", "").replace("-", "").toUpperCase(Locale.US);
    }

    private static String normalizeHex(String value) {
        return value.replace(":", "").replace("-", "").toUpperCase(Locale.US);
    }

    private static byte[] buildFrame(int command, byte[] payload) {
        int len = 2 + payload.length;
        ByteBuffer bb = ByteBuffer.allocate(4 + len).order(ByteOrder.BIG_ENDIAN);
        bb.put((byte) 0xFE).put((byte) 0x01).putShort((short) len)
                .putShort((short) command).put(payload);
        return bb.array();
    }

    private static boolean await(CountDownLatch latch, long timeoutMs) {
        try {
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private String readCache() {
        File f = new File(getFilesDir(), "device_cache");
        if (!f.exists()) return "";
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String s = br.readLine();
            return s == null ? "" : s.trim();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (br != null) try { br.close(); } catch (Throwable ignored) {}
        }
    }

    private void saveCache(String mac) {
        if (!isValidMac(mac)) return;
        try {
            FileOutputStream fos = new FileOutputStream(new File(getFilesDir(), "device_cache"), false);
            fos.write(formatMac(mac).getBytes("UTF-8"));
            fos.flush();
            fos.close();
            log("I cached device MAC " + formatMac(mac) + " for direct connect");
        } catch (Throwable ignored) {}
    }

    private static boolean isValidMac(String value) {
        return normalizeMac(value).matches("[0-9A-F]{12}");
    }

    private static String formatMac(String value) {
        String s = normalizeMac(value);
        if (s.length() != 12) return "";
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) sb.append(':');
            sb.append(s, i, i + 2);
        }
        return sb.toString();
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }
}
