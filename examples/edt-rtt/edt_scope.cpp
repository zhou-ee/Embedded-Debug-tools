#include "edt_scope.h"
#include "edt_rtt.h"
#include <array>
#include <cstring>

#if defined(__has_include)
#if __has_include("pyro_crc.h")
#include "pyro_crc.h"
#define EDT_USE_PYRO_CRC 1
#endif
#endif

/* ============================================================================
 * Target memory range defaults (STM32G431 example; override via weak hook)
 * ========================================================================== */

#ifndef EDT_RAM_START
#define EDT_RAM_START 0x20000000u
#endif
#ifndef EDT_RAM_END
#define EDT_RAM_END 0x20008000u
#endif
#ifndef EDT_FLASH_START
#define EDT_FLASH_START 0x08000000u
#endif
#ifndef EDT_FLASH_END
#define EDT_FLASH_END 0x08020000u
#endif

/* ELF-visible diagnostic counters polled by host Agent / scripts. */
extern "C" {
volatile uint32_t edt_scope_dropped_frames = 0u;
volatile uint32_t edt_log_dropped_frames   = 0u;

/* 可选 UART 链路钩子：纯 RTT 工程或宿主离线测试无需包含 STM32 HAL 头文件，
 * 未链接 edt_uart.cpp 时自动退化为空操作；链接 edt_uart.cpp 时强符号覆盖生效。 */
__attribute__((weak)) size_t edt_uart_send(const uint8_t *data, size_t len)
{
    (void)data;
    (void)len;
    return 0u;
}

__attribute__((weak)) void edt_uart_poll_control(void) {}

__attribute__((weak)) int edt_scope_address_valid(uint32_t addr, uint32_t size)
{
    if (size == 0u || addr > UINT32_MAX - size)
    {
        return 0;
    }
    const uint32_t end = addr + size;
    return ((addr >= EDT_RAM_START && end <= EDT_RAM_END) ||
            (addr >= EDT_FLASH_START && end <= EDT_FLASH_END))
               ? 1
               : 0;
}

__attribute__((weak)) int edt_scope_read_target(uint32_t addr, uint8_t *data, uint32_t size)
{
    /* 对齐地址使用原子宽度读取防止撕裂；Cortex-M 下对 4 字节对齐的 8 字节变量使用极短
     * PRIMASK 临界区（~6 周期）连读双字防止 ISR/主循环并发写撕裂；未对齐退回逐字节。 */
#if defined(__ARM_ARCH_6M__) || defined(__ARM_ARCH_7M__) || defined(__ARM_ARCH_7EM__) || \
    defined(__ARM_ARCH_8M_BASE__) || defined(__ARM_ARCH_8M_MAIN__)
    if (size == 8u && (addr & 3u) == 0u)
    {
        const auto *w = reinterpret_cast<const volatile uint32_t *>(static_cast<uintptr_t>(addr));
        uint32_t primask = 0u;
        uint32_t lo      = 0u;
        uint32_t hi      = 0u;
        __asm__ volatile("mrs %0, primask\n\tcpsid i" : "=r"(primask) : : "memory");
        lo = w[0];
        hi = w[1];
        __asm__ volatile("msr primask, %0" : : "r"(primask) : "memory");
        for (unsigned i = 0u; i < 4u; ++i)
        {
            data[i]      = static_cast<uint8_t>(lo >> (8u * i));
            data[4u + i] = static_cast<uint8_t>(hi >> (8u * i));
        }
        return 1;
    }
#endif
    if (size == 4u && (addr & 3u) == 0u)
    {
        const auto *w    = reinterpret_cast<const volatile uint32_t *>(static_cast<uintptr_t>(addr));
        const uint32_t v = *w;
        for (unsigned i = 0u; i < 4u; ++i)
        {
            data[i] = static_cast<uint8_t>(v >> (8u * i));
        }
        return 1;
    }
    if (size == 2u && (addr & 1u) == 0u)
    {
        const auto *h    = reinterpret_cast<const volatile uint16_t *>(static_cast<uintptr_t>(addr));
        const uint16_t v = *h;
        data[0]          = static_cast<uint8_t>(v);
        data[1]          = static_cast<uint8_t>(v >> 8u);
        return 1;
    }
    const auto *source = reinterpret_cast<const volatile uint8_t *>(static_cast<uintptr_t>(addr));
    for (uint32_t i = 0u; i < size; ++i)
    {
        data[i] = source[i];
    }
    return 1;
}

} // extern "C"

namespace pyro
{

namespace
{

#ifndef EDT_USE_PYRO_CRC
/* Standalone CRC-16/MCRF4XX (init=0xFFFF, reflected poly=0x8408), identical to pyro_crc.cpp. */
constexpr std::array<uint16_t, 256> make_crc16_mcrf4xx_table()
{
    std::array<uint16_t, 256> table{};
    for (size_t i = 0u; i < 256u; ++i)
    {
        uint16_t c = static_cast<uint16_t>(i);
        for (unsigned b = 0u; b < 8u; ++b)
        {
            c = (c & 1u) ? static_cast<uint16_t>((c >> 1u) ^ 0x8408u)
                         : static_cast<uint16_t>(c >> 1u);
        }
        table[i] = c;
    }
    return table;
}

constexpr std::array<uint16_t, 256> kCrc16Table = make_crc16_mcrf4xx_table();

uint16_t compute_crc16(const uint8_t *data, uint16_t len)
{
    uint16_t crc = 0xFFFFu;
    while (len-- > 0u)
    {
        crc = static_cast<uint16_t>((crc >> 8u) ^
                                    kCrc16Table[(crc ^ static_cast<uint16_t>(*data++)) & 0x00FFu]);
    }
    return crc;
}
#endif

void append_frame_crc16(uint8_t *msg_with_crc_tail, uint16_t total_len)
{
#ifdef EDT_USE_PYRO_CRC
    append_crc16_check_sum(msg_with_crc_tail, total_len);
#else
    const uint16_t crc                 = compute_crc16(msg_with_crc_tail, static_cast<uint16_t>(total_len - 2u));
    msg_with_crc_tail[total_len - 2u]  = static_cast<uint8_t>(crc & 0x00FFu);
    msg_with_crc_tail[total_len - 1u]  = static_cast<uint8_t>((crc >> 8u) & 0x00FFu);
#endif
}

bool verify_frame_crc16(const uint8_t *msg_with_crc_tail, uint16_t total_len)
{
#ifdef EDT_USE_PYRO_CRC
    return verify_crc16_check_sum(msg_with_crc_tail, total_len) != 0u;
#else
    const uint16_t expected = compute_crc16(msg_with_crc_tail, static_cast<uint16_t>(total_len - 2u));
    return (static_cast<uint8_t>(expected & 0x00FFu) == msg_with_crc_tail[total_len - 2u]) &&
           (static_cast<uint8_t>((expected >> 8u) & 0x00FFu) == msg_with_crc_tail[total_len - 1u]);
#endif
}

} // namespace

/* Zero-initialized singleton storage lives purely in .bss (0 bytes in Flash .data). */
edt_scope_t edt_scope_t::_instance{};

edt_scope_t &edt_scope_t::instance()
{
    return _instance;
}

/* ============================================================================
 * Wire encoding & framing layer
 * ========================================================================== */

void edt_scope_t::_put_u32(uint8_t *dst, uint32_t value)
{
    for (unsigned i = 0u; i < 4u; ++i)
    {
        dst[i] = static_cast<uint8_t>(value >> (8u * i));
    }
}

uint32_t edt_scope_t::_get_u32(const uint8_t *src)
{
    return static_cast<uint32_t>(src[0]) |
           (static_cast<uint32_t>(src[1]) << 8u) |
           (static_cast<uint32_t>(src[2]) << 16u) |
           (static_cast<uint32_t>(src[3]) << 24u);
}

void edt_scope_t::_finish_frame(uint8_t *frame, uint16_t len, seq_link_t link)
{
    const auto link_idx = static_cast<size_t>(link);
    if (frame[2] == static_cast<uint8_t>(frame_type_t::CONFIG))
    {
        frame[FRAME_HDR_LEN + CONFIG_FMT_OFFSET] = (link == seq_link_t::RTT) ? 1u : 0u;
    }
    frame[3] = (frame[2] == static_cast<uint8_t>(frame_type_t::LOG))
                   ? _link.log_seq[link_idx]++
                   : _link.scope_seq[link_idx]++;
    append_frame_crc16(frame + 2u, static_cast<uint16_t>(len + 6u));
}

bool edt_scope_t::_send_frame_link(link_t link_override, frame_type_t type,
                                   const uint8_t *payload, uint16_t len)
{
    if (len > MAX_BATCH_PAYLOAD)
    {
        return false;
    }

    const bool is_log = (type == frame_type_t::LOG);
    uint8_t frame[MAX_BATCH_PAYLOAD + FRAME_OVERHEAD];
    frame[0] = SYNC0;
    frame[1] = SYNC1;
    frame[2] = static_cast<uint8_t>(type);
    frame[4] = static_cast<uint8_t>(len);
    frame[5] = static_cast<uint8_t>(len >> 8u);
    std::memcpy(frame + FRAME_HDR_LEN, payload, len);

    const link_t route = (link_override != link_t::UNKNOWN) ? link_override : _link.active;
    const size_t total = static_cast<size_t>(len) + FRAME_OVERHEAD;

    size_t n_rtt = 0u;
    if (route != link_t::UART)
    {
        _finish_frame(frame, len, seq_link_t::RTT);
        n_rtt = is_log ? edt_rtt_write_log(frame, total) : edt_rtt_write(frame, total);
    }

    size_t n_uart = 0u;
    if (route != link_t::RTT)
    {
        _finish_frame(frame, len, seq_link_t::UART);
        n_uart = edt_uart_send(frame, total);
    }

    if (type == frame_type_t::CONFIG && route != link_t::UART && n_rtt == total)
    {
        _sched.rtt_cfg_sent = true;
    }
    if (n_rtt != total && n_uart != total)
    {
        if (route == link_t::UART && _link.active == link_t::UNKNOWN)
        {
            return false; /* Optional UART discovery output. */
        }
        if (is_log)
        {
            ++edt_log_dropped_frames;
        }
        else
        {
            ++edt_scope_dropped_frames;
        }
        return false;
    }
    return true;
}

bool edt_scope_t::_send_frame(frame_type_t type, const uint8_t *payload, uint16_t len)
{
    return _send_frame_link(link_t::UNKNOWN, type, payload, len);
}

uint16_t edt_scope_t::_encode_config_payload(uint8_t *cfg) const
{
    std::memset(cfg, 0, MAX_CONFIG_PAYLOAD);
    cfg[0] = _ch.count;
    _put_u32(cfg + 1u, (_ch.rate_hz != 0u) ? _ch.rate_hz : MAX_RATE_HZ);
    cfg[5] = _ch.dynamic ? 2u : 1u;
    cfg[6] = _ch.dynamic ? 8u : 4u;

    if (_ch.dynamic)
    {
        _put_u32(cfg + 8u, _ch.generation);
        for (unsigned i = 0u; i < _ch.count; ++i)
        {
            _put_u32(cfg + 12u + 8u * i, _ch.dyn[i].addr);
            _put_u32(cfg + 16u + 8u * i, _ch.dyn[i].size);
        }
        return static_cast<uint16_t>(12u + 8u * _ch.count);
    }
    for (unsigned i = 0u; i < _ch.count; ++i)
    {
        _put_u32(cfg + 8u + 4u * i,
                 static_cast<uint32_t>(reinterpret_cast<uintptr_t>(_ch.sources[i])));
    }
    return static_cast<uint16_t>(8u + 4u * _ch.count);
}

/* ============================================================================
 * Sampling & RTT 4-slot batching layer
 * ========================================================================== */

uint16_t edt_scope_t::_read_scope_values(uint8_t *dst) const
{
    if (!_ch.dynamic)
    {
        const auto length = static_cast<uint16_t>(_ch.count * 4u);
        std::memcpy(dst, _ch.values, length);
        return length;
    }
    uint16_t length = 0u;
    for (unsigned i = 0u; i < _ch.count; ++i)
    {
        if (edt_scope_read_target(_ch.dyn[i].addr, dst + length, _ch.dyn[i].size) == 0)
        {
            return 0u;
        }
        length = static_cast<uint16_t>(length + _ch.dyn[i].size);
    }
    return length;
}

void edt_scope_t::_flush_scope_batch()
{
    const uint8_t mask = _batch.mask();
    if (mask == 0u)
    {
        return;
    }
    for (unsigned slot = 0u; slot < BATCH_SLOTS; ++slot)
    {
        if ((mask & (1u << slot)) == 0u)
        {
            std::memset(_batch.payload + BATCH_HDR_LEN + slot * _batch.width, 0, _batch.width);
        }
    }
    (void)_send_frame_link(link_t::RTT, frame_type_t::SCOPE_BATCH, _batch.payload,
                           static_cast<uint16_t>(BATCH_HDR_LEN + BATCH_SLOTS * _batch.width));
    _batch.reset();
}

void edt_scope_t::_collect_scope_batch(uint32_t index)
{
    const uint32_t number = index / BATCH_SLOTS;
    const unsigned slot   = index % BATCH_SLOTS;

    if (_batch.mask() != 0u && _batch.number != number)
    {
        _flush_scope_batch();
    }
    _batch.number     = number;
    _batch.payload[0] = static_cast<uint8_t>(number);
    _batch.payload[1] = static_cast<uint8_t>(number >> 8u);
    _batch.payload[2] = static_cast<uint8_t>(_ch.generation);

    uint8_t *dst = _batch.payload + BATCH_HDR_LEN + slot * _batch.width;
    if (_read_scope_values(dst) != 0u)
    {
        _batch.payload[BATCH_MASK_OFFSET] |= static_cast<uint8_t>(1u << slot);
    }
    if (slot == BATCH_SLOTS - 1u)
    {
        _flush_scope_batch();
    }
}

void edt_scope_t::_refresh_fixed_channels()
{
    if (_ch.dynamic)
    {
        return;
    }
    for (unsigned i = 0u; i < _ch.count; ++i)
    {
        if (_ch.sources[i] != nullptr)
        {
            _ch.values[i] = *_ch.sources[i];
        }
    }
}

void edt_scope_t::_send_uart_sample(uint32_t index)
{
    if (_ch.dynamic)
    {
        uint8_t payload[8u + MAX_CHANNELS * 8u];
        _put_u32(payload, index);
        _put_u32(payload + 4u, _ch.generation);
        const uint16_t length = _read_scope_values(payload + 8u);
        if (length == 0u)
        {
            ++edt_scope_dropped_frames;
            return;
        }
        (void)_send_frame_link(link_t::UART, frame_type_t::SCOPE_RAW, payload,
                               static_cast<uint16_t>(8u + length));
        return;
    }
    uint8_t payload[4u + sizeof(_ch.values)];
    _put_u32(payload, index);
    const uint16_t length = _read_scope_values(payload + 4u);
    (void)_send_frame_link(link_t::UART, frame_type_t::SCOPE_INDEXED, payload,
                           static_cast<uint16_t>(4u + length));
}

/* ============================================================================
 * Downlink control & host keepalive layer
 * ========================================================================== */

void edt_scope_t::_send_control_error(uint32_t id, ctrl_error_t code)
{
    uint8_t payload[5];
    _put_u32(payload, id);
    payload[4] = static_cast<uint8_t>(code);
    (void)_send_frame(frame_type_t::CONTROL_ERROR, payload, sizeof(payload));
}

bool edt_scope_t::_selection_matches(uint32_t id, uint32_t hz, unsigned count,
                                     const uint8_t *entries) const
{
    if (!_ch.dynamic || id != _ch.generation || hz != _ch.rate_hz || count != _ch.count)
    {
        return false;
    }
    for (unsigned i = 0u; i < count; ++i)
    {
        if (_ch.dyn[i].addr != _get_u32(entries + i * 8u) ||
            _ch.dyn[i].size != _get_u32(entries + 4u + i * 8u))
        {
            return false;
        }
    }
    return true;
}

void edt_scope_t::_apply_selection(const uint8_t *payload, size_t len)
{
    if (len < 12u)
    {
        return;
    }

    const uint32_t id    = _get_u32(payload + 4u);
    uint32_t hz          = _get_u32(payload + 8u);
    const unsigned count = payload[1];
    if (payload[0] != 1u || payload[2] != 0u || payload[3] != 0u || count > MAX_CHANNELS ||
        len != 12u + 8u * count || hz == 0u)
    {
        _send_control_error(id, ctrl_error_t::BAD_FORMAT);
        return;
    }

    const uint8_t *entries = payload + 12u;
    unsigned sample_width  = 0u;
    for (unsigned i = 0u; i < count; ++i)
    {
        const uint32_t addr = _get_u32(entries + i * 8u);
        const uint32_t size = _get_u32(entries + 4u + i * 8u);
        if (size != 1u && size != 2u && size != 4u && size != 8u)
        {
            _send_control_error(id, ctrl_error_t::BAD_SIZE);
            return;
        }
        if (edt_scope_address_valid(addr, size) == 0)
        {
            _send_control_error(id, ctrl_error_t::BAD_ADDR);
            return;
        }
        sample_width += size;
    }

    hz = (hz > MAX_RATE_HZ) ? MAX_RATE_HZ : hz;
    if (!_selection_matches(id, hz, count, entries))
    {
        _ch.dynamic    = true;
        _ch.generation = id;
        _ch.rate_hz    = hz;
        _ch.count      = static_cast<uint8_t>(count);
        for (unsigned i = 0u; i < count; ++i)
        {
            _ch.dyn[i].addr = _get_u32(entries + i * 8u);
            _ch.dyn[i].size = _get_u32(entries + 4u + i * 8u);
        }
        _sched.sent_config  = false;
        _sched.sample_index = 0u;
        _batch.width        = static_cast<uint8_t>(sample_width);
        _batch.reset();
    }
    _sched.config_dirty = true;
    _sched.rtt_cfg_sent = false;
}

void edt_scope_t::_note_host_activity(link_t src)
{
    if (_link.active != src)
    {
        _link.active        = src;
        _batch.reset();
        _sched.config_dirty = true;
        _sched.rtt_cfg_sent = false;
    }
    _link.hb_seen = true;
}

void edt_scope_t::_control_parse(ctrl_rx_t &rx, link_t src)
{
    uint8_t *buf = rx.buf;
    size_t len   = rx.len;

    while (len >= 2u)
    {
        if (buf[0] != SYNC0 || buf[1] != SYNC1)
        {
            std::memmove(buf, buf + 1u, --len);
            continue;
        }
        if (len < FRAME_HDR_LEN)
        {
            break;
        }

        const size_t payload_len = static_cast<size_t>(buf[4]) |
                                   (static_cast<size_t>(buf[5]) << 8u);
        if (payload_len > MAX_CTRL_PAYLOAD)
        {
            std::memmove(buf, buf + 1u, --len);
            continue;
        }
        const size_t total = payload_len + FRAME_OVERHEAD;
        if (len < total)
        {
            break;
        }

        if (!verify_frame_crc16(buf + 2u, static_cast<uint16_t>(payload_len + 6u)))
        {
            std::memmove(buf, buf + 1u, --len);
            continue;
        }

        const auto type = static_cast<frame_type_t>(buf[2]);
        if (type == frame_type_t::SELECT)
        {
            _note_host_activity(src);
            _apply_selection(buf + FRAME_HDR_LEN, payload_len);
        }
        else if (type == frame_type_t::HEARTBEAT && payload_len == 0u)
        {
            _note_host_activity(src);
        }
        len -= total;
        std::memmove(buf, buf + total, len);
    }
    rx.len = len;
}

void edt_scope_t::_poll_rtt_control()
{
    for (unsigned pass = 0u; pass < CTRL_POLL_PASSES; ++pass)
    {
        const size_t got =
            edt_rtt_read_down(_ctrl_rtt.buf + _ctrl_rtt.len, sizeof(_ctrl_rtt.buf) - _ctrl_rtt.len);
        _ctrl_rtt.len += got;
        _control_parse(_ctrl_rtt, link_t::RTT);
        if (got == 0u)
        {
            break;
        }
    }
}

bool edt_scope_t::_update_host_keepalive(uint32_t now_ms)
{
    if (_link.hb_seen)
    {
        _link.hb_seen      = false;
        _link.host_seen    = true;
        _link.last_host_ms = now_ms;
        _link.down         = false;
    }
    if (_link.host_seen && static_cast<uint32_t>(now_ms - _link.last_host_ms) > HOST_TIMEOUT_MS)
    {
        _link.down = true;
    }
    return !_link.down;
}

bool edt_scope_t::_service_config_sync(uint32_t now_ms)
{
    const bool need_config =
        !_sched.sent_config || _sched.config_dirty ||
        (_ch.count != 0u &&
         static_cast<uint32_t>(now_ms - _sched.last_config_ms) >= CONFIG_PERIOD_MS);

    if (need_config)
    {
        uint8_t cfg[MAX_CONFIG_PAYLOAD];
        const uint16_t length = _encode_config_payload(cfg);
        const bool ok         = _send_frame(frame_type_t::CONFIG, cfg, length);
        if (!_sched.sent_config)
        {
            if (!ok)
            {
                return false;
            }
            _sched.sent_config = true;
            _sched.start_ms    = now_ms;
        }
        if (!ok && _sched.config_dirty)
        {
            return false;
        }
        if (ok)
        {
            _sched.config_dirty = false;
        }
        _sched.last_config_ms      = now_ms;
        _sched.last_rtt_cfg_try_ms = now_ms;
    }
    else if (_link.active == link_t::UNKNOWN && !_sched.rtt_cfg_sent &&
             static_cast<uint32_t>(now_ms - _sched.last_rtt_cfg_try_ms) >= DISCOVERY_RTT_RETRY_MS)
    {
        uint8_t cfg[MAX_CONFIG_PAYLOAD];
        const uint16_t length = _encode_config_payload(cfg);
        (void)_send_frame_link(link_t::RTT, frame_type_t::CONFIG, cfg, length);
        _sched.last_rtt_cfg_try_ms = now_ms;
    }
    return true;
}

/* ============================================================================
 * Public C++ API
 * ========================================================================== */

void edt_scope_t::init(uint32_t rate_hz, uint8_t ch_count)
{
    _ch        = channel_cfg_t{};
    _sched     = schedule_state_t{};
    _batch     = batch_state_t{};
    _ctrl_rtt  = ctrl_rx_t{};
    _ctrl_uart = ctrl_rx_t{};
    _link      = link_state_t{};

    _ch.rate_hz         = (rate_hz == 0u || rate_hz > MAX_RATE_HZ) ? MAX_RATE_HZ : rate_hz;
    _ch.count           = (ch_count > MAX_CHANNELS) ? MAX_CHANNELS : ch_count;
    _ch.dynamic         = (ch_count == 0u);
    _sched.config_dirty = true;
    _batch.width        = static_cast<uint8_t>(_ch.count * 4u);

    edt_scope_dropped_frames = 0u;
    edt_log_dropped_frames   = 0u;
}

void edt_scope_t::bind_channel(uint8_t idx, const volatile float *source)
{
    if (idx < _ch.count && _ch.sources[idx] != source)
    {
        _ch.sources[idx]    = source;
        _batch.reset();
        _sched.config_dirty = true;
        _sched.rtt_cfg_sent = false;
    }
}

void edt_scope_t::set_channel(uint8_t idx, float value)
{
    if (idx < _ch.count)
    {
        _ch.values[idx] = value;
    }
}

bool edt_scope_t::is_host_link_down() const
{
    return _link.down;
}

void edt_scope_t::send_log(const char *text)
{
    if (_link.down || text == nullptr)
    {
        return;
    }
    uint16_t n = 0u;
    while (n < MAX_LOG_PAYLOAD && text[n] != '\0')
    {
        ++n;
    }
    (void)_send_frame(frame_type_t::LOG, reinterpret_cast<const uint8_t *>(text), n);
}

void edt_scope_t::control_feed(const uint8_t *data, size_t len)
{
    if (data == nullptr || len == 0u)
    {
        return;
    }
    while (len > 0u)
    {
        size_t space = sizeof(_ctrl_uart.buf) - _ctrl_uart.len;
        if (space == 0u)
        {
            std::memmove(_ctrl_uart.buf, _ctrl_uart.buf + 1u, --_ctrl_uart.len);
            space = 1u;
        }
        const size_t take = (len < space) ? len : space;
        std::memcpy(_ctrl_uart.buf + _ctrl_uart.len, data, take);
        _ctrl_uart.len += take;
        data += take;
        len -= take;
        _control_parse(_ctrl_uart, link_t::UART);
    }
}

void edt_scope_t::task(uint32_t now_ms)
{
    _poll_rtt_control();
    edt_uart_poll_control();

    if (!_update_host_keepalive(now_ms))
    {
        _batch.reset();
        return;
    }
    if (!_service_config_sync(now_ms))
    {
        return;
    }
    if (_ch.count == 0u)
    {
        return;
    }

    const auto index = static_cast<uint32_t>(
        (static_cast<uint64_t>(now_ms - _sched.start_ms) * _ch.rate_hz) / 1000u);
    if (index == _sched.sample_index)
    {
        return;
    }
    _sched.sample_index = index;

    _refresh_fixed_channels();
    if (_link.active != link_t::UART)
    {
        _collect_scope_batch(index);
    }
    if (_link.active != link_t::RTT)
    {
        _send_uart_sample(index);
    }
}

} // namespace pyro

/* ============================================================================
 * C compatibility forwarding API
 * ========================================================================== */

extern "C" {

void edt_scope_init(uint32_t rate_hz, uint8_t ch_count)
{
    pyro::edt_scope_t::instance().init(rate_hz, ch_count);
}

void edt_scope_bind_channel(uint8_t idx, const volatile float *source)
{
    pyro::edt_scope_t::instance().bind_channel(idx, source);
}

void edt_scope_set_channel(uint8_t idx, float value)
{
    pyro::edt_scope_t::instance().set_channel(idx, value);
}

void edt_scope_task(uint32_t now_ms)
{
    pyro::edt_scope_t::instance().task(now_ms);
}

void edt_log_send(const char *text)
{
    pyro::edt_scope_t::instance().send_log(text);
}

void edt_scope_control_feed(const uint8_t *data, size_t len)
{
    pyro::edt_scope_t::instance().control_feed(data, len);
}

int edt_scope_host_link_down(void)
{
    return pyro::edt_scope_t::instance().is_host_link_down() ? 1 : 0;
}

} // extern "C"
