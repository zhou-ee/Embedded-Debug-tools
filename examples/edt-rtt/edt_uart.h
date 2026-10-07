/** EDT Scope Stream 的 UART 镜像传输：把与 RTT 相同的 EDT 帧（同帧同 SEQ）
 *  额外发往 USART，供插件的 UART 数据源（kind=2）使用——完全绕开
 *  RTT/DAP/USB 路径。轮询式阻塞发送，921600 8N1。 */
#ifndef EDT_UART_H
#define EDT_UART_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "stm32g4xx_hal.h"

#ifdef __cplusplus
extern "C" {
#endif

/** 绑定 UART 实例（main 在 MX_USART1_UART_Init 之后调用一次）。 */
void edt_uart_init(UART_HandleTypeDef *huart);

/** 已初始化且可用。 */
bool edt_uart_ready(void);

/** 阻塞发送（按 921600 折算超时保护；未初始化时为空操作）。 */
/* 返回接受写入的字节数（就绪=len，未初始化=0）；阻塞发送有超时保护 */
size_t edt_uart_send(const uint8_t *data, size_t len);

/** 主循环任务态调用：排空 ISR 下行环 → EDT 控制解析（可安全外发 ACK）。 */
void edt_uart_poll_control(void);

/** 启动 UART RX 中断接收（PYRo 驱动 IDLE 不定长接收）。 */
void edt_uart_start_rx(void);

#ifdef __cplusplus
} /* extern "C" */
#endif

#endif /* EDT_UART_H */

