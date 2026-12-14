# DeskRadar 哨兵 · Android 控制与告警端

配套 `DeskRadar-IoT`（STM32F103C8T6 + LD2410B + ESP-01S + 自建 Mosquitto）的原生 Android 客户端，基于纯 Android SDK 编写，支持实时毫米波距离/目标特征展示、远程一键布防/撤防，以及后台常驻服务 + 系统级锁屏/顶部横幅入侵告警通知与强震动提醒。

## 1. 安装包位置

已签名安装包位于：
`android-app/app/build/outputs/apk/debug/DeskRadar-Guard.apk`

可通过微信文件传输助手、QQ 或数据线发送到 Android 8.0（API 26）及以上手机直接点击安装。

## 2. 首次使用与小米 HyperOS 通知设置建议

1. 打开 **DeskRadar 哨兵**（v1.1.0 极简界面），允许系统的**通知权限**请求。
2. 点击右上角 **「连接设置」** 弹出配置面板，填入：
   - **服务器 IP / 域名**：你的云服务器公网 IP
   - **端口**：`1883`
   - **MQTT 用户名**：`deskradar`
   - **MQTT 密码**：服务器 `/etc/mosquitto/passwd` 设置的密码
3. 点击 **「保存并启动守护」**（日常使用与演示时服务器 IP 与密码完全隐藏在弹窗内，主界面保持清爽无隐私泄露）。
4. 在「连接设置」弹窗内点击 **「测试弹窗震动」**：
   - 若小米澎湃 OS / MIUI 仅在下拉栏显示而未弹出顶部悬浮横幅，可长按该条通知 → 进入「入侵紧急告警通知」类别 → 开启 **允许悬浮通知** 与 **允许锁屏通知**。

## 3. 通信协议约定（与 STM32 端严格对齐）

- **上行状态订阅 Topic**：`deskradar/status`
  - 兼容基础格式：`{"dist":58,"state":3,"alarm":2}`
  - 兼容完整双向格式：`{"dist":58,"state":3,"alarm":2,"armed":2,"mode":1}`（`armed`: `0` 撤防待机、`1` 10秒离场倒计时、`2` 正式布防警戒；`alarm`: `0` 安全、`1` 双鉴核验预锁定、`2` 入侵告警；`mode`: `1` 抗干扰双鉴模式、`0` 高敏单雷达模式）
- **下行控制发布 Topic**：`deskradar/cmd`
  - 开启布防：纯文本 `ARM:1`
  - 解除撤防：纯文本 `ARM:0`
  - 切换检测模式：纯文本 `MODE:1`（双鉴模式）/ `MODE:0`（单雷达模式）
  - 通知横幅上亦内置 **「立即撤防」** 快捷按钮，无需解锁进 App 即可一键撤防。

## 4. 本地重新编译 APK

在 Windows PowerShell 中执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\android-app\build-apk.ps1
```
