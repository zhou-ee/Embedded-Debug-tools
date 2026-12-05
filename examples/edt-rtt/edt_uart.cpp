/** EDT Scope Stream 的 UART 传输适配（基于 PYRo G4 UART 驱动）。
 *  上行由 edt_scope.cpp 按主机活动链路路由；下行经 PYRo 驱动 ISR 写入其内部环形缓冲，
 *  edt_uart_poll_control() 在主循环任务态通过 poll_rx 排空并喂控制解析器——
 *  ISR 内绝不解析/外发（RTT 锁自旋与 HAL 锁重入都会冻结目标）。 */
#include "edt_uart.h"
#include "edt_scope.h"
#include "pyro_uart_drv.h"

namespace {
pyro::uart_drv_t *s_drv = nullptr;
} // namespace

/* 定义为普通 C++ 函数（头文件已有 extern "C" 守卫供 C 消费）；
 * 注意 extern "C" 块内不得实例化 C++ 模板。
 * 下行字节已由 pyro::uart_drv_t::rx_event_process 直接写入其内部 _ring，
 * 不再注册未消费的回调链或重复分配 s_rx_ring。 */
void edt_uart_init(UART_HandleTypeDef *huart) {
  if (!huart || s_drv != nullptr) return;
  static pyro::uart_drv_t drv(huart);
  s_drv = &drv;
  s_drv->enable_rx();
}

void edt_uart_start_rx(void) {
  if (s_drv) s_drv->enable_rx();
}

bool edt_uart_ready(void) { return s_drv != nullptr; }

size_t edt_uart_send(const uint8_t *data, size_t len) {
  if (!s_drv || !data || len == 0 || len > 0xFFFFu) return 0;
  // HAL_BUSY/TIMEOUT/ERROR 都不算发送成功：send_frame 据此做 CONFIG
  // 重试与丢帧统计（返回 len 会把失败标成成功，审查问题 8）
  return s_drv->send(data, static_cast<uint16_t>(len), EDT_UART_TX_TIMEOUT_MS) ? len : 0;
}

void edt_uart_poll_control(void) {
  if (!s_drv) return;
  uint8_t tmp[64];
  for (;;) {
    uint16_t n = s_drv->poll_rx(tmp, sizeof(tmp));
    if (!n) break;
    edt_scope_control_feed(tmp, n);
  }
}
