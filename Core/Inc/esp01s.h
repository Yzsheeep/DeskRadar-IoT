#ifndef __ESP01S_H
#define __ESP01S_H

#include "main.h"
#include <stdint.h>

extern volatile uint8_t g_cloud_online; // 云端在线标志位，1在线，0离线
extern volatile int8_t  g_remote_arm_cmd;  // -1:无指令, 0:撤防, 1:布防
extern volatile int8_t  g_remote_mode_cmd; // -1:无指令, 0:高敏单雷达, 1:抗干扰双鉴

void ESP01S_Init_Wifi(void);

void ESP01S_Post_Data(uint16_t dist, uint8_t state, uint8_t alarm, uint8_t armed, uint8_t mode);

void ESP01S_RestartRx(void);


#endif