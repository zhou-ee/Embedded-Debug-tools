/* Native producer regression: fake transport, no target/probe attached. */
#include "edt_scope.h"
#include "edt_rtt.h"
#include <cassert>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>

static uint8_t last[268];
static unsigned writes, failed;
static uint8_t uart_last[208];
static unsigned uart_writes, uart_enabled, uart_last_error;
static uint8_t down[256], config[84];
static size_t down_len, down_pos, fragment = 256;
static unsigned target_reads, last_error;
static uint8_t memory[8][8];

extern "C" {
extern volatile uint32_t edt_scope_dropped_frames;

static size_t capture(const uint8_t *frame, size_t n)
{
    ++writes;
    assert(n >= 8u && n == 8u + frame[4] + (static_cast<unsigned>(frame[5]) << 8u));
    assert(frame[0] == 0xA5u && frame[1] == 0x5Au);
    assert(frame[2] != 5u && frame[2] != 6u); /* RTT never emits the UART sample formats. */
    assert(n <= sizeof(last));
    std::memcpy(last, frame, n);
    if (frame[2] == 2u) std::memcpy(config, frame, n);
    if (frame[2] == 0x11u) last_error = frame[10];
    if (failed)
    {
        --failed;
        return 0u;
    }
    return n;
}

size_t edt_rtt_write(const uint8_t *p, size_t n) { return capture(p, n); }
size_t edt_rtt_write_log(const uint8_t *p, size_t n) { return capture(p, n); }

size_t edt_uart_send(const uint8_t *p, size_t n)
{
    if (!uart_enabled) return 0u;
    ++uart_writes;
    assert(n >= 8u && n == 8u + p[4] + (static_cast<unsigned>(p[5]) << 8u));
    assert(p[0] == 0xA5u && p[1] == 0x5Au);
    assert(n <= sizeof(uart_last));
    std::memcpy(uart_last, p, n);
    if (p[2] == 2u) std::memcpy(config, p, n);
    if (p[2] == 0x11u) uart_last_error = p[10];
    return n;
}

size_t edt_rtt_read_down(uint8_t *p, size_t n)
{
    size_t count = down_len - down_pos;
    if (count > n) count = n;
    if (count > fragment) count = fragment;
    std::memcpy(p, down + down_pos, count);
    down_pos += count;
    return count;
}

int edt_scope_address_valid(uint32_t addr, uint32_t size)
{
    return (addr >= 0x20001000u && addr + size <= 0x20001040u) ? 1 : 0;
}

int edt_scope_read_target(uint32_t addr, uint8_t *p, uint32_t n)
{
    ++target_reads;
    const unsigned channel = (addr - 0x20001000u) / 8u;
    std::memcpy(p, memory[channel], n);
    return 1;
}
} // extern "C"

/* CRC-16/MCRF4XX (init=0xFFFF, reflected poly=0x8408), matching pyro_crc. */
static uint16_t crc(const uint8_t *data, size_t n)
{
    uint16_t c = 0xFFFFu;
    while (n-- > 0u)
    {
        c ^= static_cast<uint16_t>(*data++);
        for (unsigned b = 0u; b < 8u; ++b)
        {
            c = (c & 1u) ? static_cast<uint16_t>((c >> 1u) ^ 0x8408u)
                         : static_cast<uint16_t>(c >> 1u);
        }
    }
    return c;
}

static void put32(uint8_t *p, uint32_t value) { std::memcpy(p, &value, 4u); }

static size_t build_select_frame(uint8_t *out, uint32_t id, uint32_t hz, unsigned count,
                                 const unsigned *order, uint32_t bad_addr0)
{
    const size_t len = 20u + 8u * count;
    std::memset(out, 0, len);
    out[0] = 0xA5u;
    out[1] = 0x5Au;
    out[2] = 0x10u;
    out[4] = static_cast<uint8_t>(12u + 8u * count);
    out[6] = 1u;
    out[7] = static_cast<uint8_t>(count);
    put32(out + 10u, id);
    put32(out + 14u, hz);
    for (unsigned i = 0u; i < count; ++i)
    {
        const uint32_t addr = (i == 0u && bad_addr0 != 0u) ? bad_addr0 : (0x20001000u + 8u * order[i]);
        put32(out + 18u + 8u * i, addr);
        put32(out + 22u + 8u * i, 4u);
    }
    const uint16_t c = crc(out + 2u, len - 4u);
    std::memcpy(out + len - 2u, &c, 2u);
    return len;
}

static size_t build_heartbeat_frame(uint8_t *out)
{
    std::memset(out, 0, 8u);
    out[0] = 0xA5u;
    out[1] = 0x5Au;
    out[2] = 0x12u;
    const uint16_t c = crc(out + 2u, 4u);
    std::memcpy(out + 6u, &c, 2u);
    return 8u;
}

static void select_vars(uint32_t id, uint32_t hz, unsigned count, const unsigned *order)
{
    std::memset(down, 0, sizeof(down));
    down_pos = 0u;
    down_len = build_select_frame(down, id, hz, count, order, 0u);
}

static void assert_batch(unsigned number, unsigned generation, unsigned mask)
{
    assert(last[2] == 0x07u && last[4] == 52u && last[5] == 0u);
    assert((last[6] | (static_cast<unsigned>(last[7]) << 8u)) == number);
    assert(last[8] == generation && last[9] == mask);
    assert(crc(last + 2u, 56u) == (last[58] | (static_cast<unsigned>(last[59]) << 8u)));
}

static void test_scope_batches()
{
    const unsigned order[] = {0u, 1u, 2u};
    uint32_t start         = 2000u;
    auto &scope            = pyro::edt_scope_t::instance();
    scope.init(1000u, 0u);
    writes = failed = uart_enabled = 0u;
    std::memset(memory, 0x21, sizeof(memory));
    select_vars(0x12Au, 1000u, 3u, order);
    fragment   = 7u;
    config[13] = 0u;
    for (;;)
    {
        scope.task(start);
        if (config[6] == 3u) break;
        assert(++start < 2004u);
    }
    fragment = 256u;
    assert(last[2] == 2u && config[13] == 1u);

    const unsigned before = writes;
    scope.task(start + 1u);
    assert(writes == before);
    scope.task(start + 3u);
    assert_batch(0u, 0x2Au, 0x0Au);
    for (unsigned slot = 0u; slot < 4u; ++slot)
        for (unsigned byte = 0u; byte < 12u; ++byte)
            assert(last[10u + slot * 12u + byte] == ((slot & 1u) ? 0x21u : 0u));

    scope.task(start + 4u); // Partial old window.
    select_vars(0x22Au, 1000u, 3u, order); // Same low byte, different full generation.
    const uint32_t next = start + 5u;
    scope.task(next);
    assert(last[2] == 2u && config[13] == 1u && config[15] == 2u);
    scope.task(next + 1u);
    select_vars(0x22Au, 1000u, 3u, order); // Repeated SELECT preserves the partial window.
    scope.task(next + 2u);
    scope.task(next + 3u);
    assert_batch(0u, 0x2Au, 0x0Eu);

    const uint32_t before_wrap = next + 65535u * 4u;
    down_pos = 0u;
    down_len = build_heartbeat_frame(down);
    scope.task(before_wrap);
    for (uint32_t tick = 1u; tick <= 3u; ++tick) scope.task(before_wrap + tick);
    assert_batch(65535u, 0x2Au, 0x0Fu);
    for (uint32_t tick = 4u; tick <= 7u; ++tick) scope.task(before_wrap + tick);
    assert_batch(0u, 0x2Au, 0x0Fu);

    for (uint32_t tick = 8u; tick <= 10u; ++tick) scope.task(before_wrap + tick);
    failed = 1u;
    scope.task(before_wrap + 11u);
    assert(edt_scope_dropped_frames == 1u);
    for (uint32_t tick = 12u; tick <= 15u; ++tick) scope.task(before_wrap + tick);
    assert_batch(2u, 0x2Au, 0x0Fu);

    select_vars(0x22Au, 1000u, 3u, order);
    scope.task(before_wrap + 16u);
    assert(last[2] == 2u && config[13] == 1u);
    for (uint32_t tick = 17u; tick <= 19u; ++tick) scope.task(before_wrap + tick);
    assert_batch(3u, 0x2Au, 0x0Fu);
}

int main()
{
    /* Verify standard CRC-16/MCRF4XX check vector (matching pyro_crc). */
    const uint8_t check_vec[] = {'1', '2', '3', '4', '5', '6', '7', '8', '9'};
    assert(crc(check_vec, sizeof(check_vec)) == 0x6F91u);

    edt_scope_init(1000u, 3u);
    edt_scope_set_channel(0u, 1.25f);
    edt_scope_set_channel(1u, 2.5f);
    edt_scope_set_channel(2u, 5.0f);
    failed = 1u;
    edt_scope_task(10u);
    assert(writes == 1u && last[2] == 2u);
    edt_scope_task(11u);
    assert(writes == 2u && last[2] == 2u && config[13] == 1u); /* CONFIG must retry */
    edt_scope_task(12u);
    edt_scope_task(12u);
    assert(writes == 2u);
    edt_scope_task(14u);
    assert_batch(0u, 0u, 0x0Au); /* no fabricated catch-up readings */
    float v = 0.0f;
    std::memcpy(&v, last + 10u + 12u, 4u);
    assert(v == 1.25f);
    edt_scope_task(15u);
    failed = 1u;
    edt_scope_task(18u);
    assert(edt_scope_dropped_frames == 2u);
    edt_scope_task(19u);
    const unsigned before = writes;
    edt_scope_task(1012u);
    assert(writes == before + 2u); /* periodic CONFIG plus the surviving partial batch */
    assert_batch(2u, 0u, 0x01u);

    writes       = 0u;
    uart_enabled = 1u;
    edt_scope_init(200u, 3u);
    edt_scope_task(1000u);
    edt_scope_task(1004u);
    assert(writes == 1u);
    edt_scope_task(1005u);
    assert(writes == 1u);
    edt_log_send("alive");
    assert(last[2] == 4u && last[3] == 0u);
    edt_scope_task(1015u);
    assert_batch(0u, 0u, 0x0Au);
    assert(last[3] == 1u); /* UART discovery and LOG must not consume RTT scope SEQ. */
    assert(uart_last[2] == 5u && uart_last[3] == 2u);
    uart_enabled = 0u;

    /* Generic dynamic scope: no variables registered in firmware. */
    edt_scope_init(1000u, 0u);
    writes = target_reads = last_error = 0u;
    for (unsigned i = 0u; i < 8u; ++i)
    {
        const float value = static_cast<float>(i + 1u);
        std::memcpy(memory[i], &value, 4u);
    }
    const unsigned order[8] = {3u, 0u, 1u, 2u, 4u, 5u, 6u, 7u};
    select_vars(42u, 1000u, 4u, order);
    fragment = 1u;
    for (uint32_t ms = 2000u; ms < 2013u; ++ms) edt_scope_task(ms);
    fragment = 256u;
    edt_scope_task(2013u);
    edt_scope_task(2014u);
    edt_scope_task(2015u);
    assert(last[2] == 7u && last[4] == 68u && last[8] == 42u && last[9] == 0x0Eu);
    uint32_t id = 0u;
    std::memcpy(&id, config + 14u, 4u);
    assert(id == 42u);
    std::memcpy(&v, last + 10u + 16u, 4u);
    assert(v == 4.0f);
    std::memcpy(&v, last + 14u + 16u, 4u);
    assert(v == 1.0f);
    assert(config[6] == 4u && config[11] == 2u && config[12] == 8u && config[13] == 1u);

    select_vars(43u, 1000u, 8u, order);
    edt_scope_task(2017u);
    for (uint32_t tick = 2018u; tick <= 2020u; ++tick) edt_scope_task(tick);
    assert(last[2] == 7u && last[4] == 132u && last[8] == 43u && last[9] == 0x0Eu);
    std::memcpy(&v, last + 10u + 32u + 7u * 4u, 4u);
    assert(v == 8.0f);

    unsigned reads_before = target_reads;
    select_vars(44u, 1000u, 1u, order);
    put32(down + 18u, 0x40000000u);
    const uint16_t c = crc(down + 2u, down_len - 4u);
    std::memcpy(down + down_len - 2u, &c, 2u);
    edt_scope_task(2020u);
    assert(last_error == 2u && target_reads == reads_before);

    select_vars(45u, 250u, 8u, order);
    edt_scope_task(2021u);
    uint32_t rate = 0u;
    std::memcpy(&rate, config + 7u, 4u);
    assert(rate == 250u);
    edt_scope_task(2024u);
    assert(target_reads == reads_before);
    edt_scope_task(2025u);
    assert(target_reads == reads_before + 8u);

    select_vars(46u, 5000u, 8u, order);
    edt_scope_task(2026u);
    std::memcpy(&rate, config + 7u, 4u);
    assert(rate == 1000u);
    edt_scope_task(2027u);
    assert(target_reads == reads_before + 16u);

    /* Each RTT preset stays on the 1 ms task grid without alternating gaps. */
    const uint32_t rates[]   = {1000u, 500u, 200u, 100u};
    const uint32_t periods[] = {1u, 2u, 5u, 10u};
    uint32_t now             = 2028u;
    for (size_t i = 0u; i < sizeof(rates) / sizeof(rates[0]); ++i)
    {
        select_vars(47u + static_cast<uint32_t>(i), rates[i], 8u, order);
        edt_scope_task(now);
        std::memcpy(&rate, config + 7u, 4u);
        assert(rate == rates[i]);
        reads_before = target_reads;
        for (uint32_t tick = 1u; tick <= 3u * periods[i]; ++tick)
        {
            edt_scope_task(now + tick);
            assert(target_reads == reads_before + (tick / periods[i]) * 8u);
        }
        assert(last[2] == 7u && last[8] == 47u + i && last[9] == 0x0Eu);
        now += 3u * periods[i] + 1u;
    }

    select_vars(51u, 1000u, 0u, order);
    edt_scope_task(now);
    reads_before = target_reads;
    edt_scope_task(now + 2u);
    assert(target_reads == reads_before && config[6] == 0u);

    /* 1. 发现阶段（host_link == UNKNOWN）：UART 悬空发送成功时，若 RTT 缓冲瞬态满仍应单独补发 RTT CONFIG */
    edt_scope_init(1000u, 0u);
    writes = uart_writes = failed = 0u;
    uart_enabled                  = 1u;
    failed                        = 1u;
    edt_scope_task(100u);
    assert(uart_writes == 1u && writes == 1u && uart_last[2] == 2u && uart_last[13] == 0u);
    edt_scope_task(250u);
    assert(writes == 1u && uart_writes == 1u);
    edt_scope_task(300u);
    assert(writes == 2u && last[2] == 2u && last[13] == 1u && uart_writes == 1u);
    edt_scope_task(600u);
    assert(writes == 2u && uart_writes == 1u);

    /* 2. 链路切换 RTT → UART 时，非法 SELECT 的 CONTROL_ERROR 必须回往新链路（UART） */
    select_vars(60u, 1000u, 1u, order);
    edt_scope_task(700u);
    const unsigned rtt_before  = writes;
    const unsigned uart_before = uart_writes;
    uart_last_error = last_error = 0u;
    uint8_t bad_uart_sel[64];
    const size_t bad_len = build_select_frame(bad_uart_sel, 61u, 1000u, 1u, order, 0x40000000u);
    edt_scope_control_feed(bad_uart_sel, bad_len);
    assert(uart_last_error == 2u && uart_writes == uart_before + 1u);
    assert(writes == rtt_before && last_error == 0u);

    /* 3. control_feed 喂入超出 128B 缓冲的噪声 + 尾随有效 SELECT 帧不得截断丢失 */
    uint8_t noisy[220];
    std::memset(noisy, 0xFF, 160u);
    noisy[20] = 0xA5u;
    noisy[21] = 0x5Au;
    noisy[22] = 0x10u;
    noisy[24] = 12u;
    const size_t good_len = build_select_frame(noisy + 160u, 99u, 500u, 1u, order, 0u);
    edt_scope_control_feed(noisy, 160u + good_len);
    edt_scope_task(800u);
    uint32_t cfg_rate = 0u, cfg_gen = 0u;
    std::memcpy(&cfg_rate, config + 7u, 4u);
    std::memcpy(&cfg_gen, config + 14u, 4u);
    assert(config[6] == 1u && config[13] == 0u && cfg_rate == 500u && cfg_gen == 99u);
    edt_scope_task(802u);
    assert(uart_last[2] == 6u && writes == rtt_before);

    /* 4. now_ms == 0 收到首帧心跳后，6s 断连看门狗仍必须生效，且心跳可唤醒、init 复位全状态 */
    uart_enabled = 0u;
    edt_scope_init(1000u, 1u);
    edt_scope_set_channel(0u, 3.5f);
    down_pos = 0u;
    down_len = build_heartbeat_frame(down);
    edt_scope_task(0u);
    assert(edt_scope_host_link_down() == 0);
    edt_scope_task(6000u);
    assert(edt_scope_host_link_down() == 0);
    const unsigned writes_at_timeout = writes;
    edt_scope_task(6001u);
    assert(edt_scope_host_link_down() == 1);
    edt_log_send("muted_while_down");
    assert(writes == writes_at_timeout);
    down_pos = 0u;
    down_len = build_heartbeat_frame(down);
    edt_scope_task(7000u);
    assert(edt_scope_host_link_down() == 0);
    assert(writes > writes_at_timeout);
    edt_scope_task(13001u);
    assert(edt_scope_host_link_down() == 1);
    edt_scope_init(1000u, 1u);
    assert(edt_scope_host_link_down() == 0);

    test_scope_batches();
    std::puts("producer regressions passed");
    return 0;
}
