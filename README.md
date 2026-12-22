# TEP 智能插座 · BLE 自动充电 Magisk 模块

当手机电量低于设定阈值时，通过蓝牙自动打开智能插座给充电器通电；电量达到高阈值后自动关闭。附带图形设置界面与命令行工具，适用于 Root（Magisk）环境。

> **设备说明**：本模块针对电商平台售卖的 **TEP 智能插座** 开发。该插座在「万物亿联」微信小程序中显示为 **「时控开关」**，硬件型号 `SZCJ01`，广播产品类型 `4951`。文中所有协议均来自对该设备 BLE 通信的实际分析与真机验证。

---

## 目录

- [功能特性](#功能特性)
- [工作原理](#工作原理)
- [BLE 协议记录](#ble-协议记录)
- [安装](#安装)
- [使用](#使用)
- [配置说明](#配置说明)
- [从源码构建](#从源码构建)
- [目录结构](#目录结构)
- [常见问题](#常见问题)
- [安全声明](#安全声明)
- [开源协议](#开源协议)

---

## 功能特性

- **电量阈值自动控制**：低电量（默认 20%）自动开插座，达到高电量（默认 90%）或插电且达 95% 时自动关
- **充电状态判断**：通过 sysfs + `dumpsys battery` 双路读取电量与插电状态，避免误触发
- **图形设置界面**：内置 companion APK「自动充电设置」，可视化修改阈值、设备 ID、直连 MAC，支持手动开/关/查询和日志查看
- **灵活的设备匹配**：
  - 按小程序显示的 4 位设备 ID 精确匹配（如 `5859`）
  - 按广播 MAC 尾号匹配
  - 自动发现任意同类插座
  - MAC 直连 + 自动记忆缓存（插座停止广播时仍可连接）
- **真实状态闭环校验**：控制帧发出后读取设备 `3005` 状态回包，状态不符直接报错，不虚报成功
- **国产 ROM 兼容**：自动处理 ColorOS/OHOS 等系统对后台进程冻结与组件禁用的行为
- **模块化构建**：纯 `javac` + Android SDK build-tools 即可编译，无 Gradle 依赖

---

## 工作原理

```
Magisk service.sh (root 守护进程)
        │ 每 CHECK_INTERVAL 秒读取电池电量
        │ 电量 <= LOW_THRESHOLD 且未插电 → 触发 ON
        │ 电量 >= HIGH_THRESHOLD 或插电且 >= 95% → 触发 OFF
        ▼
ble.sh (启动前台服务，传递配置参数)
        │ am start-foreground-service com.autocharger.ble/.BleService
        ▼
BleService (companion APK，持有真实 Android Context)
        │ 扫描广播 → 按设备 ID 匹配 → GATT 连接
        │ 订阅通知 → 5011 握手 → 5001 时间同步 → 3004 查询
        │ 发送 3007 00/01 切换常关/常开 → 解析 3005 状态回包
        ▼
TEP 智能插座 (SZCJ01) 继电器动作
```

为什么需要 companion APK：Android 12+ 上以 root 身份通过 `app_process` 启动的进程无法可靠获取 `BluetoothAdapter`；使用标准应用 Context + `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` 前台服务可稳定进行 BLE 扫描与 GATT 写入。

---

## BLE 协议记录

### 广播格式

- 广播公司 ID：`0x5749`
- 载荷结构：`[0x41] [MAC 6 字节倒序] [productId ASCII]`
- 实测样本：`41 6a43feec6503 535a434a3031`
  - 倒序 MAC：`03:65:EC:FE:43:6A`
  - productId ASCII：`SZCJ01`

### 小程序 4 位设备 ID 算法

微信小程序「设备列表」显示的 4 位 ID 由广播 MAC 末 4 位十六进制转十进制后取末 4 位得到：

```js
var r = parseInt("0x" + macAddr.slice(-4)) + "";
return r.length >= 5 ? r.slice(-4) : ("0000" + r).slice(-4);
```

示例：`6503` → `25859` → 显示 `5859`。

### 帧格式

明文帧，无校验和，长度为 `CMD + DATA` 的字节数：

```
FE 01 [LEN_HI] [LEN_LO] [CMD 2B] [DATA...]
```

BLE 服务 UUID 中包含 `9AF4`；写特征取 `write` 属性（最后一个匹配项，与小程序一致），通知特征取 `notify/indicate` 并写入 CCCD 使能通知。

### 命令序列

| 阶段 | 命令帧 | 说明 |
|---|---|---|
| 设备握手 | `FE0100025011` | 请求设备信息，设备回 `5012`（型号 `SZCJ01`、版本等） |
| 时间同步 | `FE01000F5001...` | `5001` + 14 字节 ASCII 时间 |
| 状态查询 | `FE0100023004` | 触发设备回 `3005` 状态包（TLV 格式） |
| **关闭继电器** | `FE010003300700` | **常关模式（本插座真正的关指令）** |
| **打开继电器** | `FE010003300701` | **常开模式（本插座真正的开指令）** |
| 多路插座控制 | `FE0100043221 [路号] [0/1]`、`FE0100033225 [0/1]` | 适用于 `WZHF09`/`NBE005` 等型号；`SZCJ01` 会忽略 |

> **关键结论**：对 `SZCJ01` / TEP 智能插座，真正改变继电器通断的是 `0x3007` 模式帧。真机交叉验证表明：在常开状态下发送 `3221`/`3225` 设备不做任何动作，只有 `3007 00`/`3007 01` 能使继电器真实吸合/释放。
>
> 控制帧发出后不再追加其他写帧，避免覆盖继电器状态；仅通过 `3005` 通知回包校验结果。

---

## 安装

1. 手机已安装 Magisk 并获取 Root 权限
2. 下载 [dist/auto_charger_ble_5859.zip](dist/auto_charger_ble_5859.zip)（或自行构建）
3. 在 Magisk → 模块 → 从本地安装，选择该 zip，重启
4. 重启后在应用列表打开 **「自动充电设置」**，确认设备 ID 为插座对应的 4 位数字（默认 `5859`），按需修改电量阈值并保存

> 卸载时配置会保留在 `/data/user/0/com.autocharger.ble/files/settings.conf`。

**在线更新**：`module.prop` 中已配置 `updateJson`，Magisk 会定期检查 [update.json](update.json)，有新版本时可在 Magisk 的模块页面直接点「更新」安装，无需手动刷 zip。更新记录见 [CHANGELOG.md](CHANGELOG.md)。

---

## 使用

### 图形界面

打开「自动充电设置」可以：

- 修改低电量/高电量阈值、自动关闭、插电忽略等策略
- 修改小程序设备 ID、直连 MAC（留空 = 自动使用记忆 MAC；填 `NONE` = 仅扫描）
- 直接点击「打开插座 / 关闭插座 / 查询状态」
- 查看 BLE 调试日志

### 命令行

```sh
M=/data/adb/modules/auto_charger_ble_5859/action.sh

$M on          # 打开插座
$M off         # 关闭插座
$M query       # 查询当前状态（读 3005 回包）
$M battery     # 查看手机电量与插电状态
$M status      # 查看模块运行状态
$M setlow 15   # 设置低电量阈值为 15%
$M sethigh 95  # 设置高电量阈值为 95%
$M set LOW_THRESHOLD 15   # 通用配置修改
```

调试日志：

```sh
cat /data/user/0/com.autocharger.ble/files/debug.log
tail -n 30 /data/adb/auto_charger/daemon.log
```

---

## 配置说明

配置文件优先读取应用内 `/data/user/0/com.autocharger.ble/files/settings.conf`（由 GUI 保存），不存在时回退到 `/data/adb/auto_charger.conf`。模板见 [config.template](config.template)。

| 键 | 默认值 | 说明 |
|---|---|---|
| `ENABLE` | `true` | 是否启用自动策略 |
| `LOW_THRESHOLD` | `20` | 低于/等于该电量且未插电时打开插座 |
| `HIGH_THRESHOLD` | `90` | 达到该电量时关闭插座 |
| `AUTO_OFF` | `true` | 是否自动关闭 |
| `IGNORE_WHEN_PLUGGED` | `true` | 已插着充电器时不重复打开 |
| `CHARGED_PLUGGED_THRESHOLD` | `95` | 插电状态下视为充满的电量 |
| `BATTERY_SOURCE` | `auto` | 电量来源：`auto` / `sysfs` / `dumpsys` |
| `CHECK_INTERVAL` | `60` | 轮询间隔（秒） |
| `MIN_ACTION_INTERVAL` | `300` | 两次 BLE 动作的最小间隔（秒） |
| `DEVICE_IDS` | `5859` | 小程序 4 位设备 ID，多个用逗号分隔 |
| `MATCH_ANY_SOCKET` | `false` | `DEVICE_IDS` 为空时自动匹配任意同类插座 |
| `MAC_SUFFIXES` | 空 | 兜底匹配：MAC 尾号白名单 |
| `DIRECT_MAC` | 空 | 指定直连 MAC；空 = 使用自动记忆 MAC；`NONE` = 仅扫描 |
| `PRODUCT_TYPE` | `4951` | 广播产品类型校验 |
| `SWITCH_INDEX` | `0` | 多路插座的通道号（本型号固定 0） |
| `BLE_TIMEOUT` | `40` | 单次 BLE 执行超时（秒） |

---

## 从源码构建

依赖：JDK 8+、Android SDK（含任意 `platforms/android-*` 与 `build-tools/*`）、`bash`、`python3`。

```sh
export ANDROID_HOME=/path/to/Android/Sdk   # 或 ANDROID_SDK_ROOT
bash build.sh
```

构建产物：

- `auto_charger.apk`：companion 应用（由 `javac` → D8 → `aapt2 link` → `zipalign` → `apksigner` 生成；签名密钥不存在时自动生成 `app/debug.keystore`）
- `dist/auto_charger_ble_5859.zip`：可直接刷入的 Magisk 模块包

---

## 目录结构

```
.
├── README.md
├── CHANGELOG.md         # 更新日志
├── LICENSE
├── module.prop          # Magisk 模块元数据（含在线更新地址）
├── update.json          # Magisk 在线更新清单
├── config.template      # 默认配置模板
├── install.sh           # Magisk 安装脚本
├── uninstall.sh         # 卸载脚本
├── service.sh           # root 电量守护进程
├── action.sh            # 命令行入口
├── ble.sh               # BLE 服务启动与结果等待
├── build.sh             # 一键构建 APK + Magisk zip
├── app/
│   ├── AndroidManifest.xml
│   └── src/com/autocharger/ble/
│       ├── BleService.java     # BLE 扫描、握手、控制、状态校验
│       └── MainActivity.java   # 图形设置界面
├── src/com/autocharger/Main.java  # 早期 app_process 方案（实验性，已弃用）
└── dist/auto_charger_ble_5859.zip # 预编译 Magisk 包
```

---

## 常见问题

**1. 操作前需要先用微信连接插座吗？**
不需要，反而应当**先退出微信里的「时控开关」小程序**。BLE 插座一般只允许一台设备同时连接，小程序占着连接时插座不再广播，也不接受本模块连接。

**2. 显示 `OK` 但插座没动作？**
v1.4 已加入 `3005` 状态回包校验，状态不符会直接返回 `ERR:8`。若仍无硬件动作，先执行 `$M query` 确认回包，再检查是否连到了同一台插座，以及 `DEVICE_IDS` 是否填写正确。

**3. ColorOS / 一加 / OPPO 上服务启动失败？**
`ble.sh` 每次执行前会 `am force-stop` 并重新 `pm enable` 应用与 `BleService` 组件。若仍失败，可手动打开「自动充电设置」在界面里点按钮执行。

**4. 换了一个插座怎么办？**
在设置界面把「小程序设备 ID」改成新插座的 4 位 ID，「直连 MAC」留空，保存后点一次查询/开关，模块会重新扫描并记忆新 MAC。

**5. 如何找到插座的 4 位设备 ID？**
用微信小程序「万物亿联」连接插座，设备列表中显示的 4 位数字即为 `DEVICE_IDS`；也可通过 `debug.log` 中 `sample#` 记录的广播 MAC 末 4 位十六进制转十进制取末 4 位计算。

---

## 安全声明

- 本模块需要 Magisk Root 权限，请仅安装在自己拥有并可控的设备上
- 自动通断市电插座涉及用电安全：请使用正规合格充电器与插座，勿连接无法自动断电或无人值守的高功率电器
- 本模块仅供个人自动化与通信协议学习研究使用，作者不对因使用本软件造成的设备损坏、电池异常或财产损失负责
- 仓库仅包含本模块自身代码与协议说明，不包含任何第三方小程序源码或闭源二进制

---

## 开源协议

[MIT](LICENSE) © beasu
