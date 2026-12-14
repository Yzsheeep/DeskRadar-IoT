/* USER CODE BEGIN Header */
/**
  ******************************************************************************
  * File Name          : freertos.c
  * Description        : Code for freertos applications
  ******************************************************************************
  * @attention
  *
  * Copyright (c) 2026 STMicroelectronics.
  * All rights reserved.
  *
  * This software is licensed under terms that can be found in the LICENSE file
  * in the root directory of this software component.
  * If no LICENSE file comes with this software, it is provided AS-IS.
  *
  ******************************************************************************
  */
/* USER CODE END Header */

/* Includes ------------------------------------------------------------------*/
#include "FreeRTOS.h"
#include "task.h"
#include "main.h"
#include "cmsis_os.h"

/* Private includes ----------------------------------------------------------*/
/* USER CODE BEGIN Includes */
#include <stdint.h>
#include <stdio.h>
#include "queue.h"
#include "oled.h"
#include "radar.h"
#include "esp01s.h"
#include "iwdg.h"
#include "tim.h"
/* USER CODE END Includes */

/* Private typedef -----------------------------------------------------------*/
/* USER CODE BEGIN PTD */

/* USER CODE END PTD */

/* Private define ------------------------------------------------------------*/
/* USER CODE BEGIN PD */

/* USER CODE END PD */

/* Private macro -------------------------------------------------------------*/
/* USER CODE BEGIN PM */

/* USER CODE END PM */

/* Private variables ---------------------------------------------------------*/
/* USER CODE BEGIN Variables */
typedef enum {
    SEC_SAFE = 0,
    SEC_SUSPECT,
    SEC_ALERT
} Security_Status_t;

typedef enum {
    MODE_DISARMED = 0,
    MODE_ARMING   = 1,
    MODE_ARMED    = 2
} Arm_Mode_t;

typedef struct {
    uint8_t raw_state;
    uint16_t dist;
    Security_Status_t sec_level;
    Arm_Mode_t arm_mode;
    uint8_t remain_sec;
    uint8_t pir_state;
} RadarData_t;

volatile uint8_t g_need_instant_post = 0;
volatile uint8_t g_hb_display = 0;
volatile uint8_t g_hb_cloud   = 0;
volatile Security_Status_t g_sec_level = SEC_SAFE;
volatile Arm_Mode_t g_arm_mode = MODE_DISARMED;
volatile uint8_t g_dual_mode = 1; // 1:抗干扰双鉴模式(默认), 0:高敏单雷达模式
/* USER CODE END Variables */
/* Definitions for RadarTask */
osThreadId_t RadarTaskHandle;
const osThreadAttr_t RadarTask_attributes = {
  .name = "RadarTask",
  .stack_size = 128 * 4,
  .priority = (osPriority_t) osPriorityNormal,
};
/* Definitions for DisplayTask */
osThreadId_t DisplayTaskHandle;
const osThreadAttr_t DisplayTask_attributes = {
  .name = "DisplayTask",
  .stack_size = 128 * 4,
  .priority = (osPriority_t) osPriorityBelowNormal,
};
/* Definitions for CloudTask */
osThreadId_t CloudTaskHandle;
const osThreadAttr_t CloudTask_attributes = {
  .name = "CloudTask",
  .stack_size = 256 * 4,
  .priority = (osPriority_t) osPriorityLow,
};
/* Definitions for radarQueue */
osMessageQueueId_t radarQueueHandle;
const osMessageQueueAttr_t radarQueue_attributes = {
  .name = "radarQueue"
};
/* Definitions for uartMutex */
osMutexId_t uartMutexHandle;
const osMutexAttr_t uartMutex_attributes = {
  .name = "uartMutex"
};
/* Definitions for testSem */
osSemaphoreId_t testSemHandle;
const osSemaphoreAttr_t testSem_attributes = {
  .name = "testSem"
};

/* Private function prototypes -----------------------------------------------*/
/* USER CODE BEGIN FunctionPrototypes */
static void Buzzer_Tone(uint16_t freq_hz)
{
  static uint16_t last_freq = 0;
  if (freq_hz == last_freq) return; // 频率没变就不重复写寄存器
  last_freq = freq_hz;

  if (freq_hz == 0)
  {
    __HAL_TIM_SET_COMPARE(&htim3, TIM_CHANNEL_3, 0); // Pulse = 0 -> 3.3V断电静音
    return;
  }

  uint16_t period = (uint16_t)(1000000U / freq_hz);         // 算出一个周期多少微秒
  __HAL_TIM_SET_AUTORELOAD(&htim3, period - 1);             // 改 ARR：改变音调高低
  __HAL_TIM_SET_COMPARE(&htim3, TIM_CHANNEL_3, period / 40); // 改 Pulse：对半开音量最大
}
/* USER CODE END FunctionPrototypes */

void StartRadarTask(void *argument);
void StartDisplayTask(void *argument);
void StartCloudTask(void *argument);

void MX_FREERTOS_Init(void); /* (MISRA C 2004 rule 8.1) */

/**
  * @brief  FreeRTOS initialization
  * @param  None
  * @retval None
  */
void MX_FREERTOS_Init(void) {
  /* USER CODE BEGIN Init */

  /* USER CODE END Init */
  /* Create the mutex(es) */
  /* creation of uartMutex */
  uartMutexHandle = osMutexNew(&uartMutex_attributes);

  /* USER CODE BEGIN RTOS_MUTEX */
  /* add mutexes, ... */
  /* USER CODE END RTOS_MUTEX */

  /* Create the semaphores(s) */
  /* creation of testSem */
  testSemHandle = osSemaphoreNew(1, 1, &testSem_attributes);

  /* USER CODE BEGIN RTOS_SEMAPHORES */
  /* add semaphores, ... */
  /* USER CODE END RTOS_SEMAPHORES */

  /* USER CODE BEGIN RTOS_TIMERS */
  /* start timers, add new ones, ... */
  /* USER CODE END RTOS_TIMERS */

  /* Create the queue(s) */
  /* creation of radarQueue */
  radarQueueHandle = osMessageQueueNew (16, sizeof(RadarData_t), &radarQueue_attributes);

  /* USER CODE BEGIN RTOS_QUEUES */
  /* add queues, ... */
  /* USER CODE END RTOS_QUEUES */

  /* Create the thread(s) */
  /* creation of RadarTask */
  RadarTaskHandle = osThreadNew(StartRadarTask, NULL, &RadarTask_attributes);

  /* creation of DisplayTask */
  DisplayTaskHandle = osThreadNew(StartDisplayTask, NULL, &DisplayTask_attributes);

  /* creation of CloudTask */
  CloudTaskHandle = osThreadNew(StartCloudTask, NULL, &CloudTask_attributes);

  /* USER CODE BEGIN RTOS_THREADS */
  /* add threads, ... */
  /* USER CODE END RTOS_THREADS */

  /* USER CODE BEGIN RTOS_EVENTS */
  /* add events, ... */
  /* USER CODE END RTOS_EVENTS */

}

/* USER CODE BEGIN Header_StartRadarTask */
/**
  * @brief  Function implementing the RadarTask thread.
  * @param  argument: Not used
  * @retval None
  */
/* USER CODE END Header_StartRadarTask */
void StartRadarTask(void *argument)
{
  /* USER CODE BEGIN StartRadarTask */
  RadarData_t send_data = {0};
  uint8_t hit_count = 0;
  Security_Status_t last_level = SEC_SAFE;
  uint32_t arm_start_tick = 0;
  Radar_Init();
  uint8_t beep_ticks = 5;                   // 短提示音倒数（5 × 20ms = 100ms 开机自检音）
  uint8_t key_arm_cnt = 0;                  // PB1 布防键消抖计数
  uint8_t key_mode_cnt = 0;                 // PB12 模式键消抖计数
  HAL_TIM_PWM_Start(&htim3, TIM_CHANNEL_3); // 启动 TIM3_CH3 硬件秒表
  /* Infinite loop */
  for(;;)
  {
        // 1. 右上按键 PB1 (KEY_ARM)：连续 2 次(20ms)低电平确认按下，切换布防/撤防
    if (HAL_GPIO_ReadPin(GPIOB, GPIO_PIN_1) == GPIO_PIN_RESET)
    {
      if (key_arm_cnt < 3) key_arm_cnt++;
      if (key_arm_cnt == 2)
      {
        if (g_arm_mode == MODE_DISARMED)
        {
          g_arm_mode = MODE_ARMING;
          arm_start_tick = osKernelGetTickCount();
        }
        else
        {
          g_arm_mode = MODE_DISARMED;
          hit_count = 0;
          last_level = SEC_SAFE;
          g_sec_level = SEC_SAFE;
        }
        g_need_instant_post = 1;
        beep_ticks = 5;
      }
    }
    else
    {
      key_arm_cnt = 0;
    }

        // 2. 右下按键 PB12 (KEY_MODE)：切换 抗干扰双鉴模式(1) / 高敏单雷达模式(0)
    if (HAL_GPIO_ReadPin(GPIOB, GPIO_PIN_12) == GPIO_PIN_RESET)
    {
      if (key_mode_cnt < 3) key_mode_cnt++;
      if (key_mode_cnt == 2)
      {
        if (g_dual_mode == 0) g_dual_mode = 1;
        else g_dual_mode = 0;
        g_need_instant_post = 1;
        beep_ticks = 3;
      }
    }
    else
    {
      key_mode_cnt = 0;
    }
    if (g_remote_arm_cmd != -1)        //-1 代表信箱为空
    {
      int8_t cmd = g_remote_arm_cmd;
      g_remote_arm_cmd = -1; 

      if (cmd == 1 && g_arm_mode == MODE_DISARMED)
      {
        g_arm_mode = MODE_ARMING;
        arm_start_tick = osKernelGetTickCount();
        g_need_instant_post = 1;
        beep_ticks = 5;
      }
      else if (cmd == 0)
      {
        g_arm_mode = MODE_DISARMED;
        hit_count = 0;
        g_sec_level = SEC_SAFE;
        g_need_instant_post = 1;
        beep_ticks = 5;
        last_level = SEC_SAFE;
      }
    }

    if (g_remote_mode_cmd != -1)
    {
      int8_t mcmd = g_remote_mode_cmd;
      g_remote_mode_cmd = -1;
      if (mcmd == 1) g_dual_mode = 1;
      else g_dual_mode = 0;
      g_need_instant_post = 1;
      beep_ticks = 3;
    }

    if (g_arm_mode == MODE_ARMING)
    {
      uint32_t elapsed = osKernelGetTickCount() - arm_start_tick;
      if (elapsed >= 10000)
      {
        g_arm_mode = MODE_ARMED;
        hit_count = 0;
        g_need_instant_post = 1;
      }
      else
      {
        send_data.remain_sec = (uint8_t)((10000 - elapsed + 999) / 1000);
      }
    }
      if (frame_updated == 1)
    {
      frame_updated = 0;

      uint8_t pir_val = 0;
      if (HAL_GPIO_ReadPin(GPIOA, GPIO_PIN_4) == GPIO_PIN_SET)
      {
        pir_val = 1;
      }

      send_data.raw_state = g_radar_data.status;
      send_data.dist = g_radar_data.detect_dist;
      send_data.arm_mode = g_arm_mode;
      send_data.pir_state = pir_val;

      if (g_arm_mode == MODE_ARMED)
      {
        if (send_data.raw_state >= 1 && send_data.raw_state <= 3)
        {
          // 单雷达模式(g_dual_mode==0)直接放行；双鉴模式(1)未报警时需红外同时为1
          if (g_dual_mode == 0 || pir_val == 1 || last_level == SEC_ALERT)
          {
            if (hit_count < 15) hit_count++;
          }
          else
          {
            if (hit_count < 3) hit_count++;
            else if (hit_count > 3) hit_count--;
          }
        }
        else
        {
          if (hit_count > 0) hit_count--;
        }

        if (hit_count >= 5)
        {
          send_data.sec_level = SEC_ALERT;
          if (last_level != SEC_ALERT)
          {
            g_need_instant_post = 1;
          }
        }
        else if (hit_count > 0)
        {
          send_data.sec_level = SEC_SUSPECT;
        }
        else
        {
          send_data.sec_level = SEC_SAFE;
        }

        last_level = send_data.sec_level;
        g_sec_level = send_data.sec_level;
      }
      else
      {
        hit_count = 0;
        last_level = SEC_SAFE;
        send_data.sec_level = SEC_SAFE;
        g_sec_level = SEC_SAFE;
      }

      osMessageQueuePut(radarQueueHandle, &send_data, 0, 0);
    }

    // 联网初始化阶段仅检查显示任务，联网完成后汇总显示与云端任务心跳统一喂狗
    if (g_hb_display == 1 && (!g_cloud_online || g_hb_cloud == 1))
    {
      g_hb_display = 0;
      g_hb_cloud = 0;
      HAL_IWDG_Refresh(&hiwdg);
    }
        // 蜂鸣器非阻塞音效（短提示音 > 入侵双音警笛 > 10秒倒计时滴答 > 平时静音）
    if (beep_ticks > 0)
    {
      beep_ticks--;
      Buzzer_Tone(2000);
    }
    else if (g_arm_mode == MODE_ARMED && g_sec_level == SEC_ALERT)
    {
      if (((osKernelGetTickCount() / 250) % 2) == 0)
      {
        Buzzer_Tone(2700); // 前 250ms 高音 "滴"
      }
      else
      {
        Buzzer_Tone(1800); // 后 250ms 低音 "嘟"
      }
    }
    else if (g_arm_mode == MODE_ARMING)
    {
      uint32_t elapsed = osKernelGetTickCount() - arm_start_tick;
      uint32_t step_ms = 1000;
      if (elapsed >= 7000)
      {
        step_ms = 500; // 最后 3 秒倒计时加快成 0.5 秒一响
      }
      if ((elapsed % step_ms) < 80)
      {
        Buzzer_Tone(1500);
      }
      else
      {
        Buzzer_Tone(0);
      }
    }
    else
    {
      Buzzer_Tone(0);
    }

    osDelay(20);
  }
  /* USER CODE END StartRadarTask */
}

/* USER CODE BEGIN Header_StartDisplayTask */
/**
* @brief Function implementing the DisplayTask thread.
* @param argument: Not used
* @retval None
*/
/* USER CODE END Header_StartDisplayTask */
void StartDisplayTask(void *argument)
{
  /* USER CODE BEGIN StartDisplayTask */
  RadarData_t recv_data = {0};
  char disp_buf[32];
  osStatus_t status;

  OLED_NewFrame();
  OLED_PrintString(0, 0, "[ SEC SYSTEM ]", &font16x16, OLED_COLOR_NORMAL);
  OLED_PrintString(0, 16, "Arming System...", &font16x16, OLED_COLOR_NORMAL);
  OLED_ShowFrame();

  /* Infinite loop */
  for(;;)
  {
    status = osMessageQueueGet(radarQueueHandle, &recv_data, NULL, 500);
   
    OLED_NewFrame();

    if (g_dual_mode == 1)
    {
      OLED_PrintString(0, 0, "[ MODE: DUAL ]", &font16x16, OLED_COLOR_NORMAL);
    }
    else
    {
      OLED_PrintString(0, 0, "[ MODE: RADAR ]", &font16x16, OLED_COLOR_NORMAL);
    }

    if (status == osOK)
    {
      if (recv_data.arm_mode == MODE_DISARMED)
      {
        OLED_PrintString(0, 16, "Mode: DISARMED", &font16x16, OLED_COLOR_NORMAL);
        OLED_PrintString(0, 32, "Wait Arm Cmd...", &font16x16, OLED_COLOR_NORMAL);
        HAL_GPIO_WritePin(GPIOC, GPIO_PIN_13, GPIO_PIN_SET);
      }
      else if (recv_data.arm_mode == MODE_ARMING)
      {
        OLED_PrintString(0, 16, "Status: ARMING", &font16x16, OLED_COLOR_NORMAL);
        snprintf(disp_buf, sizeof(disp_buf), "Leave in %2d s", recv_data.remain_sec);
        OLED_PrintString(0, 32, disp_buf, &font16x16, OLED_COLOR_NORMAL);
        HAL_GPIO_WritePin(GPIOC, GPIO_PIN_13, GPIO_PIN_SET);
      }
      else
      {
        if (recv_data.sec_level == SEC_SAFE)
        {
          OLED_PrintString(0, 16, "Status: SAFE", &font16x16, OLED_COLOR_NORMAL);
          OLED_PrintString(0, 32, "Dist  : --- cm", &font16x16, OLED_COLOR_NORMAL);
          HAL_GPIO_WritePin(GPIOC, GPIO_PIN_13, GPIO_PIN_SET);
        }
        else if (recv_data.sec_level == SEC_SUSPECT)
        {
          OLED_PrintString(0, 16, "Status: LOCKING", &font16x16, OLED_COLOR_NORMAL);
          sprintf(disp_buf, "Dist  : %-3d cm", recv_data.dist);
          OLED_PrintString(0, 32, disp_buf, &font16x16, OLED_COLOR_NORMAL);
          if (g_dual_mode == 1)
          {
          OLED_PrintString(0, 48, "Checking PIR...", &font16x16, OLED_COLOR_NORMAL);
          }
          HAL_GPIO_WritePin(GPIOC, GPIO_PIN_13, GPIO_PIN_SET);
        }
        else if (recv_data.sec_level == SEC_ALERT)
        {
          OLED_PrintString(0, 16, "! INTRUSION !", &font16x16, OLED_COLOR_NORMAL);
          sprintf(disp_buf, "Target: %-3d cm", recv_data.dist);
          OLED_PrintString(0, 32, disp_buf, &font16x16, OLED_COLOR_NORMAL);
          HAL_GPIO_WritePin(GPIOC, GPIO_PIN_13, GPIO_PIN_RESET);
        }
      }
    }
    else
    {
      OLED_PrintString(0, 16, "Sensor Paused", &font16x16, OLED_COLOR_NORMAL);
    }

    OLED_ShowFrame();
    g_hb_display = 1;
  }
  /* USER CODE END StartDisplayTask */
}

/* USER CODE BEGIN Header_StartCloudTask */
/**
* @brief Function implementing the CloudTask thread.
* @param argument: Not used
* @retval None
*/
/* USER CODE END Header_StartCloudTask */
void StartCloudTask(void *argument)
{
  /* USER CODE BEGIN StartCloudTask */
  ESP01S_Init_Wifi();

  /* Infinite loop */
  for(;;)
  {
    if (g_cloud_online)
    {
      uint16_t snap_dist = g_radar_data.detect_dist;
      uint8_t snap_status = g_radar_data.status;
      uint8_t alarm_val = g_sec_level;
      uint8_t armed_val = (uint8_t)g_arm_mode;
      uint8_t mode_val = g_dual_mode;

      ESP01S_Post_Data(snap_dist, snap_status, alarm_val, armed_val, mode_val);
    }
    g_hb_cloud = 1;

    // 默认 1s 周期上报；首次进入告警态时提前结束延时立即上报
    for (uint8_t i = 0; i < 20; i++)
    {
      if (g_need_instant_post == 1)
      {
        g_need_instant_post = 0;
        break;
      }
      osDelay(50);
    }
  }
  /* USER CODE END StartCloudTask */
}

/* Private application code --------------------------------------------------*/
/* USER CODE BEGIN Application */

/* USER CODE END Application */

