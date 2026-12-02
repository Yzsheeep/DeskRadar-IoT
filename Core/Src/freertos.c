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

typedef struct {
    uint8_t raw_state;
    uint16_t dist;
    Security_Status_t sec_level;
} RadarData_t;

volatile uint8_t g_need_instant_post = 0;
volatile uint8_t g_hb_display = 0;
volatile uint8_t g_hb_cloud   = 0;
volatile Security_Status_t g_sec_level = SEC_SAFE;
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
  Radar_Init();

  /* Infinite loop */
  for(;;)
  {
    if (frame_updated == 1)
    {
      frame_updated = 0;

      send_data.raw_state = g_radar_data.status;
      send_data.dist = g_radar_data.detect_dist;

      // 仅对有效目标状态(0x01~0x03)累积，排除底噪检测状态(0x04~0x06)
      if (send_data.raw_state >= 1 && send_data.raw_state <= 3)
      {
        if (hit_count < 15) hit_count++;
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

      osMessageQueuePut(radarQueueHandle, &send_data, 0, 0);
    }

    // 联网初始化阶段仅检查显示任务，联网完成后汇总显示与云端任务心跳统一喂狗
    if (g_hb_display == 1 && (!g_cloud_online || g_hb_cloud == 1))
    {
      g_hb_display = 0;
      g_hb_cloud = 0;
      HAL_IWDG_Refresh(&hiwdg);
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
    OLED_PrintString(0, 0, "[ SEC SYSTEM ]", &font16x16, OLED_COLOR_NORMAL);

    if (status == osOK)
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
        HAL_GPIO_WritePin(GPIOC, GPIO_PIN_13, GPIO_PIN_SET);
      }
      else if (recv_data.sec_level == SEC_ALERT)
      {
        OLED_PrintString(0, 16, "! INTRUSION !", &font16x16, OLED_COLOR_NORMAL);
        sprintf(disp_buf, "Target: %-3d cm", recv_data.dist);
        OLED_PrintString(0, 32, disp_buf, &font16x16, OLED_COLOR_NORMAL);
        HAL_GPIO_WritePin(GPIOC, GPIO_PIN_13, GPIO_PIN_RESET); // PC13 低电平点亮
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
      uint8_t alarm_val = (g_sec_level == SEC_ALERT) ? 1 : 0;

      ESP01S_Post_Data(snap_dist, snap_status, alarm_val);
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

