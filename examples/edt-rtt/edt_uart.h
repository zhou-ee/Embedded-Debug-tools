/** EDT Scope Stream 的 UART 传输适配（基于 PYRo G4 UART 驱动）：
 *  供插件的 UART 数据源（kind=2）使用，绕开 RTT/DAP/USB 路径。
 *  上行由 edt_scope.cpp 按主机活动链路路由；轮询式阻塞发送，默认 921600 8N1。 */
#ifndef EDT_UART_H
#define EDT_UART_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "stm32g4xx_hal.h"

#ifndef EDT_UART_TX_TIMEOUT_MS
/* 最大帧 208B：921600 波特率下约 2.3ms，115200 波特率下约 18ms；
 * 有界超时避免串口异常阻塞时冻结主循环 200ms。 */
#define EDT_UART_TX_TIMEOUT_MS 20u
#endif

#ifdef __cplusplus
extern "C" {
#endif

/** 绑定 UART 实例并启动 RX 中断接收（main 在 MX_USART1_UART_Init 之后调用一次）。 */
void edt_uart_init(UART_HandleTypeDef *huart);

/** 已初始化且可用。 */
bool edt_uart_ready(void);

/** 阻塞发送（按 EDT_UART_TX_TIMEOUT_MS 超时保护；未初始化或发送失败返回 0，成功返回 len）。 */
size_t edt_uart_send(const uint8_t *data, size_t len);

/** 主循环任务态调用：排空 ISR 下行环 → EDT 控制解析（可安全外发 ACK）。 */
void edt_uart_poll_control(void);

/** 启动或重新启动 UART RX 中断接收（PYRo 驱动 IDLE 不定长接收）。 */
void edt_uart_start_rx(void);

#ifdef __cplusplus
} /* extern "C" */
#endif

#endif /* EDT_UART_H */

