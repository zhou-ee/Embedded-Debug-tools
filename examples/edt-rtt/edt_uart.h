/** EDT Scope Stream 的 UART 镜像传输：把与 RTT 相同的 EDT 帧（同帧同 SEQ）
 *  额外发往 USART，供插件的 UART 数据源（kind=2）使用——完全绕开
 *  RTT/DAP/USB 路径。轮询式阻塞发送，921600 8N1。 */
#ifndef EDT_UART_H
#define EDT_UART_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "stm32g4xx_hal.h"

/** 绑定 UART 实例（main 在 MX_USART1_UART_Init 之后调用一次）。 */
void edt_uart_init(UART_HandleTypeDef *huart);

/** 已初始化且可用。 */
bool edt_uart_ready(void);

/** 阻塞发送（按 921600 折算超时保护；未初始化时为空操作）。 */
void edt_uart_send(const uint8_t *data, size_t len);

#endif /* EDT_UART_H */
