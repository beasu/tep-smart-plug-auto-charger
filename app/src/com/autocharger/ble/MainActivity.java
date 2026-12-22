package com.autocharger.ble;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Graphical settings and manual BLE control panel for the Auto Charger Magisk module.
 * Settings are stored in the app-private settings.conf and read by the root daemon.
 */
public final class MainActivity extends Activity {
    private static final String SETTINGS_FILE = "settings.conf";
    private static final int MAX_POLL_SECONDS = 45;

    private final Map<String, Object> fields = new LinkedHashMap<>();
    private TextView statusView;
    private TextView resultView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int pollTicks;
    private String runningAction;

    private static final String[][] NUMERIC_FIELDS = {
        {"LOW_THRESHOLD", "低电阈值 (%)  —  低于等于此值自动开插座", "20"},
        {"HIGH_THRESHOLD", "满电阈值 (%)  —  达到此值自动关插座", "90"},
        {"CHARGED_PLUGGED_THRESHOLD", "已插电充满阈值 (%)", "95"},
        {"CHECK_INTERVAL", "电量轮询间隔 (秒)", "60"},
        {"MIN_ACTION_INTERVAL", "两次动作最小间隔 (秒)", "300"},
        {"SWITCH_INDEX", "继电器路号 (0 = 第 1 路)", "0"},
        {"PRODUCT_TYPE", "产品类型 (时控开关 = 4951)", "4951"},
        {"BLE_TIMEOUT", "BLE 超时 (秒)", "40"}
    };

    private static final String[][] BOOLEAN_FIELDS = {
        {"ENABLE", "启用自动充电策略", "true"},
        {"AUTO_OFF", "达到满电后自动关闭插座", "true"},
        {"IGNORE_WHEN_PLUGGED", "手机已插充电器时不再重复开机", "true"},
        {"MATCH_ANY_SOCKET", "自动发现任意「时控开关」(换插座免配置)", "false"}
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Map<String, String> cfg = loadSettings();
        buildUi(cfg);
        refreshStatus();
        Intent launch = getIntent();
        String auto = launch == null ? "" : launch.getStringExtra("auto_action");
        if ("on".equals(auto) || "off".equals(auto) || "all_on".equals(auto) || "all_off".equals(auto)) {
            runBle(auto);
        }
    }

    private void buildUi(Map<String, String> cfg) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(32));
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.MATCH_PARENT));
        setContentView(scroll);

        TextView title = new TextView(this);
        title.setText("万物亿联 · 自动充电");
        title.setTextSize(22);
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setPadding(dp(16), dp(14), dp(16), dp(14));
        title.setBackgroundColor(Color.rgb(26, 86, 160));
        root.addView(title, lp(0, 12));

        statusView = new TextView(this);
        statusView.setTextSize(14);
        statusView.setTextColor(Color.rgb(35, 45, 60));
        statusView.setBackgroundColor(Color.rgb(236, 243, 252));
        statusView.setPadding(dp(12), dp(10), dp(12), dp(10));
        root.addView(statusView, lp(0, 10));

        addSection(root, "电量策略");
        for (String[] f : NUMERIC_FIELDS) {
            if (f[0].equals("PRODUCT_TYPE") || f[0].equals("BLE_TIMEOUT") || f[0].equals("SWITCH_INDEX")) continue;
            addNumberField(root, f[0], f[1], cfg.getOrDefault(f[0], f[2]));
        }
        for (String[] f : BOOLEAN_FIELDS) {
            if (f[0].equals("MATCH_ANY_SOCKET")) continue;
            addBoolField(root, f[0], f[1], "true".equalsIgnoreCase(cfg.getOrDefault(f[0], f[2])));
        }

        addSection(root, "插座与蓝牙");
        for (String[] f : BOOLEAN_FIELDS) {
            if (f[0].equals("MATCH_ANY_SOCKET")) {
                boolean any = "true".equalsIgnoreCase(cfg.getOrDefault(f[0], f[2]));
                if (!TextUtils.isEmpty(cfg.getOrDefault("DEVICE_IDS", "").trim())) any = false;
                addBoolField(root, f[0], f[1], any);
            }
        }
        addTextField(root, "DEVICE_IDS", "小程序设备 ID (4位，多个逗号隔开，如 5859)",
                cfg.getOrDefault("DEVICE_IDS", "5859"));
        addTextField(root, "MAC_SUFFIXES", "高级：MAC 尾号白名单 (填了设备ID时忽略)",
                cfg.getOrDefault("MAC_SUFFIXES", ""));
        addTextField(root, "DIRECT_MAC", "直连 MAC (可留空=自动用上次记忆的 MAC，填 NONE=仅扫描)",
                cfg.getOrDefault("DIRECT_MAC", ""));
        TextView hint = labelView("提示：无需先在微信小程序连接插座；若小程序/其他手机正连着插座，请先退出或断开，否则 BLE 会连不上。");
        hint.setTextColor(Color.rgb(150, 85, 20));
        root.addView(hint, lp(0, 6));
        addNumberField(root, "SWITCH_INDEX", NUMERIC_FIELDS[5][1], cfg.getOrDefault("SWITCH_INDEX", "0"));
        addTextField(root, "PRODUCT_TYPE", NUMERIC_FIELDS[6][1], cfg.getOrDefault("PRODUCT_TYPE", "4951"));
        addNumberField(root, "BLE_TIMEOUT", NUMERIC_FIELDS[7][1], cfg.getOrDefault("BLE_TIMEOUT", "40"));

        Button save = button("保存设置（立即生效）", Color.rgb(26, 115, 232));
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (saveSettings(true)) Toast.makeText(MainActivity.this, "设置已保存", Toast.LENGTH_SHORT).show();
            }
        });
        root.addView(save, lp(0, 10));

        addSection(root, "手动控制插座");
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(bleButton("打开插座", Color.rgb(220, 62, 62), "on"), wlp(1, 0, 0, 6));
        row1.addView(bleButton("关闭插座", Color.rgb(60, 150, 90), "off"), wlp(1, 6, 0, 0));
        root.addView(row1, lp(0, 4));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(bleButton("全部打开", Color.rgb(150, 95, 190), "all_on"), wlp(1, 0, 0, 6));
        row2.addView(bleButton("全部关闭", Color.rgb(110, 120, 135), "all_off"), wlp(1, 6, 0, 0));
        root.addView(row2, lp(0, 4));

        resultView = new TextView(this);
        resultView.setTextSize(13);
        resultView.setTextColor(Color.rgb(30, 40, 50));
        resultView.setBackgroundColor(Color.rgb(246, 247, 249));
        resultView.setPadding(dp(12), dp(10), dp(12), dp(10));
        resultView.setText("点击下方按钮控制插座，或先点「保存设置」。");
        root.addView(resultView, lp(0, 10));

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        Button refresh = button("刷新状态", Color.rgb(80, 95, 120));
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { refreshStatus(); }
        });
        Button logs = button("查看 BLE 日志", Color.rgb(80, 95, 120));
        logs.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String s = readFile(new File(getFilesDir(), "debug.log"));
                resultView.setText(s.isEmpty() ? "暂无 BLE 日志" : tail(s, 20));
            }
        });
        row3.addView(refresh, wlp(1, 0, 0, 6));
        row3.addView(logs, wlp(1, 6, 0, 0));
        root.addView(row3, lp(0, 4));
    }

    private void addSection(LinearLayout parent, String title) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(15);
        tv.setTextColor(Color.rgb(26, 86, 160));
        tv.setPadding(dp(2), dp(12), dp(2), dp(6));
        parent.addView(tv, lp(0, 0));
    }

    private void addNumberField(LinearLayout parent, final String key, String label, String def) {
        TextView tv = labelView(label);
        parent.addView(tv, lp(0, 4));
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setText(def);
        et.setSingleLine(true);
        et.setBackgroundColor(Color.rgb(248, 250, 253));
        parent.addView(et, lp(0, 8));
        fields.put(key, et);
    }

    private void addTextField(LinearLayout parent, String key, String label, String def) {
        TextView tv = labelView(label);
        parent.addView(tv, lp(0, 4));
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setText(def);
        et.setSingleLine(true);
        et.setBackgroundColor(Color.rgb(248, 250, 253));
        parent.addView(et, lp(0, 8));
        fields.put(key, et);
    }

    private void addBoolField(LinearLayout parent, String key, String label, boolean checked) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setChecked(checked);
        cb.setTextColor(Color.rgb(35, 45, 60));
        parent.addView(cb, lp(0, 4));
        fields.put(key, cb);
    }

    private TextView labelView(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTextColor(Color.rgb(70, 80, 95));
        return tv;
    }

    private Button button(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(14);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(6));
        b.setBackground(gd);
        return b;
    }

    private Button bleButton(String text, int color, final String action) {
        Button b = button(text, color);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (runningAction != null) {
                    Toast.makeText(MainActivity.this, "正在执行 " + runningAction + "，请稍候", Toast.LENGTH_SHORT).show();
                    return;
                }
                runBle(action);
            }
        });
        return b;
    }

    private LinearLayout.LayoutParams lp(int w, int topMargin) {
        return lp(w, topMargin, 0, 0);
    }

    private LinearLayout.LayoutParams lp(int w, int left, int top, int right) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                w == 0 ? LinearLayout.LayoutParams.MATCH_PARENT : w,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        p.setMargins(left, top, right, 0);
        return p;
    }

    private LinearLayout.LayoutParams wlp(float weight, int left, int top, int right) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, weight);
        p.setMargins(left, top, right, 0);
        return p;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private Map<String, String> loadSettings() {
        Map<String, String> cfg = defaults();
        File f = new File(getFilesDir(), SETTINGS_FILE);
        if (!f.exists()) return cfg;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                cfg.put(line.substring(0, eq).trim().toUpperCase(Locale.US), line.substring(eq + 1).trim());
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) try { br.close(); } catch (Throwable ignored) {}
        }
        return cfg;
    }

    private static Map<String, String> defaults() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("ENABLE", "true");
        m.put("LOW_THRESHOLD", "20");
        m.put("HIGH_THRESHOLD", "90");
        m.put("AUTO_OFF", "true");
        m.put("IGNORE_WHEN_PLUGGED", "true");
        m.put("CHARGED_PLUGGED_THRESHOLD", "95");
        m.put("BATTERY_SOURCE", "auto");
        m.put("CHECK_INTERVAL", "60");
        m.put("MIN_ACTION_INTERVAL", "300");
        m.put("MATCH_ANY_SOCKET", "false");
        m.put("DEVICE_IDS", "5859");
        m.put("MAC_SUFFIXES", "");
        m.put("DIRECT_MAC", "");
        m.put("PRODUCT_TYPE", "4951");
        m.put("SWITCH_INDEX", "0");
        m.put("BLE_TIMEOUT", "40");
        return m;
    }

    private String valueOf(String key) {
        Object o = fields.get(key);
        if (o instanceof CheckBox) return ((CheckBox) o).isChecked() ? "true" : "false";
        if (o instanceof EditText) return ((EditText) o).getText().toString().trim();
        return "";
    }

    private int intOf(String key, int fallback) {
        try { return Integer.parseInt(valueOf(key)); } catch (Throwable t) { return fallback; }
    }

    private boolean saveSettings(boolean validate) {
        Map<String, String> cfg = new LinkedHashMap<>(defaults());
        for (Map.Entry<String, Object> e : fields.entrySet()) {
            cfg.put(e.getKey(), valueOf(e.getKey()));
        }
        if (validate) {
            for (String[] f : NUMERIC_FIELDS) {
                String key = f[0];
                try {
                    int v = Integer.parseInt(cfg.getOrDefault(key, f[2]));
                    if (key.endsWith("_THRESHOLD") && (v < 0 || v > 100)) {
                        Toast.makeText(this, key + " 必须在 0~100 之间", Toast.LENGTH_LONG).show();
                        return false;
                    }
                    if (!key.endsWith("_THRESHOLD") && v <= 0) {
                        Toast.makeText(this, key + " 必须大于 0", Toast.LENGTH_LONG).show();
                        return false;
                    }
                } catch (NumberFormatException e) {
                    Toast.makeText(this, key + " 必须是数字", Toast.LENGTH_LONG).show();
                    return false;
                }
            }
            String ids = cfg.getOrDefault("DEVICE_IDS", "").trim();
            String match = cfg.getOrDefault("MAC_SUFFIXES", "").trim();
            if (!ids.isEmpty()) {
                for (String part : ids.split("[,;\\s]+")) {
                    if (!part.matches("\\d{1,4}")) {
                        Toast.makeText(this, "设备 ID 必须是 1~4 位数字，如 5859", Toast.LENGTH_LONG).show();
                        return false;
                    }
                }
            } else if (!"true".equalsIgnoreCase(cfg.getOrDefault("MATCH_ANY_SOCKET", "false"))
                    && TextUtils.isEmpty(match)) {
                Toast.makeText(this, "请填写小程序设备 ID、MAC 尾号，或勾选自动发现", Toast.LENGTH_LONG).show();
                return false;
            }
            String dm = cfg.getOrDefault("DIRECT_MAC", "").trim();
            if (!dm.isEmpty() && !"NONE".equalsIgnoreCase(dm)
                    && !dm.replace(":", "").replace("-", "").matches("(?i)[0-9a-f]{12}")) {
                Toast.makeText(this, "直连 MAC 格式应为 03:65:EC:FE:43:6A，或留空/NONE", Toast.LENGTH_LONG).show();
                return false;
            }
        }
        if (!cfg.getOrDefault("DEVICE_IDS", "").trim().isEmpty()) cfg.put("MATCH_ANY_SOCKET", "false");
        StringBuilder sb = new StringBuilder();
        sb.append("# Auto Charger settings (managed by app UI)\n");
        for (Map.Entry<String, String> e : cfg.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        try {
            FileOutputStream fos = new FileOutputStream(new File(getFilesDir(), SETTINGS_FILE), false);
            fos.write(sb.toString().getBytes("UTF-8"));
            fos.flush();
            fos.close();
        } catch (Throwable t) {
            if (validate) Toast.makeText(this, "保存失败: " + t, Toast.LENGTH_LONG).show();
            return false;
        }
        // Best-effort mirror to the legacy root config; daemon prefers app settings.conf.
        try {
            Runtime.getRuntime().exec(new String[]{
                    "su", "-c", "cp -f " + new File(getFilesDir(), SETTINGS_FILE).getAbsolutePath()
                    + " /data/adb/auto_charger.conf"
            });
        } catch (Throwable ignored) {}
        return true;
    }

    private void runBle(final String action) {
        if (!saveSettings(false)) {
            Toast.makeText(this, "配置保存失败", Toast.LENGTH_SHORT).show();
            return;
        }
        String ids = valueOf("DEVICE_IDS").replace(',', ' ').replace(';', ' ').trim();
        String match = !ids.isEmpty() ? "NONE" : (
                "true".equalsIgnoreCase(valueOf("MATCH_ANY_SOCKET"))
                        ? "ANY" : valueOf("MAC_SUFFIXES").replace(',', ' ').replace(';', ' ').toUpperCase(Locale.US));
        File dir = getFilesDir();
        new File(dir, "ble_result").delete();
        new File(dir, "debug.log").delete();

        Intent i = new Intent(this, BleService.class);
        i.putExtra("action", action);
        i.putExtra("match", match);
        i.putExtra("deviceIds", ids);
        i.putExtra("switch", intOf("SWITCH_INDEX", 0));
        i.putExtra("productType", valueOf("PRODUCT_TYPE"));
        i.putExtra("directMac", valueOf("DIRECT_MAC"));
        try {
            startForegroundService(i);
        } catch (Throwable t) {
            startService(i);
        }
        runningAction = action;
        pollTicks = 0;
        resultView.setText("正在执行 " + action + "，扫描插座中…");
        pollResult();
    }

    private void pollResult() {
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                pollTicks++;
                File result = new File(getFilesDir(), "ble_result");
                if (result.exists() && result.length() > 0) {
                    String s = readFile(result);
                    if (!"RUNNING".equals(s.trim())) {
                        resultView.setText(formatResult(s));
                        refreshStatus();
                        runningAction = null;
                        return;
                    }
                }
                if (pollTicks < MAX_POLL_SECONDS) {
                    pollResult();
                } else {
                    resultView.setText("BLE 超时，日志：\n" + tail(readFile(new File(getFilesDir(), "debug.log")), 12));
                    runningAction = null;
                }
            }
        }, 1000);
    }

    private void refreshStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("电量 ").append(batteryLevel()).append("%  ");
        sb.append(isPlugged() ? "已插充电器" : "未插电").append("   ");
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter ba = bm == null ? null : bm.getAdapter();
        sb.append("蓝牙 ").append(ba != null && ba.isEnabled() ? "已开启" : "未开启");
        statusView.setText(sb.toString());
    }

    private int batteryLevel() {
        try {
            Intent sticky = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky != null) return sticky.getIntExtra("level", -1);
        } catch (Throwable ignored) {}
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream("/sys/class/power_supply/battery/capacity")));
            String s = br.readLine();
            br.close();
            return Integer.parseInt(s.trim());
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean isPlugged() {
        String[] paths = {
                "/sys/class/power_supply/ac/online",
                "/sys/class/power_supply/usb/online",
                "/sys/class/power_supply/wireless/online"
        };
        for (String p : paths) {
            try {
                BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(p)));
                String s = br.readLine();
                br.close();
                if ("1".equals(s == null ? "" : s.trim())) return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static String formatResult(String raw) {
        String[] lines = raw.split("\n");
        List<String> keep = new ArrayList<>();
        for (String l : lines) {
            if (l.startsWith("OK") || l.startsWith("ERR:")) keep.add(l);
            else if (l.startsWith("I ") || l.startsWith("E ") || l.startsWith("W ")) keep.add(l);
        }
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < keep.size() && k < 16; k++) {
            sb.append(keep.get(k)).append('\n');
        }
        return sb.toString().trim();
    }

    private static String tail(String text, int lines) {
        String[] arr = text.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, arr.length - lines); i < arr.length; i++) {
            sb.append(arr[i]).append('\n');
        }
        return sb.toString().trim();
    }

    private static String readFile(File f) {
        StringBuilder sb = new StringBuilder();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        } catch (Throwable ignored) {
        } finally {
            if (br != null) try { br.close(); } catch (Throwable ignored) {}
        }
        return sb.toString();
    }
}
