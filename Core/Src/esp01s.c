#include "esp01s.h"
#include "usart.h"
#include "cmsis_os2.h"
#include <string.h>
#include <stdio.h>
#include "secret_config.h"
extern UART_HandleTypeDef huart1;

volatile uint8_t g_cloud_online = 0; 
volatile int8_t  g_remote_arm_cmd = -1;
volatile int8_t  g_remote_mode_cmd = -1;
static uint8_t esp_rx_byte = 0;
static char    esp_rx_line[128];
static uint8_t esp_rx_idx = 0;
static volatile uint8_t esp_got_prompt = 0;
static volatile uint8_t esp_got_ok = 0;

void ESP01S_RestartRx(void)
{
    __HAL_UART_CLEAR_OREFLAG(&huart1);
    HAL_UART_Receive_IT(&huart1, &esp_rx_byte, 1);
}

void HAL_UART_RxCpltCallback(UART_HandleTypeDef *huart)
{
    if (huart->Instance == USART1)
    {
        if (esp_rx_byte == '>')
        {
            esp_got_prompt = 1;
        }
        else if (esp_rx_byte == '\r')
        {
            
        }
        else if (esp_rx_byte == '\n')
        {
            esp_rx_line[esp_rx_idx] = '\0';

            if (strcmp(esp_rx_line, "OK") == 0)
            {
                esp_got_ok = 1;
            }
            else if (strstr(esp_rx_line, "ARM:1") != NULL)
            {
                g_remote_arm_cmd = 1;
            }
            else if (strstr(esp_rx_line, "ARM:0") != NULL)
            {
                g_remote_arm_cmd = 0;
            }
            else if (strstr(esp_rx_line, "MODE:1") != NULL)
            {
                g_remote_mode_cmd = 1;
            }
            else if (strstr(esp_rx_line, "MODE:0") != NULL)
            {
                g_remote_mode_cmd = 0;
            }

            esp_rx_idx = 0; 
        }
        else
        {
            if (esp_rx_idx < 127)
            {
                esp_rx_line[esp_rx_idx] = (char)esp_rx_byte;
                esp_rx_idx++;
            }
        }

        HAL_UART_Receive_IT(&huart1, &esp_rx_byte, 1);
    }
}

static void ESP01S_SendCmd(const char *cmd)
{
    HAL_UART_Transmit(&huart1,(uint8_t *)cmd,strlen(cmd),1000);
}

static uint8_t ESP01S_WaitPrompt(uint32_t timeout_ms)
{
    uint32_t start = osKernelGetTickCount();
    while ((osKernelGetTickCount() - start) < timeout_ms)
    {
        if (esp_got_prompt == 1)
        {
            return 1;
        }
        osDelay(5);
    }
    return 0;
}

static uint8_t ESP01S_SendWaitOK(const char *cmd, uint32_t timeout_ms)
{
    esp_got_ok = 0;
    ESP01S_SendCmd(cmd);

    uint32_t start = osKernelGetTickCount();
    while ((osKernelGetTickCount() - start) < timeout_ms)
    {
        if (esp_got_ok == 1)
        {
            osDelay(20); // 留 20ms 缓冲，防止 ESP8266 连续收指令报 busy
            return 1;
        }
        osDelay(10);
    }
    return 0;
}

void ESP01S_Init_Wifi(void)
{
    char cmd[256];
    g_cloud_online = 0;

    ESP01S_RestartRx();
    osDelay(150);

    ESP01S_SendCmd("AT+RST\r\n");
    osDelay(650);
    ESP01S_RestartRx();

    // 确认模块复位完成并能正常应答 AT
    for (uint8_t i = 0; i < 5; i++)
    {
        if (ESP01S_SendWaitOK("AT\r\n", 200))
        {
            break;
        }
    }

    ESP01S_SendWaitOK("AT+CWMODE=1\r\n", 500);

    snprintf(cmd, sizeof(cmd), "AT+CWJAP=\"%s\",\"%s\"\r\n", WIFI_SSID, WIFI_PASSWORD);
    ESP01S_SendWaitOK(cmd, 8000);

    snprintf(cmd, sizeof(cmd), "AT+MQTTUSERCFG=0,1,\"%s\",\"%s\",\"%s\",0,0,\"\"\r\n", MQTT_CLIENT_ID, MQTT_USER, MQTT_PASSWORD);
    ESP01S_SendWaitOK(cmd, 1000);

    snprintf(cmd, sizeof(cmd), "AT+MQTTCONN=0,\"%s\",1883,1\r\n", MQTT_HOST);
    ESP01S_SendWaitOK(cmd, 4000);

    ESP01S_SendWaitOK("AT+MQTTSUB=0,\"deskradar/cmd\",0\r\n", 1500);

    g_cloud_online = 1;
}

void ESP01S_Post_Data(uint16_t dist, uint8_t state, uint8_t alarm, uint8_t armed, uint8_t mode)
{
    if (!g_cloud_online)
    {
        return;
    }
    char payload[256];
    char cmd[160];

    int len = snprintf(payload, sizeof(payload), "{\"dist\":%d,\"state\":%d,\"alarm\":%d,\"armed\":%d,\"mode\":%d}", dist, state, alarm, armed, mode);

    esp_got_prompt = 0;

    snprintf(cmd, sizeof(cmd), "AT+MQTTPUBRAW=0,\"deskradar/status\",%d,0,0\r\n", len);
    ESP01S_SendCmd(cmd);

    // 等待模块返回 '>' 进入定长透传态后再发送载荷，超时放弃以防污染 AT 解析器
    if (ESP01S_WaitPrompt(400))
    {
        HAL_UART_Transmit(&huart1, (uint8_t *)payload, len, 500);
    }
}

