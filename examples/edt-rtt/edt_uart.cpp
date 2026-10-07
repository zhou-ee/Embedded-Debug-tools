/** EDT Scope Stream 的 UART 镜像传输（基于 PYRo G4 UART 驱动）。
 *  帧内容与 RTT 输出逐字节一致（同 SEQ），主机侧任选其一消费。
 *  下行：主机的选择帧经驱动回调入环，edt_uart_poll_control() 在主循环
 *  任务态排空并喂控制解析器——ISR 内绝不解析/外发（RTT 锁自旋与
 *  HAL 锁重入都会冻结目标，1KB 主栈也扛不住解析+发送的调用深度）。 */
#include "edt_uart.h"
#include "pyro_uart_drv.h"

/* edt_scope.c（C）的控制帧喂入口 */
extern "C" void edt_scope_control_feed(const uint8_t *data, size_t len);

namespace {
constexpr uint32_t EDT_UART_OWNER = 0xED17U; /* EDT 回调链唯一标识 */
pyro::uart_drv_t *s_drv = nullptr;
/* 下行字节环（ISR 写 head，主循环读 tail；单生产者单消费者无锁） */
uint8_t s_rx_ring[256];
volatile uint16_t s_rx_head = 0;
volatile uint16_t s_rx_tail = 0;
} // namespace

/* 定义为普通 C++ 函数（头文件已有 extern "C" 守卫供 C 消费）；
 * 注意 extern "C" 块内不得实例化 C++ 模板（std::function 等） */
void edt_uart_init(UART_HandleTypeDef *huart) {
  static pyro::uart_drv_t drv(huart);
  s_drv = &drv;
  /* EDT 回调注册进多协议回调链：ISR 上下文，只入环，返回 true 消费冒泡 */
  s_drv->add_rx_event_callback(
      EDT_UART_OWNER, [](uint8_t *p, uint16_t size) -> bool {
        for (uint16_t i = 0; i < size; ++i) {
          uint16_t next = (uint16_t)((s_rx_head + 1) % sizeof(s_rx_ring));
          if (next == s_rx_tail) break; /* 满：丢弃，靠主机重发/CRC 兜底 */
          s_rx_ring[s_rx_head] = p[i];
          s_rx_head = next;
        }
        return true;
      });
  s_drv->enable_rx();
}

bool edt_uart_ready(void) { return s_drv != nullptr; }

size_t edt_uart_send(const uint8_t *data, size_t len) {
  if (!s_drv || !data || len == 0 || len > 0xFFFFu) return 0;
  // HAL_BUSY/TIMEOUT/ERROR 都不算发送成功：send_frame 据此做 CONFIG
  // 重试与丢帧统计（返回 len 会把失败标成成功，审查问题 8）
  return s_drv->send(data, static_cast<uint16_t>(len), 200) ? len : 0;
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
