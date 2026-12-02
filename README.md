# DeskRadar-IoT

基于 **STM32F103C8T6 + HLK-LD2410B 毫米波雷达 + FreeRTOS** 的桌面人体存在检测与安防监测节点。本地通过 OLED 显示目标距离与三级告警状态，并通过 ESP-01S 将属性数据经 MQTT 上报至中国移动 OneNET 平台。

![实机运行演示](docs/images/hardware-demo.jpg)

*自制 `Radar_BaseBoard` 扩展底板实机运行照片（探测到 50 cm 处目标并触发 `! INTRUSION !` 本地告警与 PC13 指示灯）。*

## 功能概述

- **雷达串口 DMA 接收**：`USART2`（256000 bps）采用 `DMA + IDLE` 空闲中断接收，关闭半传输中断防半包截断，并在错误回调中恢复 `ORE` 溢出异常；解析器同时兼容普通模式（0x02）与工程模式（0x01）数据帧。
- **积分消抖判定**：对有效目标状态（`0x01 ~ 0x03`）做累加与衰减滤波，划分 `SAFE`、`LOCKING`、`INTRUSION` 三级状态，抑制单帧杂波误报。
- **本地显示与指示**：通过硬件 `I2C1`（400 kHz，100 ms 超时保护）刷新 SSD1306 128×64 OLED；确认入侵时拉低 `PC13` 点亮板载告警灯。
- **MQTT 属性上报**：通过 ESP-01S 的 `AT+MQTTPUBRAW` 定长透传机制上报 `distance`、`status`、`alarm` 物模型属性；常规周期 1 s，首次进入告警态时 50 ms 内立即触发上报。
- **多任务独立看门狗**：启用 `IWDG`（LSI 128 分频，标称约 8 s 超时），汇总显示任务与云端任务心跳后统一喂狗，避免高优先级任务单独喂狗掩盖低优先级阻塞。

## 系统结构

```mermaid
flowchart LR
    Radar["LD2410B 雷达"] -->|"USART2 / DMA + IDLE"| Parse["协议解析"]
    Parse --> Data["g_radar_data"]
    Data --> RadarTask["RadarTask：积分消抖 + 联合喂狗"]
    RadarTask -->|"radarQueue (16)"| DisplayTask["DisplayTask"]
    DisplayTask --> OLED["SSD1306 OLED / I2C1"]
    DisplayTask --> LED["PC13 告警灯"]
    Data --> CloudTask["CloudTask：周期 / 即时上报"]
    RadarTask -.->|"g_sec_level / g_need_instant_post"| CloudTask
    CloudTask -->|"USART1 / AT 指令"| ESP["ESP-01S"]
    ESP -->|"Wi-Fi / MQTT"| OneNET["OneNET"]
```

| 任务 | 优先级 | 栈大小 | 职责 |
| --- | --- | --- | --- |
| `RadarTask` | `osPriorityNormal` | 512 B | 20 ms 轮询新帧标志，执行积分消抖并写入消息队列；汇总各任务心跳刷新 `IWDG` |
| `DisplayTask` | `osPriorityBelowNormal` | 512 B | 阻塞等待 `radarQueue`（超时 500 ms），刷新 OLED 与 `PC13` 输出并更新显示心跳 |
| `CloudTask` | `osPriorityLow` | 1024 B | 执行 Wi-Fi / MQTT 初始化，按 1 s 周期（20 × 50 ms）或紧急告警标志上报 OneNET |

## 硬件与引脚分配

扩展底板由 Type-C `5 V` 供电：LD2410B 直接接入 `5 V`（工作电流 > 200 mA），ESP-01S 与 OLED 由板载独立 `AMS1117-3.3`（`3V3_WIFI`）供电，避免 Wi-Fi 射频发射峰值电流拉低主控电源。

| 模块 | STM32 引脚 | 连接目标 / 说明 |
| --- | --- | --- |
| ESP-01S | `PA9` / `USART1_TX` | ESP-01S `RXD`（115200，8N1） |
| ESP-01S | `PA10` / `USART1_RX` | ESP-01S `TXD` |
| LD2410B | `PA2` / `USART2_TX` | 雷达 `UART_Rx`（256000，8N1） |
| LD2410B | `PA3` / `USART2_RX` | 雷达 `UART_Tx`（`DMA1_Channel6`） |
| OLED | `PB6` / `I2C1_SCL` | SSD1306 `SCL`（400 kHz，从机地址 `0x78`） |
| OLED | `PB7` / `I2C1_SDA` | SSD1306 `SDA` |
| 调试串口 | `PB10` / `USART3_TX` | USB-TTL `RX`，重定向 `printf`（115200，8N1） |
| 调试串口 | `PB11` / `USART3_RX` | USB-TTL `TX`（可选） |
| 告警灯 | `PC13` | 低电平点亮，确认入侵时拉低 |
| 下载口 | `PA13` / `PA14` | `SWDIO` / `SWCLK` |

## 本地状态判定

状态机位于 [Core/Src/freertos.c](Core/Src/freertos.c) 的 `StartRadarTask()` 中，每收到一帧有效雷达数据更新一次计数：

1. 原始状态 `1 <= raw_state <= 3`（运动、静止或运动+静止目标）时，`hit_count` 加 1，上限为 15。
2. 其余状态时，`hit_count` 减 1，下限为 0。
3. 安防等级映射：

| `hit_count` | 状态枚举 | OLED 显示 | `PC13` 电平 |
| --- | --- | --- | --- |
| `0` | `SEC_SAFE` | `Status: SAFE` | 高电平（灭） |
| `1 ~ 4` | `SEC_SUSPECT` | `Status: LOCKING` | 高电平（灭） |
| `5 ~ 15` | `SEC_ALERT` | `! INTRUSION !` | 低电平（亮） |

## OneNET 配置与数据格式

网络驱动位于 [Core/Src/esp01s.c](Core/Src/esp01s.c)，敏感凭据通过本地私有头文件管理，不纳入 Git 版本控制。

### 凭据配置步骤

1. 为 ESP-01S 烧录支持 `AT+MQTTUSERCFG`、`AT+MQTTCONN`、`AT+MQTTPUBRAW` 的 AT 固件。
2. 将 [Core/Inc/secret_config.example.h](Core/Inc/secret_config.example.h) 复制为 `Core/Inc/secret_config.h`（已在 `.gitignore` 中排除）：
   ```bash
   cp Core/Inc/secret_config.example.h Core/Inc/secret_config.h
   ```
3. 在 `Core/Inc/secret_config.h` 中填入自己的 2.4 GHz Wi-Fi 名称密码，以及 OneNET 设备名、产品 ID 和计算的鉴权 Token。

发布主题格式（`mqtts.heclouds.com:1883`）：

```text
$sys/<ONENET_PROD_ID>/<ONENET_DEV_NAME>/thing/property/post
```

### 物模型属性

| 标识符 | 类型 / 取值 | 说明 |
| --- | --- | --- |
| `distance` | 整数（cm） | 雷达综合探测距离 `detect_dist` |
| `status` | `0 / 1 / 2 / 3` | LD2410B 原始状态：无人 / 运动 / 静止 / 运动与静止 |
| `alarm` | `0 / 1` | 本地消抖确认 `SEC_ALERT` 时为 `1`，安全或疑似状态为 `0` |

示例报文：

```json
{
  "id": "1",
  "version": "1.0",
  "params": {
    "distance": { "value": 50 },
    "status": { "value": 3 },
    "alarm": { "value": 1 }
  }
}
```

## 构建与烧录

### 环境要求

- STM32CubeMX 6.17.0（STM32Cube FW_F1 V1.8.7）
- CMake ≥ 3.22 + Ninja
- GNU Arm Embedded Toolchain（`arm-none-eabi-gcc` 11+）
- STM32CubeProgrammer 或 OpenOCD + ST-Link

### 构建步骤

仓库默认忽略 CubeMX 生成的 `cmake/` 工具链辅助目录。首次克隆后：

1. 按上节创建 `Core/Inc/secret_config.h`。
2. 使用 STM32CubeMX 打开 [DeskRadar-IoT.ioc](DeskRadar-IoT.ioc) 生成 CMake 构建脚本（或补齐本地 `cmake/` 目录），并确认 [CMakePresets.json](CMakePresets.json) 中的 Ninja 路径与本机一致。
3. 在工程根目录编译：

```bash
cmake --preset Debug
cmake --build --preset Debug
```

生成的固件位于 `build/Debug/DeskRadar-IoT.elf`，通过 ST-Link SWD 接口烧录并复位即可运行。

## 目录结构

```text
DeskRadar-IoT/
├── Core/
│   ├── Inc/
│   │   ├── secret_config.example.h  # Wi-Fi 与 OneNET 凭据宏模板
│   │   ├── radar.h                  # LD2410B 数据结构与接口
│   │   ├── esp01s.h                 # ESP-01S 联网与上报接口
│   │   └── oled.h                   # SSD1306 显示接口
│   └── Src/
│       ├── main.c                   # 时钟、外设初始化与内核启动
│       ├── freertos.c               # 三任务调度、积分消抖与联合喂狗
│       ├── radar.c                  # USART2 DMA+IDLE 接收与帧解析
│       ├── esp01s.c                 # MQTT AT 连接与定长透传上报
│       ├── oled.c / font.c          # SSD1306 驱动与字库
│       └── iwdg.c / usart.c / i2c.c # 独立看门狗与总线配置
├── docs/images/
│   └── hardware-demo.jpg            # 扩展底板实机运行照片
├── Drivers/                         # CMSIS 与 STM32F1xx HAL 驱动
├── Middlewares/Third_Party/         # FreeRTOS 内核与 CMSIS-RTOS2 封装
├── DeskRadar-IoT.ioc                # STM32CubeMX 工程文件
└── CMakeLists.txt                   # CMake 构建入口
```

## 实机测试与已知限制

- **串口接收稳定性**：在 `256000` bps 下上板实测连续接收 `73,117` 字节，成功校验解包 `3,179` 帧（`73117 / 3179 = 23` 字节/帧），测试期间无丢字节与错包。
- **AT 联网状态检查**：`ESP01S_Init_Wifi()` 目前按固定延时顺序下发初始化指令后置位 `g_cloud_online`，未解析每一步的 `OK/ERROR` 回执或做掉线重连；单次上报时若 400 ms 内未收到 `>` 提示符会自动放弃本次发送。
- **单向数据流**：当前仅实现设备端属性上报，尚未接入云端下行命令（如远程布防 / 撤防控制）。
- **单步调试提示**：硬件已启用 `IWDG`，使用 ST-Link 断点暂停超过约 8 s 会触发看门狗复位。

## 第三方代码说明

- STM32 HAL / CMSIS 遵循 `Drivers/` 目录下的官方许可协议。
- FreeRTOS 遵循 [MIT License](Middlewares/Third_Party/FreeRTOS/Source/LICENSE)。
- `oled.c` / `font.c` 移植自波特律动（keysking）开源教程驱动（MIT License）。
