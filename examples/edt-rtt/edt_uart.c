/** EDT Scope Stream 的 UART 镜像传输实现。帧内容与 RTT 输出逐字节一致
 *  （同 SYNC/TYPE/SEQ/payload/CRC），主机侧任选其一消费。921600 波特下
 *  每字节 ~10.85us：24B 示波帧阻塞 ~260us（1kHz 主循环的 ~26%）。 */
#include "edt_uart.h"

static UART_HandleTypeDef *s_huart;

void edt_uart_init(UART_HandleTypeDef *huart) {
  s_huart = huart;
}

bool edt_uart_ready(void) { return s_huart != NULL; }

void edt_uart_send(const uint8_t *data, size_t len) {
  if (!s_huart || !data || len == 0) return;
  /* 超时按 921600 波特折算并留裕量：len*10bit/921600*1000ms 再乘 4，
   * 下限 20ms——UART 楔死时只丢弃本帧，不拖垮主循环 */
  uint32_t timeout_ms = (uint32_t)(len * 40u / 921u) + 20u;
  (void)HAL_UART_Transmit(s_huart, (uint8_t *)data, (uint16_t)len, timeout_ms);
}
