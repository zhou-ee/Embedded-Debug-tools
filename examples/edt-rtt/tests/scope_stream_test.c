/* Native producer regression: fake transport, no target/probe attached. */
#include "edt_scope.h"
#include <assert.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
static uint8_t last[208];
static unsigned writes, failed;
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
static void select_vars(uint32_t id, uint32_t hz, unsigned count, const unsigned* order) {
  memset(down, 0, sizeof(down)); down_pos = 0; down_len = 20 + 8 * count;
  down[0] = 0xa5; down[1] = 0x5a; down[2] = 0x10; down[4] = (uint8_t)(12 + 8 * count);
  down[6] = 1; down[7] = (uint8_t)count; put32(down + 10, id); put32(down + 14, hz);
  for (unsigned i = 0; i < count; ++i) { put32(down + 18 + 8 * i, 0x20001000u + 8 * order[i]); put32(down + 22 + 8 * i, 4); }
  uint16_t c = crc(down + 2, down_len - 4); memcpy(down + down_len - 2, &c, 2);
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
  puts("producer regressions passed");
  return 0;
}
