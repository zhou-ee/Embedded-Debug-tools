/**
 * @file edt_scope.h
 * @brief EDT Scope Stream target-side producer (RTT 4-sample batch + optional UART).
 */

#ifndef EDT_SCOPE_H
#define EDT_SCOPE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus

namespace pyro
{

class edt_scope_t
{
  public:
    static constexpr uint8_t SYNC0                   = 0xA5u;
    static constexpr uint8_t SYNC1                   = 0x5Au;
    static constexpr uint8_t MAX_CHANNELS            = 8u;
    static constexpr uint32_t MAX_RATE_HZ            = 1000u;
    static constexpr uint8_t BATCH_SLOTS             = 4u;
    static constexpr uint16_t BATCH_HDR_LEN          = 4u;
    static constexpr uint16_t BATCH_MASK_OFFSET      = 3u;
    static constexpr uint16_t FRAME_HDR_LEN          = 6u;
    static constexpr uint16_t FRAME_OVERHEAD         = 8u;
    static constexpr uint16_t CONFIG_FMT_OFFSET      = 7u;
    static constexpr uint16_t MAX_LOG_PAYLOAD        = 200u;
    static constexpr uint16_t MAX_CTRL_PAYLOAD       = 76u;
    static constexpr uint16_t MAX_CONFIG_PAYLOAD     = 76u;
    static constexpr uint16_t MAX_BATCH_PAYLOAD      = BATCH_HDR_LEN + BATCH_SLOTS * MAX_CHANNELS * 8u;
    static constexpr size_t CTRL_BUF_SIZE            = 128u;
    static constexpr unsigned CTRL_POLL_PASSES       = 4u;
    static constexpr uint32_t CONFIG_PERIOD_MS       = 1000u;
    static constexpr uint32_t HOST_TIMEOUT_MS        = 6000u;
    static constexpr uint32_t DISCOVERY_RTT_RETRY_MS = 200u;

    enum class frame_type_t : uint8_t
    {
        CONFIG        = 0x02u,
        LOG           = 0x04u,
        SCOPE_INDEXED = 0x05u,
        SCOPE_RAW     = 0x06u,
        SCOPE_BATCH   = 0x07u,
        SELECT        = 0x10u,
        CONTROL_ERROR = 0x11u,
        HEARTBEAT     = 0x12u,
    };

    enum class ctrl_error_t : uint8_t
    {
        BAD_FORMAT = 1u,
        BAD_ADDR   = 2u,
        BAD_SIZE   = 3u,
    };

    /* 主机活动链路：下行帧从哪条链路来，上行帧（SCOPE/CONFIG/LOG）就只往哪条链路发。 */
    enum class link_t : uint8_t
    {
        UNKNOWN = 0u, /* 发现期：双路发发现帧 */
        RTT     = 1u,
        UART    = 2u,
    };

    static edt_scope_t &instance();

    edt_scope_t(const edt_scope_t &)            = delete;
    edt_scope_t &operator=(const edt_scope_t &) = delete;

    /* ch_count = 0: generic dynamic scope; the Agent sends addresses/sizes/rate. */
    void init(uint32_t rate_hz, uint8_t ch_count);
    /* Bind a target f32 variable. Keep the variable alive while streaming. */
    void bind_channel(uint8_t idx, const volatile float *source);
    void set_channel(uint8_t idx, float value);
    void task(uint32_t now_ms);
    void send_log(const char *text);
    /* 供 UART 等外部控制链路在任务态喂入下行控制字节（SELECT / HEARTBEAT）。 */
    void control_feed(const uint8_t *data, size_t len);
    /* 主机保活状态：true = 主机断连超时（目标已停采并完全静默）。 */
    [[nodiscard]] bool is_host_link_down() const;

  private:
    enum class seq_link_t : uint8_t
    {
        RTT   = 0u,
        UART  = 1u,
        COUNT = 2u,
    };

    struct dyn_channel_t
    {
        uint32_t addr{0u};
        uint32_t size{0u};
    };

    struct channel_cfg_t
    {
        uint32_t rate_hz{0u};
        uint32_t generation{0u};
        dyn_channel_t dyn[MAX_CHANNELS]{};
        float values[MAX_CHANNELS]{};
        const volatile float *sources[MAX_CHANNELS]{};
        uint8_t count{0u};
        bool dynamic{false};
    };

    struct schedule_state_t
    {
        uint32_t start_ms{0u};
        uint32_t last_config_ms{0u};
        uint32_t last_rtt_cfg_try_ms{0u};
        uint32_t sample_index{0u};
        bool sent_config{false};
        bool config_dirty{false};
        bool rtt_cfg_sent{false};
    };

    struct batch_state_t
    {
        uint32_t number{0u};
        uint8_t width{0u};
        uint8_t payload[MAX_BATCH_PAYLOAD]{};

        void reset() { payload[BATCH_MASK_OFFSET] = 0u; }
        [[nodiscard]] uint8_t mask() const { return payload[BATCH_MASK_OFFSET]; }
    };

    /* 每条链路独立装配缓冲：避免不同链路的半帧字节互相破坏 CRC。 */
    struct ctrl_rx_t
    {
        size_t len{0u};
        uint8_t buf[CTRL_BUF_SIZE]{};
    };

    struct link_state_t
    {
        uint32_t last_host_ms{0u};
        uint8_t scope_seq[static_cast<size_t>(seq_link_t::COUNT)]{};
        uint8_t log_seq[static_cast<size_t>(seq_link_t::COUNT)]{};
        link_t active{link_t::UNKNOWN};
        bool host_seen{false};
        bool hb_seen{false};
        bool down{false};
    };

    constexpr edt_scope_t() = default;
    static edt_scope_t _instance;

    static void _put_u32(uint8_t *dst, uint32_t value);
    [[nodiscard]] static uint32_t _get_u32(const uint8_t *src);

    void _finish_frame(uint8_t *frame, uint16_t len, seq_link_t link);
    bool _send_frame_link(link_t link_override, frame_type_t type,
                          const uint8_t *payload, uint16_t len);
    bool _send_frame(frame_type_t type, const uint8_t *payload, uint16_t len);
    [[nodiscard]] uint16_t _encode_config_payload(uint8_t *cfg) const;

    [[nodiscard]] uint16_t _read_scope_values(uint8_t *dst) const;
    void _flush_scope_batch();
    void _collect_scope_batch(uint32_t index);
    void _refresh_fixed_channels();
    void _send_uart_sample(uint32_t index);

    void _send_control_error(uint32_t id, ctrl_error_t code);
    [[nodiscard]] bool _selection_matches(uint32_t id, uint32_t hz, unsigned count,
                                          const uint8_t *entries) const;
    void _apply_selection(const uint8_t *payload, size_t len);
    void _note_host_activity(link_t src);
    void _control_parse(ctrl_rx_t &rx, link_t src);
    void _poll_rtt_control();
    [[nodiscard]] bool _update_host_keepalive(uint32_t now_ms);
    [[nodiscard]] bool _service_config_sync(uint32_t now_ms);

    channel_cfg_t _ch{};
    schedule_state_t _sched{};
    batch_state_t _batch{};
    ctrl_rx_t _ctrl_rtt{};
    ctrl_rx_t _ctrl_uart{};
    link_state_t _link{};
};

} // namespace pyro

extern "C" {
#endif

/* ch_count = 0: generic dynamic scope; the Agent sends addresses/sizes/rate. */
void edt_scope_init(uint32_t rate_hz, uint8_t ch_count);
/* Bind a target f32 variable. Its address is advertised in CONFIG and its
 * value is copied at each sample. Keep the variable alive while streaming. */
void edt_scope_bind_channel(uint8_t idx, const volatile float *source);
void edt_scope_set_channel(uint8_t idx, float value);
void edt_scope_task(uint32_t now_ms);
void edt_log_send(const char *text);
/* 供 UART 等外部控制链路在任务态喂入下行控制字节（SELECT / HEARTBEAT）。 */
void edt_scope_control_feed(const uint8_t *data, size_t len);
/* 主机保活状态：1 = 主机断连超时（目标已停采并完全静默）。 */
int edt_scope_host_link_down(void);
/* Weak defaults cover this STM32G431 example's RAM/FLASH. Other targets may
 * override the range check/reader once; no per-variable registration needed. */
int edt_scope_address_valid(uint32_t addr, uint32_t size);
int edt_scope_read_target(uint32_t addr, uint8_t *data, uint32_t size);

#ifdef __cplusplus
}
#endif

#endif // EDT_SCOPE_H
