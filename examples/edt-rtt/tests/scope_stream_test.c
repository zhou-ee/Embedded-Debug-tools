/* Native producer regression: fake transport, no target/probe attached. */
#include "edt_scope.h"
#include <assert.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
static uint8_t last[268];
static unsigned writes, failed;
static uint8_t uart_last[208];
static unsigned uart_writes, uart_enabled, uart_last_error;
static uint8_t down[256], config[84];
static size_t down_len, down_pos, fragment = 256;
static unsigned target_reads, last_error;
static uint8_t memory[8][8];
extern volatile uint32_t edt_scope_dropped_frames;
static size_t capture(const uint8_t* frame, size_t n) {
  ++writes;
  assert(n >= 8 && n == 8u + frame[4] + ((unsigned)frame[5] << 8));
  assert(frame[0] == 0xa5 && frame[1] == 0x5a);
  assert(n <= sizeof(last));
  memcpy(last, frame, n);
  if (frame[2] == 2) memcpy(config, frame, n);
  if (frame[2] == 0x11) last_error = frame[10];
  if (failed) { --failed; return 0; }
  return n;
}
size_t edt_rtt_write(const uint8_t* p, size_t n) { return capture(p, n); }
size_t edt_rtt_write_log(const uint8_t* p, size_t n) { return capture(p, n); }
size_t edt_uart_send(const uint8_t* p, size_t n) {
  if (!uart_enabled) return 0;
  ++uart_writes;
  assert(n >= 8 && n == 8u + p[4] + ((unsigned)p[5] << 8));
  assert(p[0] == 0xa5 && p[1] == 0x5a);
  assert(n <= sizeof(uart_last));
  memcpy(uart_last, p, n);
  if (p[2] == 2) memcpy(config, p, n);
  if (p[2] == 0x11) uart_last_error = p[10];
  return n;
}
size_t edt_rtt_read_down(uint8_t* p, size_t n) {
  size_t count = down_len - down_pos;
  if (count > n) count = n;
  if (count > fragment) count = fragment;
  memcpy(p, down + down_pos, count); down_pos += count; return count;
}
int edt_scope_address_valid(uint32_t addr, uint32_t size) {
  return addr >= 0x20001000u && addr + size <= 0x20001040u;
}
int edt_scope_read_target(uint32_t addr, uint8_t* p, uint32_t n) {
  ++target_reads; unsigned channel = (addr - 0x20001000u) / 8;
  memcpy(p, memory[channel], n); return 1;
}
static uint16_t crc(const uint8_t* data, size_t n) {
  uint16_t c = 0xffff;
  while (n--) { c ^= (uint16_t)*data++ << 8;
    for (unsigned b = 0; b < 8; ++b) c = c & 0x8000 ? (uint16_t)((c << 1) ^ 0x1021) : (uint16_t)(c << 1); }
  return c;
}
static void put32(uint8_t* p, uint32_t value) { memcpy(p, &value, 4); }
static size_t build_select_frame(uint8_t* out, uint32_t id, uint32_t hz, unsigned count,
                                 const unsigned* order, uint32_t bad_addr0) {
  size_t len = 20u + 8u * count;
  memset(out, 0, len);
  out[0] = 0xa5; out[1] = 0x5a; out[2] = 0x10; out[4] = (uint8_t)(12u + 8u * count);
  out[6] = 1; out[7] = (uint8_t)count; put32(out + 10, id); put32(out + 14, hz);
  for (unsigned i = 0; i < count; ++i) {
    uint32_t addr = (i == 0 && bad_addr0) ? bad_addr0 : (0x20001000u + 8u * order[i]);
    put32(out + 18 + 8 * i, addr);
    put32(out + 22 + 8 * i, 4);
  }
  uint16_t c = crc(out + 2, len - 4);
  memcpy(out + len - 2, &c, 2);
  return len;
}
static size_t build_heartbeat_frame(uint8_t* out) {
  memset(out, 0, 8);
  out[0] = 0xa5; out[1] = 0x5a; out[2] = 0x12;
  uint16_t c = crc(out + 2, 4);
  memcpy(out + 6, &c, 2);
  return 8;
}
static void select_vars(uint32_t id, uint32_t hz, unsigned count, const unsigned* order) {
  memset(down, 0, sizeof(down)); down_pos = 0;
  down_len = build_select_frame(down, id, hz, count, order, 0);
}

static void select_batches(uint32_t id, const unsigned* order) {
  down_pos = 0;
  memset(down, 0, 12);
  down[0] = 0xa5; down[1] = 0x5a; down[2] = 0x13; down[4] = 4;
  put32(down + 6, id);
  uint16_t checksum = crc(down + 2, 8);
  memcpy(down + 10, &checksum, 2);
  down_len = 12 + build_select_frame(down + 12, id, 1000, 3, order, 0);
}

static void assert_batch(unsigned number, unsigned generation, unsigned mask) {
  assert(last[2] == 0x07 && last[4] == 52 && last[5] == 0);
  assert((last[6] | ((unsigned)last[7] << 8)) == number);
  assert(last[8] == generation && last[9] == mask);
  assert(crc(last + 2, 56) == (last[58] | ((unsigned)last[59] << 8)));
}

static void test_scope_batches(void) {
  const unsigned order[] = {0, 1, 2};
  uint32_t start = 2000;
  edt_scope_init(1000, 0);
  writes = failed = uart_enabled = 0;
  memset(memory, 0x21, sizeof(memory));
  select_batches(0x12a, order);
  fragment = 7;
  config[13] = 0;
  for (;;) {
    edt_scope_task(start);
    if (config[13] == 1) break;
    assert(++start < 2004);
  }
  fragment = 256;
  assert(last[2] == 2 && config[13] == 1);

  unsigned before = writes;
  edt_scope_task(start + 1);
  assert(writes == before);
  edt_scope_task(start + 3);
  assert_batch(0, 0x2a, 0x0a);
  for (unsigned slot = 0; slot < 4; ++slot)
    for (unsigned byte = 0; byte < 12; ++byte)
      assert(last[10 + slot * 12 + byte] == ((slot & 1) ? 0x21 : 0));

  edt_scope_task(start + 4); // Partial old window.
  select_batches(0x22a, order); // Same low byte, different full generation.
  const uint32_t next = start + 5;
  edt_scope_task(next);
  assert(last[2] == 2 && config[13] == 1 && config[15] == 2);
  edt_scope_task(next + 1);
  select_batches(0x22a, order); // Repeated SELECT preserves the partial window.
  edt_scope_task(next + 2);
  edt_scope_task(next + 3);
  assert_batch(0, 0x2a, 0x0e);

  const uint32_t before_wrap = next + 65535u * 4u;
  down_pos = 0; down_len = build_heartbeat_frame(down);
  edt_scope_task(before_wrap);
  for (uint32_t tick = 1; tick <= 3; ++tick) edt_scope_task(before_wrap + tick);
  assert_batch(65535, 0x2a, 0x0f);
  for (uint32_t tick = 4; tick <= 7; ++tick) edt_scope_task(before_wrap + tick);
  assert_batch(0, 0x2a, 0x0f);

  for (uint32_t tick = 8; tick <= 10; ++tick) edt_scope_task(before_wrap + tick);
  failed = 1;
  edt_scope_task(before_wrap + 11);
  assert(edt_scope_dropped_frames == 1);
  for (uint32_t tick = 12; tick <= 15; ++tick) edt_scope_task(before_wrap + tick);
  assert_batch(2, 0x2a, 0x0f);

  select_vars(0x22a, 1000, 3, order); // An unprefixed legacy SELECT restores single samples.
  edt_scope_task(before_wrap + 16);
  assert(last[2] == 2 && config[13] == 0);
  edt_scope_task(before_wrap + 17);
  assert(last[2] == 6);
}
static uint32_t index(void) {
  return last[6] | ((uint32_t)last[7] << 8) | ((uint32_t)last[8] << 16) | ((uint32_t)last[9] << 24);
}
int main(void) {
  edt_scope_init(1000, 3);
  edt_scope_set_channel(0, 1.25f);
  edt_scope_set_channel(1, 2.5f);
  edt_scope_set_channel(2, 5.0f);
  failed = 1; edt_scope_task(10);
  assert(writes == 1 && last[2] == 2);
  edt_scope_task(11);
  assert(writes == 2 && last[2] == 2); /* CONFIG must retry */
  edt_scope_task(12);
  assert(writes == 3 && last[2] == 5 && last[4] == 16 && index() == 1);
  float v; memcpy(&v, last + 10, 4); assert(v == 1.25f);
  edt_scope_task(12); assert(writes == 3);
  edt_scope_task(15); assert(index() == 4); /* no fabricated catch-up readings */
  failed = 1; edt_scope_task(16); assert(edt_scope_dropped_frames == 2);
  edt_scope_task(17); assert(index() == 6); /* loss remains visible */
  unsigned before = writes; edt_scope_task(1012);
  assert(writes == before + 2 && index() == 1001); /* periodic CONFIG plus sample */
  writes = 0; edt_scope_init(200, 3); edt_scope_task(1000);
  edt_scope_task(1004); assert(writes == 1);
  edt_scope_task(1005); assert(index() == 1 && last[3] == 1);
  edt_log_send("alive"); assert(last[2] == 4 && last[3] == 0);
  edt_scope_task(1015); assert(index() == 3 && last[3] == 2);
  /* Generic dynamic scope: no variables registered in firmware. */
  edt_scope_init(1000, 0); writes = target_reads = last_error = 0;
  for (unsigned i = 0; i < 8; ++i) { float value = (float)(i + 1); memcpy(memory[i], &value, 4); }
  const unsigned order[8] = {3, 0, 1, 2, 4, 5, 6, 7};
  select_vars(42, 1000, 4, order); fragment = 1;
  for (uint32_t ms = 2000; ms < 2013; ++ms) edt_scope_task(ms);
  fragment = 256; edt_scope_task(2013); edt_scope_task(2014);
  assert(last[2] == 6 && last[4] == 24);
  uint32_t id; memcpy(&id, last + 10, 4); assert(id == 42);
  memcpy(&v, last + 14, 4); assert(v == 4.0f);
  memcpy(&v, last + 18, 4); assert(v == 1.0f);
  assert(config[6] == 4 && config[11] == 2 && config[12] == 8);
  uint32_t before_index = index(); select_vars(42, 1000, 4, order); edt_scope_task(2015);
  assert(index() == before_index + 1);
  select_vars(43, 1000, 8, order); edt_scope_task(2016); edt_scope_task(2017);
  assert(last[2] == 6 && last[4] == 40 && index() == 1);
  memcpy(&v, last + 14 + 7 * 4, 4); assert(v == 8.0f);
  unsigned reads_before = target_reads;
  select_vars(44, 1000, 1, order); put32(down + 18, 0x40000000);
  uint16_t c = crc(down + 2, down_len - 4); memcpy(down + down_len - 2, &c, 2);
  edt_scope_task(2017); assert(last_error == 2 && target_reads == reads_before);
  select_vars(45, 250, 8, order); edt_scope_task(2018);
  uint32_t rate; memcpy(&rate, config + 7, 4); assert(rate == 250);
  edt_scope_task(2021); assert(target_reads == reads_before);
  edt_scope_task(2022); assert(target_reads == reads_before + 8 && index() == 1);
  select_vars(46, 5000, 8, order); edt_scope_task(2023);
  memcpy(&rate, config + 7, 4); assert(rate == 1000);
  edt_scope_task(2024); assert(index() == 1 && target_reads == reads_before + 16);

  /* Each RTT preset stays on the 1 ms task grid without alternating gaps. */
  const uint32_t rates[] = {1000, 500, 200, 100};
  const uint32_t periods[] = {1, 2, 5, 10};
  uint32_t now = 2025;
  for (size_t i = 0; i < sizeof(rates) / sizeof(rates[0]); ++i) {
    select_vars(47 + (uint32_t)i, rates[i], 8, order);
    edt_scope_task(now);
    memcpy(&rate, config + 7, 4); assert(rate == rates[i]);
    reads_before = target_reads;
    for (uint32_t tick = 1; tick <= 2 * periods[i]; ++tick) {
      edt_scope_task(now + tick);
      assert(target_reads == reads_before + (tick / periods[i]) * 8);
    }
    assert(index() == 2);
    now += 2 * periods[i] + 1;
  }

  select_vars(51, 1000, 0, order); edt_scope_task(now); reads_before = target_reads;
  edt_scope_task(now + 2); assert(target_reads == reads_before && config[6] == 0);

  /* 1. 发现阶段（host_link == 0）：UART 悬空发送成功时，若 RTT 缓冲瞬态满仍应单独补发 RTT CONFIG */
  edt_scope_init(1000, 0);
  writes = uart_writes = failed = 0;
  uart_enabled = 1;
  failed = 1; /* 首次 RTT 写入失败，UART 写入成功 */
  edt_scope_task(100);
  assert(uart_writes == 1 && writes == 1 && uart_last[2] == 2);
  edt_scope_task(250); /* 未满 200ms 补发间隔 */
  assert(writes == 1 && uart_writes == 1);
  edt_scope_task(300); /* 满 200ms：仅向 RTT 补发 CONFIG，不打扰 UART */
  assert(writes == 2 && last[2] == 2 && uart_writes == 1);
  edt_scope_task(600); /* RTT 已成功送达，不再重复补发 */
  assert(writes == 2 && uart_writes == 1);

  /* 2. 链路切换 RTT → UART 时，非法 SELECT 的 CONTROL_ERROR 必须回往新链路（UART）而非旧链路（RTT） */
  select_vars(60, 1000, 1, order);
  edt_scope_task(700); /* 在 RTT 建立会话：host_link = 1 */
  unsigned rtt_before = writes;
  unsigned uart_before = uart_writes;
  uart_last_error = 0; last_error = 0;
  uint8_t bad_uart_sel[64];
  size_t bad_len = build_select_frame(bad_uart_sel, 61, 1000, 1, order, 0x40000000u);
  edt_scope_control_feed(bad_uart_sel, bad_len);
  assert(uart_last_error == 2 && uart_writes == uart_before + 1);
  assert(writes == rtt_before && last_error == 0);

  /* 3. edt_scope_control_feed 喂入超出 128B 缓冲的噪声 + 尾随有效 SELECT 帧不得截断丢失 */
  uint8_t noisy[220];
  memset(noisy, 0xFF, 160);
  noisy[20] = 0xA5; noisy[21] = 0x5A; noisy[22] = 0x10; noisy[24] = 12; /* 伪同步噪声 */
  size_t good_len = build_select_frame(noisy + 160, 99, 500, 1, order, 0);
  edt_scope_control_feed(noisy, 160u + good_len);
  edt_scope_task(800);
  uint32_t cfg_rate = 0, cfg_gen = 0;
  memcpy(&cfg_rate, config + 7, 4);
  memcpy(&cfg_gen, config + 14, 4);
  assert(config[6] == 1 && cfg_rate == 500 && cfg_gen == 99);

  /* 4. now_ms == 0 收到首帧心跳后，6s 断连看门狗仍必须生效，且心跳可唤醒、init 复位全状态 */
  uart_enabled = 0;
  edt_scope_init(1000, 1);
  edt_scope_set_channel(0, 3.5f);
  down_pos = 0; down_len = build_heartbeat_frame(down);
  edt_scope_task(0);
  assert(edt_scope_host_link_down() == 0);
  edt_scope_task(6000);
  assert(edt_scope_host_link_down() == 0);
  unsigned writes_at_timeout = writes;
  edt_scope_task(6001);
  assert(edt_scope_host_link_down() == 1);
  edt_log_send("muted_while_down");
  assert(writes == writes_at_timeout);
  down_pos = 0; down_len = build_heartbeat_frame(down);
  edt_scope_task(7000);
  assert(edt_scope_host_link_down() == 0);
  assert(writes > writes_at_timeout);
  edt_scope_task(13001);
  assert(edt_scope_host_link_down() == 1);
  edt_scope_init(1000, 1);
  assert(edt_scope_host_link_down() == 0);

  test_scope_batches();
  puts("producer regressions passed");
  return 0;
}
