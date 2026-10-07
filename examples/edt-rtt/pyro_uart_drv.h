/**
 * @file pyro_uart_drv.h
 * @brief PYRO UART 驱动（G4 裸机适配版）。
 *
 * 架构复用自 PYRo-wl 的 `PYRo/Peripheral/UART`（H7 + FreeRTOS + DMA 双缓冲版）：
 * - 句柄→实例静态映射（ISR → C++ 对象路由）；
 * - 多协议 RX 回调链（owner + std::function，返回 bool 表示是否消费，
 *   消费即冒泡终止——多个协议解析器可共存于同一数据流）；
 * - IDLE 不定长接收（ReceiveToIdle_IT）。
 *
 * 与原版的差异（G431 裸机约束，见本目录 README）：
 * - 无 FreeRTOS（回调签名去掉 BaseType_t 上下文标志）；
 * - RX 用 1 字节中断链 + IDLE 事件替代 DMA 双缓冲（下行流量小，够用；
 *   DMA 循环+IDLE 为后续优化项）；
 * - 无 DMA 堆分配（静态缓冲）。
 */
#ifndef __PYRO_UART_DRV_G4_H__
#define __PYRO_UART_DRV_G4_H__

#include "stm32g4xx_hal.h"

#include <functional>
#include <map>
#include <vector>

namespace pyro
{

class uart_drv_t
{
public:
    /// RX 事件回调：返回 true 表示数据已被消费，冒泡终止。
    using rx_event_func = std::function<bool(uint8_t *p, uint16_t size)>;

    struct rx_event_callback_t
    {
        uint32_t owner;     /// 唯一标识（通常为调用方 this）
        rx_event_func func; /// 实际处理函数
    };

    uart_drv_t(UART_HandleTypeDef *huart);
    ~uart_drv_t();

    uart_drv_t(const uart_drv_t &) = delete;
    uart_drv_t &operator=(const uart_drv_t &) = delete;

    /// 注册 RX 回调（owner 通常传调用方 this，用于注销）。
    void add_rx_event_callback(uint32_t owner, rx_event_func func);
    void remove_rx_event_callback(uint32_t owner);

    /// 阻塞发送（waittime 单位 ms）。返回传输是否完整成功（HAL_OK）——
    /// 上层据此做 CONFIG 重试与丢帧统计，失败被吞会破坏两者（审查问题 8）。
    bool send(const uint8_t *p, uint16_t size, uint32_t waittime);

    /// 启动 IDLE 不定长接收。
    void enable_rx();

    /// ISR 分发入口（stm32g4xx_it.c 的 USART1_IRQHandler 调用）。
    static void isr_route(UART_HandleTypeDef *huart);

    /// HAL 回调 → 多协议回调链分发（extern "C" 覆盖调用）。
    /// 注意：回调运行在中断上下文，必须轻量（仅入缓冲），禁止解析/外发/HAL 阻塞调用。
    static void rx_event_dispatch(UART_HandleTypeDef *huart, uint16_t size);
    static void error_dispatch(UART_HandleTypeDef *huart);

    /** 主循环排空内部环形缓冲（ISR 只入环；返回本次取出的字节数）。
     *  顺带补挂因 HAL 锁被阻塞 TX 占用而失败的接收重启。 */
    uint16_t poll_rx(uint8_t *out, uint16_t max);

private:
    void rx_event_process(uint16_t size);
    void error_restart();
    void try_rearm();
    static std::map<UART_HandleTypeDef *, uart_drv_t *> &uart_map();

    UART_HandleTypeDef *_huart;
    std::vector<rx_event_callback_t> _rx_callbacks;
    uint8_t _rx_buf[256];
    /// ISR→主循环的下行字节环（回调只 memcpy，解析在外）
    uint8_t _ring[512];
    volatile uint16_t _ring_head = 0;
    volatile uint16_t _ring_tail = 0;
    /// HAL 锁被阻塞 TX 占用时 ISR 重挂失败 → 置位，由 poll_rx（任务态）补挂
    volatile uint8_t _rx_rearm_pending = 0;
};

} // namespace pyro

#endif /* __PYRO_UART_DRV_G4_H__ */
