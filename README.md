# DeskRadar-IoT

基于 **STM32F103C8T6 + HLK-LD2410B（24GHz 毫米波雷达）+ AM312（热释电红外）+ FreeRTOS** 的桌面双鉴安防哨兵系统。设备端通过定制扩展底板 `Radar_BaseBoard_V2` 实现本地声光交互与双传感器融合判定，经 ESP-01S 连接自建 Mosquitto MQTT 服务器，与配套原生 Android 客户端 **DeskRadar 哨兵** 完成双向状态同步、远程布撤防与锁屏入侵推送。

![V2 扩展底板实机运行](docs/images/hardware-v2.jpg)

*自制 `Radar_BaseBoard_V2` 双层扩展底板上电实拍（默认进入 `[ MODE: DUAL ]` 双鉴模式与 `DISARMED` 撤防待机态；下方左侧为 LD2410B 毫米波雷达，右侧为 AM312 红外探头）。*

## 核心特性

- **毫米波 + 红外双鉴融合防误报**：未报警阶段要求 `LD2410B` 与 `AM312` 同时触发才允许置信度积分越过报警阈值，单雷达动静（如桌面风扇、窗帘摆动）会被封顶在 `LOCKING` 预锁定态，不误鸣警笛；确认闯入后切换为毫米波呼吸微动锁存，目标坐下静止不动导致红外归零时仍可持续保持告警。
- **双检测模式双端切换**：支持通过板载 `KEY_MODE` 按键或手机 App 分段开关在 **`[ MODE: DUAL ]`（抗干扰双鉴模式）** 与 **`[ MODE: RADAR ]`（高敏单雷达模式）** 之间双向实时切换，兼顾风扇环境防误报与高温/远距离探测需求。
- **离场延时布防与双向控制**：支持板载 `KEY_ARM` 按键与手机 App 远程指令双端控制，包含 `DISARMED`（撤防待机）、`ARMING`（10 s 非阻塞离场倒计时）、`ARMED`（正式警戒）三态流转。
- **无源蜂鸣器 PWM 多音调反馈**：利用 `TIM3_CH3` 硬件 PWM 驱动低电平触发无源蜂鸣器模块，非阻塞输出按键确认音（2000 Hz）、离场倒计时滴答音（1500 Hz，最后 3 s 自动倍速）及入侵高低双音警笛（2700 Hz / 1800 Hz 交替）；静音时输出高电平彻底关断驱动三极管，避免音圈直流发热。
- **双串口差异化接收**：`USART2`（256000 bps）采用 `DMA + IDLE` 空闲中断接收紧凑二进制雷达帧；`USART1`（115200 bps）采用单字节接收中断分拣 AT 发送提示符 `>` 与云端异步下发的 `ARM:1 / ARM:0` 文本指令，并在 `HAL_UART_ErrorCallback` 中自动恢复 `ORE` 溢出错误。
- **多任务联合看门狗**：启用 `IWDG`（约 8 s 超时），由 `RadarTask` 汇总 `DisplayTask` 与 `CloudTask` 心跳标志后统一喂狗，防止单一高优先级任务掩盖低优先级任务卡死。
- **配套原生 Android 守护端**：仓库内置 `android-app/` 源码，基于纯 Android SDK 实现轻量级 MQTT 3.1.1 TCP 客户端与前台常驻服务，支持实时距离遥测、一键布撤防、锁屏横幅通知及告警震动。

## 系统架构

```mermaid
flowchart LR
    Radar["LD2410B 毫米波"] -->|"USART2 / DMA + IDLE"| Parse["帧校验与解析"]
    PIR["AM312 红外"] -->|"PA4 GPIO"| RadarTask
    Keys["KEY_ARM / KEY_MODE"] -->|"PB1 / PB12 20ms消抖"| RadarTask
    Parse --> RadarTask["RadarTask：布防状态机 + 双鉴融合 + 联合喂狗"]
    RadarTask -->|"TIM3_CH3 PWM"| Buzzer["PB0 无源蜂鸣器"]
    RadarTask -->|"radarQueue (16)"| DisplayTask["DisplayTask"]
    DisplayTask -->|"I2C1 400kHz"| OLED["SSD1306 OLED"]
    DisplayTask --> LED["PC13 告警灯"]
    RadarTask -.->|"g_sec_level / g_arm_mode / g_need_instant_post"| CloudTask["CloudTask：1s周期 / 50ms抢占上报"]
    CloudTask <-->|"USART1 AT透传 + 单字节中断"| ESP["ESP-01S"]
    ESP <-->|"MQTT (status / cmd)"| Broker["自建 Mosquitto (ECS)"]
    Broker <-->|"前台常驻服务"| App["Android App (DeskRadar 哨兵)"]
```

| 任务 | 优先级 | 栈大小 | 核心职责 |
| --- | --- | --- | --- |
| `RadarTask` | `osPriorityNormal` | 512 B | 20 ms 周期扫描按键消抖、消费远程布撤防信箱、维护 10 s 离场倒计时、执行双鉴积分判定、更新 PWM 蜂鸣器频率，并汇总各任务心跳刷新 `IWDG` |
| `DisplayTask` | `osPriorityBelowNormal` | 512 B | 阻塞读取 `radarQueue`（500 ms 超时），按当前模式与布防状态渲染 OLED 界面、控制 `PC13` 指示灯并上报显示心跳 |
| `CloudTask` | `osPriorityLow` | 1024 B | 初始化 ESP-01S 连接 Wi-Fi 与 Mosquitto 并订阅 `deskradar/cmd`；默认 1 s 周期（20 × 50 ms）上报状态，状态跳变时 50 ms 内提前结束延时立即上报 |

## 硬件设计与引脚分配（Radar_BaseBoard_V2）

![V2 扩展底板原理图](docs/images/schematic-v2.jpg)

*`Radar_BaseBoard_V2` 原理图（注：`H3` 采用标准 `VCC - I/O - GND` 三线接口，引脚 `PB0` 复用为 `TIM3_CH3`，实机接入低电平触发无源蜂鸣器模块以支持 PWM 变调）。*

供电分区上，底板通过核心板 Type-C 引入 `5 V`（需使用 USB-A 转 Type-C 供电线）：`LD2410B` 直接由 `5 V` 供电；`ESP-01S`、`OLED` 与蜂鸣器由板载独立 `AMS1117-3.3`（`3V3_WIFI` 网络）供电，隔离 Wi-Fi 射频发射峰值电流；`AM312` 接入主控板干净 `3.3 V`（`VCC`）以降低模拟热释电前端电源纹波。

| 外设模块 | STM32 引脚 | 配置 / 连接说明 |
| --- | --- | --- |
| ESP-01S | `PA9` / `PA10` | `USART1_TX` / `USART1_RX`（115200，8N1，开启全局接收中断） |
| LD2410B 毫米波 | `PA2` / `PA3` | `USART2_TX` / `USART2_RX`（256000，8N1，`DMA1_Channel6` + `IDLE`） |
| AM312 红外 | `PA4` | `GPIO_Input`（`Pull-down`，检测到移动热源输出高电平） |
| 无源蜂鸣器模块 | `PB0` | `TIM3_CH3` PWM 输出（`PSC=71`, `1 MHz` 计数基准，`TIM_OCPOLARITY_LOW`） |
| `KEY_ARM` 布防键 | `PB1` | `GPIO_Input`（`Pull-up`，按下接地，本地切换布防 / 撤防） |
| `KEY_MODE` 模式键 | `PB12` | `GPIO_Input`（`Pull-up`，按下接地，切换 `DUAL` 双鉴 / `RADAR` 单雷达模式） |
| SSD1306 OLED | `PB6` / `PB7` | `I2C1_SCL` / `I2C1_SDA`（400 kHz，地址 `0x78`，100 ms 发送超时保护） |
| 板载指示灯 | `PC13` | `GPIO_Output`（确认 `SEC_ALERT` 入侵告警时拉低点亮） |
| 调试烧录口 | `PA13` / `PA14` | `SWDIO` / `SWCLK` |

## 布防与双鉴状态机

核心逻辑位于 [Core/Src/freertos.c](Core/Src/freertos.c) 的 `StartRadarTask()` 中：

1. **布防三态流转**：
   - `MODE_DISARMED (0)`：上电默认态，重置 `hit_count = 0` 且不触发声光或云端告警。
   - `MODE_ARMING (1)`：按下 `KEY_ARM` 或收到 `ARM:1` 后进入，通过 `osKernelGetTickCount() - arm_start_tick` 计算 10 s 非阻塞离场倒计时（天然免疫 32 位无符号滴答回绕），期间可随时响应撤防取消。
   - `MODE_ARMED (2)`：倒计时满 10 s 后正式进入警戒监控。
2. **双鉴积分判定（仅在 `MODE_ARMED` 下生效，每帧 100 ms 更新一次）**：
   - 当雷达存在有效目标（`1 <= raw_state <= 3`）时：
     - 若处于单雷达模式（`g_dual_mode == 0`）、或红外同步触发（`pir_val == 1`）、或已处于报警锁存态（`last_level == SEC_ALERT`），`hit_count` 递增至上限 `15`；
     - 若处于双鉴模式且未报警、仅有雷达单边触发（`pir_val == 0`），`hit_count` 被限制在 `3`（屏幕提示 `Checking PIR...`），拦截风扇与窗帘误报。
   - 当雷达无目标（`raw_state == 0`）时：`hit_count` 递减至 `0`，平滑退出告警。

| `hit_count` | 安防等级 | OLED 显示 | 蜂鸣器与 `PC13` 动作 |
| --- | --- | --- | --- |
| `0` | `SEC_SAFE (0)` | `Status: SAFE` | 静音，`PC13` 灭 |
| `1 ~ 4` | `SEC_SUSPECT (1)` | `Status: LOCKING`（双鉴下附 `Checking PIR...`） | 静音，`PC13` 灭 |
| `5 ~ 15` | `SEC_ALERT (2)` | `! INTRUSION !` + 实时距离 | 2700 Hz / 1800 Hz 双音警笛，`PC13` 亮，50 ms 立即上报 |

## MQTT 通信协议与凭据配置

服务端采用自建 `Mosquitto`（关闭匿名访问，启用账号密码鉴权）；单片机端网络代码位于 [Core/Src/esp01s.c](Core/Src/esp01s.c)，所有私密凭据均通过本地未跟踪头文件隔离。

### 1. 本地凭据配置

将模板 [Core/Inc/secret_config.example.h](Core/Inc/secret_config.example.h) 复制为 `Core/Inc/secret_config.h`（已被 `.gitignore` 忽略），填入实际参数：

```c
#define WIFI_SSID        "你的WiFi名称"
#define WIFI_PASSWORD    "你的WiFi密码"

#define MQTT_HOST        "你的MQTT服务器公网IP"
#define MQTT_PORT        1883
#define MQTT_CLIENT_ID   "DeskRadar_F103"
#define MQTT_USER        "MQTT用户名"
#define MQTT_PASSWORD    "MQTT密码"
```

### 2. 上下行 Topic 格式

- **上行状态主题**：`deskradar/status`（通过 `AT+MQTTPUBRAW` 等待 `>` 提示符后定长透传）
  ```json
  {"dist":58,"state":3,"alarm":2,"armed":2,"mode":1}
  ```
  - `dist`：雷达综合探测距离（cm）
  - `state`：LD2410B 原始目标状态（`0` 无人 / `1` 运动 / `2` 静止 / `3` 运动+静止）
  - `alarm`：安防等级（`0` 安全 / `1` 疑似锁定 / `2` 确认入侵告警）
  - `armed`：布防状态（`0` 撤防待机 / `1` 10s 离场倒计时 / `2` 正式布防）
  - `mode`：检测模式（`1` 抗干扰双鉴模式 / `0` 高敏单雷达模式）

- **下行控制主题**：`deskradar/cmd`
  - `ARM:1`：启动 10 s 离场布防（仅在 `DISARMED` 状态下生效）
  - `ARM:0`：立即撤防并消除声光告警（任意状态下均生效）
  - `MODE:1`：切换为抗干扰双鉴模式（`[ MODE: DUAL ]`）
  - `MODE:0`：切换为高敏单雷达模式（`[ MODE: RADAR ]`）

## Android 客户端（DeskRadar 哨兵）

配套手机端工程位于 [android-app/](android-app/)，无需引入第三方重型依赖库，直接基于 Android SDK 34 构建：

- **后台保活与断线重连**：通过 `RadarGuardService` 前台服务维持 TCP 长连接与 MQTT `PINGREQ` 心跳，网络波动自动重连。
- **高优先级告警通知**：检测到 `alarm == 2` 且处于布防态时弹出系统级悬浮横幅与锁屏通知，附带闹钟通道脉冲震动；通知栏直接提供 **「立即撤防 (ARM:0)」** 快捷按钮。
- **获取与构建方式**：可直接从仓库右侧 **GitHub Releases** 下载已签名安装包 `DeskRadar-Guard.apk` 安装体验；如需本地重新编译，详见 [android-app/README.md](android-app/README.md)，在 PowerShell 下执行 `.\android-app\build-apk.ps1` 即可。

## 构建与烧录

### 环境要求

- STM32CubeMX 6.17.0（STM32Cube FW_F1 V1.8.7）
- CMake ≥ 3.22 + Ninja
- GNU Arm Embedded Toolchain（`arm-none-eabi-gcc` 11+）
- STM32CubeProgrammer 或 OpenOCD + ST-Link

### 编译步骤

仓库默认忽略 CubeMX 生成的 `cmake/` 辅助目录。首次克隆后：

1. 按上文创建并填写 `Core/Inc/secret_config.h`。
2. 使用 STM32CubeMX 打开 [DeskRadar-IoT.ioc](DeskRadar-IoT.ioc) 点击 `GENERATE CODE` 生成本地 `cmake/` 构建脚本，并确认 [CMakePresets.json](CMakePresets.json) 工具链路径与本机一致。
3. 在工程根目录执行编译：

```bash
cmake --preset Debug
cmake --build --preset Debug
```

编译产物为 `build/Debug/DeskRadar-IoT.elf`，通过 ST-Link SWD 接口烧录复位即可运行。

## 目录结构

```text
DeskRadar-IoT/
├── Core/
│   ├── Inc/
│   │   ├── secret_config.example.h  # Wi-Fi 与 MQTT 凭据宏模板（脱敏）
│   │   ├── radar.h                  # LD2410B 数据帧结构与接口
│   │   ├── esp01s.h                 # ESP-01S 联网、订阅与上报接口
│   │   ├── oled.h                   # SSD1306 显示驱动接口
│   │   └── tim.h                    # TIM3_CH3 PWM 定时器头文件
│   └── Src/
│       ├── main.c                   # 时钟、外设初始化与内核启动
│       ├── freertos.c               # 三任务调度、双鉴状态机、按键消抖、PWM 音效与联合喂狗
│       ├── radar.c                  # USART2 DMA+IDLE 接收、帧解析与串口错误恢复
│       ├── esp01s.c                 # USART1 单字节中断分拣、MQTT 连接订阅与定长透传
│       ├── oled.c / font.c          # SSD1306 驱动与字库
│       └── tim.c / gpio.c / iwdg.c  # PWM、GPIO 与独立看门狗配置
├── android-app/                     # 配套原生 Android 客户端（DeskRadar 哨兵）
├── docs/images/
│   ├── hardware-v2.jpg              # Radar_BaseBoard_V2 实机运行照片
│   ├── schematic-v2.jpg             # Radar_BaseBoard_V2 原理图
│   └── hardware-demo.jpg            # 初代 V1 底板运行照片（归档保留）
├── Drivers/                         # CMSIS 与 STM32F1xx HAL 驱动
├── Middlewares/Third_Party/         # FreeRTOS 内核与 CMSIS-RTOS v2 封装
├── DeskRadar-IoT.ioc                # STM32CubeMX 工程配置文件
└── CMakeLists.txt                   # CMake 顶层构建配置
```

## 实机测试与已知物理边界

- **高速串口 DMA 稳定性**：在 `256000` bps 下实测连续接收 `73,117` 字节，完整校验解包 `3,179` 帧（`73117 / 3179 = 23` 字节/帧），无丢字节与错包。
- **双鉴传感器的物理权衡**：`AM312` 依赖人体与背景环境的温差且远红外无法穿透普通塑料外壳，有效触发距离约 `2 ~ 3 m`（短于毫米波雷达的 `5 ~ 6 m`），在夏季室温接近体表温度时灵敏度会下降；工程中通过 `KEY_MODE` 保留单毫米波模式作为高温与远距离场景的切换兜底。
- **雷达默认无人保持延时**：`LD2410B` 出厂默认“无人持续时间”为 `5 s`，若人在 10 s 倒计时末尾（如第 8~9 s）才离开防区，单雷达模式下余留状态可能跨过第 10 s 边界；可通过 `HLKRadarTool` 蓝牙工具将该参数调小至 `1 ~ 2 s` 并按桌面实际纵深收缩最远距离门。
- **AT 回执驱动快速联网与重连边界**：`ESP01S_Init_Wifi()` 基于串口中断行缓冲检测 `OK` 回执提前推进下一步（将冷启动联网耗时从固定 13.5 s 缩短至约 3 ~ 4 s），但尚未实现运行期 Wi-Fi 掉线自动重连；单次上报若 400 ms 内未收到 `>` 提示符会自动跳过以防污染 AT 解析器。
- **SWD 断点调试注意**：硬件已启用约 8 s 超时的 `IWDG`，单步调试暂停超时会触发看门狗复位。

## 第三方代码说明

- STM32 HAL / CMSIS 遵循 `Drivers/` 目录下的官方许可协议。
- FreeRTOS 遵循 [MIT License](Middlewares/Third_Party/FreeRTOS/Source/LICENSE)。
- `oled.c` / `font.c` 移植自波特律动（keysking）开源教程驱动（MIT License）。
