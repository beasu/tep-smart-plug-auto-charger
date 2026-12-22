package com.autocharger;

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
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Looper;
import android.util.SparseArray;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Root-only BLE executor for WanWuYiLian "时控开关" (adv type 4951 + encode 41).
 * Supports matchSpec=ANY (any compatible socket) or comma/space separated MAC suffixes.
 * Invoked via app_process from the Magisk module's service.sh / action.sh.
 */
public final class Main {
    private static final String TAG = "[AutoCharger]";
    private static final String SERVICE_UUID_TOKEN = "9AF4";
    private static final int CMD_SINGLE_SWITCH = 0x3221;
    private static final int CMD_ALL_SWITCH = 0x3225;
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final long SCAN_TIMEOUT_MS = 15000L;
    private static final long CONNECT_TIMEOUT_MS = 12000L;
    private static final long SERVICES_TIMEOUT_MS = 10000L;
    private static final long WRITE_TIMEOUT_MS = 8000L;
    private static final long WATCHDOG_MS = 55000L;

    private Main() {}

    public static void main(String[] args) {
        Looper.prepareMainLooper();
        final AtomicReference<Integer> exitCode = new AtomicReference<>(2);
        final CountDownLatch finished = new CountDownLatch(1);

        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!finished.await(WATCHDOG_MS, TimeUnit.MILLISECONDS)) {
                        log("E watchdog timeout, force exit");
                        Looper.getMainLooper().quit();
                        System.exit(3);
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "auto-charger-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Looper.prepare();
                    exitCode.set(execute(args));
                } catch (Throwable t) {
                    log("E fatal: " + t);
                    exitCode.set(9);
                } finally {
                    finished.countDown();
                    Looper.getMainLooper().quit();
                }
            }
        }, "auto-charger-worker");
        worker.setDaemon(true);
        worker.start();

        Looper.loop();
        System.exit(exitCode.get());
    }

    private static int execute(String[] args) {
        if (args.length < 1) {
            log("usage: on|off|all_on|all_off <macSuffix> [switchIndex] | battery");
            return 2;
        }
        String action = args[0].toLowerCase(Locale.US);
        Context context;
        try {
            context = getSystemContext();
        } catch (Throwable t) {
            log("E cannot obtain system context: " + t);
            return 8;
        }
        if (context == null) {
            log("E system context is null");
            return 8;
        }
        if ("battery".equals(action)) {
            printBattery(context);
            return 0;
        }

        boolean on = "on".equals(action) || "all_on".equals(action);
        boolean all = "all_on".equals(action) || "all_off".equals(action);
        if (!on && !"off".equals(action) && !"all_off".equals(action)) {
            log("E unknown action: " + action);
            return 2;
        }
        if (args.length < 2) {
            log("E missing matchSpec (ANY, or MAC suffix list like 16E3,0A1B)");
            return 2;
        }
        String matchSpec = args[1].trim();
        final boolean matchAny = "ANY".equalsIgnoreCase(matchSpec);
        final Set<String> suffixes = matchAny ? new HashSet<String>() : parseSuffixes(matchSpec);
        if (!matchAny && suffixes.isEmpty()) {
            log("E empty MAC suffix list: " + matchSpec);
            return 2;
        }
        int switchIndex = 0;
        if (args.length >= 3) {
            try {
                switchIndex = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                log("E invalid switchIndex: " + args[2]);
                return 2;
            }
        }
        if (switchIndex < 0 || switchIndex > 255) {
            log("E switchIndex out of range: " + switchIndex);
            return 2;
        }
        String productType = args.length >= 4 ? normalizeHex(args[3]) : "4951";
        if (productType.length() != 4) {
            log("E invalid productType: " + args[3] + " (expected 4 hex chars, e.g. 4951)");
            return 2;
        }
        final byte[] productBytes;
        try {
            productBytes = hexBytes(productType);
        } catch (NumberFormatException e) {
            log("E invalid productType hex: " + args[3]);
            return 2;
        }

        final int channel = switchIndex;
        byte[] payload = all
                ? new byte[] { (byte) (on ? 1 : 0) }
                : new byte[] { (byte) channel, (byte) (on ? 1 : 0) };
        byte[] frame = buildFrame(all ? CMD_ALL_SWITCH : CMD_SINGLE_SWITCH, payload);
        log("I action=" + action + " match=" + matchSpec + " productType=" + productType
                + " switch=" + switchIndex + " frame=" + hex(frame));

        Object smBinder = null;
        try {
            smBinder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, Context.BLUETOOTH_SERVICE);
        } catch (Throwable ignored) {}
        log("D context=" + context.getClass().getName()
                + " getSystemService(bluetooth)=" + context.getSystemService(Context.BLUETOOTH_SERVICE)
                + " ServiceManager(bluetooth)=" + smBinder);
        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (manager == null) {
            log("E BluetoothManager unavailable");
            return 4;
        }
        try {
            for (java.lang.reflect.Field f : BluetoothManager.class.getDeclaredFields()) {
                log("D BluetoothManager field=" + f.getName() + " type=" + f.getType().getName());
            }
            Object btmgr = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "bluetooth_manager");
            log("D ServiceManager(bluetooth_manager)=" + btmgr);
            if (btmgr != null) {
                Class<?> stub = Class.forName("android.bluetooth.IBluetoothManager$Stub");
                Object bm = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, btmgr);
                log("D IBluetoothManager proxy=" + bm);
                Object ib = bm.getClass().getMethod("getBluetooth").invoke(bm);
                log("D IBluetoothManager.getBluetooth=" + ib);
                if (ib != null) {
                    for (java.lang.reflect.Constructor<?> c : BluetoothAdapter.class.getDeclaredConstructors()) {
                        log("D BluetoothAdapter ctor=" + c.toString());
                    }
                }
            }
        } catch (Throwable t) {
            log("D inspect bluetooth manager failed: " + t + " cause=" + causeOf(t));
        }
        BluetoothAdapter adapter = manager.getAdapter();
        log("D manager.getAdapter=" + adapter
                + " getDefaultAdapter=" + BluetoothAdapter.getDefaultAdapter());
        if (adapter == null) {
            adapter = BluetoothAdapter.getDefaultAdapter();
        }
        if (adapter == null) {
            log("E BluetoothAdapter unavailable");
            return 4;
        }
        if (!adapter.isEnabled()) {
            log("I bluetooth disabled, trying adapter.enable()");
            try {
                adapter.enable();
            } catch (Throwable t) {
                log("W adapter.enable() failed: " + t);
            }
            long until = System.currentTimeMillis() + 4000L;
            while (!adapter.isEnabled() && System.currentTimeMillis() < until) {
                sleep(250L);
            }
            if (!adapter.isEnabled()) {
                log("E bluetooth still disabled (try: settings put global bluetooth_on 1)");
                return 4;
            }
        }

        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            log("E BluetoothLeScanner unavailable");
            return 4;
        }

        final AtomicReference<BluetoothDevice> target = new AtomicReference<>();
        final CountDownLatch scanLatch = new CountDownLatch(1);
        ScanCallback scanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice device = result.getDevice();
                if (device == null) return;
                if (!matchesTarget(result, matchAny, suffixes, productBytes)) return;
                log("I found target device: " + device.getAddress() + " ("
                        + result.getRssi() + " dBm, match=" + matchSpec + ")");
                target.set(device);
                scanLatch.countDown();
            }

            @Override
            public void onScanFailed(int errorCode) {
                log("E BLE scan failed, code=" + errorCode);
                scanLatch.countDown();
            }
        };

        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        try {
            scanner.startScan(null, settings, scanCallback);
        } catch (Throwable t) {
            log("E startScan exception: " + t);
            return 5;
        }
        boolean found;
        try {
            found = scanLatch.await(SCAN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            found = false;
        }
        try {
            scanner.stopScan(scanCallback);
        } catch (Throwable ignored) {}

        BluetoothDevice device = target.get();
        if (!found || device == null) {
            log("E target device not found (match=" + matchSpec + ", productType=" + productType + ")");
            return 5;
        }

        final CountDownLatch connectLatch = new CountDownLatch(1);
        final CountDownLatch servicesLatch = new CountDownLatch(1);
        final CountDownLatch writeLatch = new CountDownLatch(1);
        final AtomicBoolean writeOk = new AtomicBoolean(false);
        final AtomicBoolean descriptorDone = new AtomicBoolean(true);
        final AtomicReference<String> observed = new AtomicReference<>("");
        final StringBuilder rxBuffer = new StringBuilder();

        BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    log("I GATT connected, discovering services");
                    gatt.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("W GATT disconnected (status=" + status + ")");
                    connectLatch.countDown();
                    servicesLatch.countDown();
                    writeLatch.countDown();
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("E discoverServices failed: " + status);
                    servicesLatch.countDown();
                    writeLatch.countDown();
                    return;
                }
                BluetoothGattService service = findService(gatt);
                if (service == null) {
                    log("E service containing 9AF4 not found");
                    servicesLatch.countDown();
                    writeLatch.countDown();
                    return;
                }
                BluetoothGattCharacteristic writeChar = findWriteCharacteristic(service);
                BluetoothGattCharacteristic notifyChar = findNotifyCharacteristic(service);
                if (writeChar == null) {
                    log("E writable characteristic not found");
                    servicesLatch.countDown();
                    writeLatch.countDown();
                    return;
                }
                log("I service=" + service.getUuid() + " write=" + writeChar.getUuid()
                        + " notify=" + (notifyChar == null ? "none" : notifyChar.getUuid()));

                boolean subscribed = false;
                if (notifyChar != null) {
                    try {
                        gatt.setCharacteristicNotification(notifyChar, true);
                        BluetoothGattDescriptor ccc = notifyChar.getDescriptor(CCCD);
                        if (ccc != null) {
                            descriptorDone.set(false);
                            ccc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                            subscribed = gatt.writeDescriptor(ccc);
                            if (!subscribed) descriptorDone.set(true);
                        }
                    } catch (Throwable t) {
                        log("W subscribe notification failed: " + t);
                        descriptorDone.set(true);
                    }
                }
                if (subscribed) {
                    log("I notification subscribe requested");
                } else {
                    sendWrite(gatt, writeChar, frame, writeOk, writeLatch);
                }
                servicesLatch.countDown();
            }

            @Override
            public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
                descriptorDone.set(true);
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("W descriptor write failed: " + status);
                }
                BluetoothGattService service = findService(gatt);
                BluetoothGattCharacteristic writeChar = service == null ? null : findWriteCharacteristic(service);
                if (writeChar == null) {
                    log("E lost writable characteristic after subscribe");
                    writeLatch.countDown();
                    return;
                }
                sendWrite(gatt, writeChar, frame, writeOk, writeLatch);
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
                boolean ok = status == BluetoothGatt.GATT_SUCCESS;
                writeOk.set(ok);
                log(ok ? "I write command acknowledged" : "E write command failed: " + status);
                writeLatch.countDown();
            }

            @Override
            public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
                byte[] value = characteristic.getValue();
                if (value != null && value.length > 0) {
                    handleNotification(hex(value), channel, observed, rxBuffer);
                }
            }
        };

        BluetoothGatt gatt;
        try {
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (Throwable t) {
            log("E connectGatt exception: " + t);
            return 6;
        }
        if (gatt == null) {
            log("E connectGatt returned null");
            return 6;
        }

        int result = 7;
        try {
            if (!await(connectLatch, CONNECT_TIMEOUT_MS)) {
                log("E connect timeout");
            } else if (!await(servicesLatch, SERVICES_TIMEOUT_MS)) {
                log("E service discovery timeout");
            } else {
                if (!await(writeLatch, WRITE_TIMEOUT_MS)) {
                    log("E write timeout (descriptorDone=" + descriptorDone.get() + ")");
                } else if (writeOk.get()) {
                    sleep(600L);
                    String state = observed.get();
                    log("I SUCCESS" + (state.isEmpty() ? "" : " observedState=" + state));
                    result = 0;
                } else {
                    log("E write not acknowledged");
                }
            }
        } finally {
            try {
                gatt.disconnect();
            } catch (Throwable ignored) {}
            try {
                gatt.close();
            } catch (Throwable ignored) {}
        }
        return result;
    }

    private static void sendWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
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
            if (uuid.length() >= 8 && SERVICE_UUID_TOKEN.equals(uuid.substring(4, 8))) {
                return service;
            }
        }
        return null;
    }

    private static BluetoothGattCharacteristic findWriteCharacteristic(BluetoothGattService service) {
        BluetoothGattCharacteristic fallback = null;
        for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
            int p = c.getProperties();
            if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) return c;
            if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) fallback = c;
        }
        return fallback;
    }

    private static BluetoothGattCharacteristic findNotifyCharacteristic(BluetoothGattService service) {
        for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
            int p = c.getProperties();
            if ((p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                    || (p & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                return c;
            }
        }
        return null;
    }

    private static void handleNotification(String chunk, int switchIndex,
                                           AtomicReference<String> observed, StringBuilder rx) {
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
                parseStatusPacket(packet, switchIndex, observed);
            } catch (NumberFormatException e) {
                rx.setLength(0);
                return;
            }
        }
    }

    private static void parseStatusPacket(String packet, int switchIndex, AtomicReference<String> observed) {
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
            }
        }
    }

    private static void printBattery(Context context) {
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent sticky = context.registerReceiver(null, filter);
        if (sticky == null) {
            log("E battery intent unavailable");
            return;
        }
        int level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int percent = scale > 0 ? level * 100 / scale : -1;
        log("BATTERY level=" + percent + " plugged=" + (plugged != 0 ? 1 : 0) + " status=" + status);
    }

    private static Context getSystemContext() throws Exception {
        Class<?> cls = Class.forName("android.app.ActivityThread");
        try {
            Method m = cls.getDeclaredMethod("createSystemContext");
            m.setAccessible(true);
            Object ctx = m.invoke(null);
            if (ctx instanceof Context) return (Context) ctx;
            log("W createSystemContext returned: " + ctx);
        } catch (Throwable t) {
            log("W createSystemContext failed: " + t + " cause=" + causeOf(t));
        }
        try {
            Method sm = cls.getDeclaredMethod("systemMain");
            sm.setAccessible(true);
            Object at = sm.invoke(null);
            Method gsc = cls.getDeclaredMethod("getSystemContext");
            gsc.setAccessible(true);
            Object ctx = gsc.invoke(at);
            if (ctx instanceof Context) return (Context) ctx;
            log("W systemMain/getSystemContext returned: " + ctx);
        } catch (Throwable t) {
            log("W systemMain failed: " + t + " cause=" + causeOf(t));
        }
        return null;
    }

    private static String causeOf(Throwable t) {
        Throwable c = t.getCause();
        return c == null ? "none" : c.toString();
    }

    private static byte[] buildFrame(int command, byte[] payload) {
        int len = 2 + payload.length;
        ByteBuffer bb = ByteBuffer.allocate(4 + len).order(ByteOrder.BIG_ENDIAN);
        bb.put((byte) 0xFE).put((byte) 0x01).putShort((short) len).putShort((short) command).put(payload);
        return bb.array();
    }

    private static String normalizeMac(String value) {
        return value.replace(":", "").replace("-", "").toUpperCase(Locale.US);
    }

    private static String normalizeHex(String value) {
        return value.replace(":", "").replace("-", "").toUpperCase(Locale.US);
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
     * Match by manufacturer adv data: type(2B, e.g. 4951) + encode(1B, 0x41).
     * Returns null when adv payload is unreadable (permissive), or byte[0] when
     * payload exists but does not belong to the expected product type.
     */
    private static byte[] findManufacturerPayload(ScanResult result, byte[] productBytes) {
        ScanRecord record = result.getScanRecord();
        if (record == null) return null;
        SparseArray<byte[]> data = record.getManufacturerSpecificData();
        if (data == null || data.size() == 0) return null;
        for (int i = 0; i < data.size(); i++) {
            byte[] payload = data.valueAt(i);
            if (payload != null && containsProductMarker(payload, productBytes)) return payload;
        }
        return new byte[0];
    }

    private static boolean matchesTarget(ScanResult result, boolean matchAny,
                                         Set<String> suffixes, byte[] productBytes) {
        byte[] payload = findManufacturerPayload(result, productBytes);
        if (payload != null && payload.length == 0) return false;
        if (matchAny) return true;
        BluetoothDevice device = result.getDevice();
        String address = device == null ? null : device.getAddress();
        if (address != null && matchesAnySuffix(address, suffixes)) return true;
        // Fallback for randomized Android addresses: read real MAC from adv data
        return advMacMatchesSuffix(payload, productBytes, suffixes);
    }

    private static boolean containsProductMarker(byte[] data, byte[] product) {
        if (data == null || product == null || product.length < 2) return false;
        for (int i = 0; i + 2 < data.length; i++) {
            if (data[i] == product[0] && data[i + 1] == product[1]
                    && (data[i + 2] & 0xff) == 0x41) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAnySuffix(String address, Set<String> suffixes) {
        String clean = normalizeMac(address);
        for (String suffix : suffixes) {
            if (clean.endsWith(suffix)) return true;
        }
        return false;
    }

    private static boolean advMacMatchesSuffix(byte[] payload, byte[] product, Set<String> suffixes) {
        if (payload == null || product == null || product.length < 2) return false;
        for (int i = 0; i + 8 < payload.length; i++) {
            if (payload[i] == product[0] && payload[i + 1] == product[1]
                    && (payload[i + 2] & 0xff) == 0x41) {
                if (matchesAnySuffix(hexOf(payload, i + 3, 6), suffixes)) return true;
            }
        }
        return false;
    }

    private static String hexOf(byte[] data, int offset, int length) {
        StringBuilder sb = new StringBuilder(length * 2);
        for (int i = 0; i < length; i++) {
            sb.append(String.format("%02x", data[offset + i] & 0xff));
        }
        return sb.toString();
    }

    private static byte[] hexBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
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

    private static void log(String message) {
        System.out.println(TAG + " " + message);
        System.out.flush();
    }
}
