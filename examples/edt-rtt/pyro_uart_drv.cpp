/**
 * @file pyro_uart_drv.cpp
 * @brief PYRO UART 驱动（G4 裸机适配版）实现。
 * 架构复用自 PYRo-wl 同名驱动：静态映射 ISR 路由 + 多协议 RX 回调链。
 */
#include "pyro_uart_drv.h"

#include <cstring>

namespace pyro
{

/* 构造/析构 ----------------------------------------------------------------*/
uart_drv_t::uart_drv_t(UART_HandleTypeDef *huart) : _huart(huart)
{
    // 自动注册到静态映射表，用于 HAL 回调 → 实例路由。
    uart_map()[huart] = this;
}

uart_drv_t::~uart_drv_t()
{
    uart_map().erase(_huart);
}

/* 静态映射 ------------------------------------------------------------------*/
std::map<UART_HandleTypeDef *, uart_drv_t *> &uart_drv_t::uart_map()
{
    static std::map<UART_HandleTypeDef *, uart_drv_t *> instance;
    return instance;
}

/* 回调链 --------------------------------------------------------------------*/
void uart_drv_t::add_rx_event_callback(uint32_t owner, rx_event_func func)
{
    _rx_callbacks.push_back({owner, std::move(func)});
}

void uart_drv_t::remove_rx_event_callback(uint32_t owner)
{
    for (auto it = _rx_callbacks.begin(); it != _rx_callbacks.end(); ++it) {
        if (it->owner == owner) {
            _rx_callbacks.erase(it);
            return;
        }
    }
}

/* 发送 ----------------------------------------------------------------------*/
void uart_drv_t::send(const uint8_t *p, uint16_t size, uint32_t waittime)
{
    (void)HAL_UART_Transmit(_huart, const_cast<uint8_t *>(p), size, waittime);
}

/* 接收：IDLE 不定长（ReceiveToIdle_IT 底座）--------------------------------*/
void uart_drv_t::enable_rx()
{
    // NVIC 门：原版由 bsp 层使能——G4 适配版在此自查，缺失则 ISR 永不触发
    // （RX 字节滞留 RDR → ORE 溢出 → 下行通路全断）
    HAL_NVIC_SetPriority(USART1_IRQn, 5, 0);
    HAL_NVIC_EnableIRQ(USART1_IRQn);
    (void)HAL_UARTEx_ReceiveToIdle_IT(_huart, _rx_buf, sizeof(_rx_buf));
}

void uart_drv_t::rx_event_process(uint16_t size)
{
    // 多协议回调链：按注册顺序执行，bool 返回值消费即冒泡终止
    for (auto &cb : _rx_callbacks) {
        if (cb.func(_rx_buf, size)) break;
    }
    // 立即重启不定长接收（下行流量小，IDLE 驱动的重入无空隙风险）
    (void)HAL_UARTEx_ReceiveToIdle_IT(_huart, _rx_buf, sizeof(_rx_buf));
}

void uart_drv_t::error_restart()
{
    __HAL_UART_CLEAR_OREFLAG(_huart);
    (void)HAL_UARTEx_ReceiveToIdle_IT(_huart, _rx_buf, sizeof(_rx_buf));
}

void uart_drv_t::rx_event_dispatch(UART_HandleTypeDef *huart, uint16_t size)
{
    auto it = uart_map().find(huart);
    if (it != uart_map().end()) it->second->rx_event_process(size);
}

void uart_drv_t::error_dispatch(UART_HandleTypeDef *huart)
{
    auto it = uart_map().find(huart);
    if (it != uart_map().end()) it->second->error_restart();
}

/* ISR 路由 ------------------------------------------------------------------*/
void uart_drv_t::isr_route(UART_HandleTypeDef *huart)
{
    // HAL 状态机（ORE/FE 处理、RxEvent 置位）→ HAL 回调 → 映射表路由回实例
    HAL_UART_IRQHandler(huart);
}

} // namespace pyro

/* ---- HAL 全局回调（C 符号）→ 驱动分发 ------------------------------------*/
extern "C" {

void HAL_UARTEx_RxEventCallback(UART_HandleTypeDef *huart, uint16_t size)
{
    pyro::uart_drv_t::rx_event_dispatch(huart, size);
}

void HAL_UART_ErrorCallback(UART_HandleTypeDef *huart)
{
    pyro::uart_drv_t::error_dispatch(huart);
}

} /* extern "C" */
