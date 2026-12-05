#include "edt_scope.h"
#include "edt_rtt.h"
#include <string.h>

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

#define EDT_SYNC0 0xA5u
#define EDT_SYNC1 0x5Au
#define EDT_TYPE_CONFIG 0x02u
#define EDT_TYPE_LOG 0x04u
#define EDT_TYPE_SCOPE_INDEXED 0x05u
#define EDT_TYPE_SCOPE_RAW 0x06u
#define EDT_TYPE_SCOPE_BATCH 0x07u
#define EDT_TYPE_SELECT 0x10u
#define EDT_TYPE_CONTROL_ERROR 0x11u
/* 主机保活心跳（主机→下位机，零载荷）。主机 2s 一拍；超过 6s（3 拍+裕量）
 * 无任何下行帧（心跳/SELECT）即判定主机断连：停止采样并完全静默，
 * 收到 SELECT/心跳即恢复。RTT 与 UART 下行统一语义。 */
#define EDT_TYPE_HEARTBEAT 0x12u
#define EDT_HOST_TIMEOUT_MS 6000u
#define EDT_DISCOVERY_RTT_RETRY_MS 200u
#define EDT_TYPE_BATCH_REQUEST 0x13u
#define EDT_BATCH_SLOTS 4u
#define EDT_MAX_LOG_PAYLOAD 200u
#define EDT_MAX_PAYLOAD (4u + EDT_BATCH_SLOTS * 8u * 8u)

/* 可选 UART 链路钩子：纯 RTT 工程或宿主离线测试无需包含 STM32 HAL 头文件，
 * 未链接 edt_uart.cpp 时自动退化为空操作；链接 edt_uart.cpp 时强符号覆盖生效。 */
__attribute__((weak)) size_t edt_uart_send(const uint8_t* data, size_t len) {
  (void)data;
  (void)len;
  return 0;
}
__attribute__((weak)) void edt_uart_poll_control(void) {}

static uint8_t ch_count;
static uint32_t rate_hz = 1000;
static float ch_value[8];
static const volatile float* ch_source[8];
static uint8_t scope_seq, log_seq;
static uint32_t start_ms, last_config_ms, sample_index;
static uint8_t sent_config;
static uint8_t config_dirty;
/* 发现期（host_link == 0）记录 RTT 侧是否已成功写入当前 CONFIG，
 * 防止 UART 悬空发送成功掩盖 RTT 缓冲满导致 RTT 主机漏收首帧 CONFIG。 */
static uint8_t rtt_cfg_sent;
static uint32_t last_rtt_cfg_try_ms;
static uint8_t dynamic_scope;
static uint32_t generation, ch_addr[8], ch_size[8];
static uint32_t batch_request_generation, batch_number;
static uint8_t batch_width, batch_payload[EDT_MAX_PAYLOAD];
/* 每条链路独立装配缓冲：共享缓冲会让一条链路的半帧混入另一链路的
 * 字节，CRC 互相破坏（V1.2.88 审查问题 5） */
static uint8_t ctrl_rtt[128];
static size_t ctrl_rtt_len;
static uint8_t ctrl_uart[128];
static size_t ctrl_uart_len;
/* 主机保活：用独立标志 host_seen 区分"从未收到"与 tick==0（开机第 0ms 或 49.7 天回绕） */
static uint32_t last_host_ms;
static uint8_t host_seen;
static uint8_t host_hb_seen;       /* control_parse 置位，任务态消费（无 now 上下文） */
static uint8_t host_link_down;     /* 超时后置位：完全静默，SELECT/心跳到达即清零 */
/* 主机活动链路：0=未知（双路发现帧）/1=RTT/2=UART——下行帧从哪条链路来，
 * 上行帧（SCOPE/CONFIG/LOG）就只往哪条链路发（V1.2.85 链路统一：
 * 换源后旧链路立即静默，不再双路镜像空发） */
static uint8_t host_link;
volatile uint32_t edt_scope_dropped_frames, edt_log_dropped_frames;

static uint16_t crc16(const uint8_t* d, uint32_t n) {
  uint16_t c = 0xFFFF;
  while (n--) {
    c ^= (uint16_t)(*d++) << 8;
    for (int b = 0; b < 8; ++b)
      c = (c & 0x8000) ? (uint16_t)((c << 1) ^ 0x1021) : (uint16_t)(c << 1);
  }
  return c;
}

static void put_u32(uint8_t* d, uint32_t value) {
  for (unsigned i = 0; i < 4; ++i) d[i] = (uint8_t)(value >> (8u * i));
}
static uint32_t get_u32(const uint8_t* d) {
  return d[0] | ((uint32_t)d[1] << 8) | ((uint32_t)d[2] << 16) | ((uint32_t)d[3] << 24);
}

__attribute__((weak)) int edt_scope_address_valid(uint32_t addr, uint32_t size) {
  if (!size || addr > UINT32_MAX - size) return 0;
  uint32_t end = addr + size;
  return (addr >= EDT_RAM_START && end <= EDT_RAM_END)
      || (addr >= EDT_FLASH_START && end <= EDT_FLASH_END);
}
__attribute__((weak)) int edt_scope_read_target(uint32_t addr, uint8_t* data, uint32_t size) {
  /* 对齐地址使用原子宽度读取防止撕裂；Cortex-M 下对 4 字节对齐的 8 字节变量使用极短
   * PRIMASK 临界区（~6 周期）连读双字防止 ISR/主循环并发写撕裂；未对齐退回逐字节。 */
#if defined(__ARM_ARCH_6M__) || defined(__ARM_ARCH_7M__) || defined(__ARM_ARCH_7EM__) \
    || defined(__ARM_ARCH_8M_BASE__) || defined(__ARM_ARCH_8M_MAIN__)
  if (size == 8 && (addr & 3u) == 0u) {
    const volatile uint32_t* w = (const volatile uint32_t*)(uintptr_t)addr;
    uint32_t primask, lo, hi;
    __asm__ volatile("mrs %0, primask\n\tcpsid i" : "=r"(primask) : : "memory");
    lo = w[0];
    hi = w[1];
    __asm__ volatile("msr primask, %0" : : "r"(primask) : "memory");
    put_u32(data, lo);
    put_u32(data + 4, hi);
    return 1;
  }
#endif
  if (size == 4 && (addr & 3u) == 0u) {
    const volatile uint32_t* w = (const volatile uint32_t*)(uintptr_t)addr;
    uint32_t v = *w;
    data[0] = (uint8_t)v; data[1] = (uint8_t)(v >> 8);
    data[2] = (uint8_t)(v >> 16); data[3] = (uint8_t)(v >> 24);
    return 1;
  }
  if (size == 2 && (addr & 1u) == 0u) {
    const volatile uint16_t* h = (const volatile uint16_t*)(uintptr_t)addr;
    uint16_t v = *h;
    data[0] = (uint8_t)v; data[1] = (uint8_t)(v >> 8);
    return 1;
  }
  const volatile uint8_t* source = (const volatile uint8_t*)(uintptr_t)addr;
  for (uint32_t i = 0; i < size; ++i) data[i] = source[i];
  return 1;
}

/* SKIP mode applies to one complete frame, never header/payload/CRC separately.
 * The caller is the main loop, not an ISR; frame order and SEQ are serialized.
 * link_override: 0=按 host_link 路由（未知时双发），1=仅 RTT，2=仅 UART。 */
static int send_frame_link(uint8_t link_override, uint8_t type, const uint8_t* payload, uint16_t len) {
  if (len > EDT_MAX_PAYLOAD) return 0;
  const int is_log = type == EDT_TYPE_LOG;
  uint8_t frame[EDT_MAX_PAYLOAD + 8];
  frame[0] = EDT_SYNC0; frame[1] = EDT_SYNC1; frame[2] = type;
  frame[3] = is_log ? log_seq++ : scope_seq++;
  frame[4] = (uint8_t)len; frame[5] = (uint8_t)(len >> 8);
  memcpy(frame + 6, payload, len);
  uint16_t crc = crc16(frame + 2, (uint32_t)(4u + len));
  frame[6 + len] = (uint8_t)crc;
  frame[7 + len] = (uint8_t)(crc >> 8);
  const uint8_t route = link_override ? link_override : host_link;
  const size_t total = (size_t)len + 8u;
  size_t n = 0;
  if (route != 2u)
    n = is_log ? edt_rtt_write_log(frame, total) : edt_rtt_write(frame, total);
  size_t u = 0;
  if (route != 1u) u = edt_uart_send(frame, total);
  if (type == EDT_TYPE_CONFIG && route != 2u && n == total) {
    rtt_cfg_sent = 1;
  }
  if (n != total && u != total) {
    if (is_log) ++edt_log_dropped_frames; else ++edt_scope_dropped_frames;
    return 0;
  }
  return 1;
}

static int send_frame(uint8_t type, const uint8_t* payload, uint16_t len) {
  return send_frame_link(0u, type, payload, len);
}

static void flush_scope_batch(void) {
  if (!batch_payload[3]) return;
  for (unsigned slot = 0; slot < EDT_BATCH_SLOTS; ++slot) {
    if (!(batch_payload[3] & (1u << slot)))
      memset(batch_payload + 4u + slot * batch_width, 0, batch_width);
  }
  (void)send_frame(EDT_TYPE_SCOPE_BATCH, batch_payload,
                   (uint16_t)(4u + EDT_BATCH_SLOTS * batch_width));
  batch_payload[3] = 0;
}

static uint16_t read_scope_values(uint8_t *data) {
  uint16_t length = 0;
  for (unsigned i = 0; i < ch_count; ++i) {
    if (!edt_scope_read_target(ch_addr[i], data + length, ch_size[i])) return 0;
    length += (uint16_t)ch_size[i];
  }
  return length;
}

static void collect_scope_batch(uint32_t index) {
  const uint32_t number = index / EDT_BATCH_SLOTS;
  const unsigned slot = index % EDT_BATCH_SLOTS;
  if (batch_payload[3] && batch_number != number) flush_scope_batch();
  batch_number = number;
  batch_payload[0] = (uint8_t)number;
  batch_payload[1] = (uint8_t)(number >> 8);
  batch_payload[2] = (uint8_t)generation;
  uint8_t *data = batch_payload + 4u + slot * batch_width;
  if (read_scope_values(data)) batch_payload[3] |= (uint8_t)(1u << slot);
  if (slot == EDT_BATCH_SLOTS - 1u) flush_scope_batch();
}

void edt_scope_init(uint32_t hz, uint8_t m) {
  /* HAL_GetTick has 1 ms resolution. Higher rates require a timer ISR/timebase. */
  rate_hz = !hz ? 1000u : (hz > 1000u ? 1000u : hz);
  ch_count = m > 8 ? 8 : m;
  memset(ch_value, 0, sizeof(ch_value));
  memset(ch_source, 0, sizeof(ch_source));
  scope_seq = log_seq = 0;
  sample_index = start_ms = last_config_ms = 0;
  sent_config = 0;
  config_dirty = 1;
  rtt_cfg_sent = 0;
  last_rtt_cfg_try_ms = 0;
  dynamic_scope = m == 0;
  generation = 0;
  batch_request_generation = 0;
  batch_width = batch_payload[3] = 0;
  memset(ch_addr, 0, sizeof(ch_addr));
  memset(ch_size, 0, sizeof(ch_size));
  ctrl_rtt_len = 0;
  ctrl_uart_len = 0;
  last_host_ms = 0;
  host_seen = 0;
  host_hb_seen = 0;
  host_link_down = 0;
  host_link = 0;
  edt_scope_dropped_frames = edt_log_dropped_frames = 0;
}
void edt_scope_bind_channel(uint8_t idx, const volatile float* source) {
  if (idx < ch_count && ch_source[idx] != source) {
    ch_source[idx] = source;
    config_dirty = 1;
    rtt_cfg_sent = 0;
  }
}
void edt_scope_set_channel(uint8_t idx, float v) {
  if (idx < ch_count) ch_value[idx] = v;
}
int edt_scope_host_link_down(void) { return host_link_down; }

void edt_log_send(const char* text) {
  if (host_link_down) return; /* 主机断连：空闲日志一并静默 */
  uint16_t n = 0;
  if (!text) return;
  while (n < EDT_MAX_LOG_PAYLOAD && text[n]) ++n;
  (void)send_frame(EDT_TYPE_LOG, (const uint8_t*)text, n);
}

static void control_error(uint32_t id, uint8_t code) {
  uint8_t payload[5]; put_u32(payload, id); payload[4] = code;
  (void)send_frame(EDT_TYPE_CONTROL_ERROR, payload, sizeof(payload));
}
static void apply_selection(const uint8_t* p, size_t n, uint32_t batch_request) {
  if (n < 12) return;
  uint32_t id = get_u32(p + 4), hz = get_u32(p + 8);
  unsigned count = p[1];
  if (p[0] != 1 || p[2] || p[3] || count > 8 || n != 12u + 8u * count || !hz) {
    control_error(id, 1); return;
  }
  unsigned sample_width = 0;
  for (unsigned i = 0; i < count; ++i) {
    uint32_t addr = get_u32(p + 12 + i * 8), size = get_u32(p + 16 + i * 8);
    if (size != 1 && size != 2 && size != 4 && size != 8) { control_error(id, 3); return; }
    if (!edt_scope_address_valid(addr, size)) { control_error(id, 2); return; }
    sample_width += size;
  }
  hz = hz > 1000u ? 1000u : hz; /* 1 ms HAL timebase, advertised actual rate. */
  uint8_t next_batch_width = batch_request && batch_request == id ? (uint8_t)sample_width : 0u;
  int same = dynamic_scope && id == generation && hz == rate_hz && count == ch_count &&
             next_batch_width == batch_width;
  for (unsigned i = 0; same && i < count; ++i)
    same = ch_addr[i] == get_u32(p + 12 + i * 8) && ch_size[i] == get_u32(p + 16 + i * 8);
  if (!same) {
    dynamic_scope = 1; generation = id; rate_hz = hz; ch_count = (uint8_t)count;
    for (unsigned i = 0; i < count; ++i) {
      ch_addr[i] = get_u32(p + 12 + i * 8); ch_size[i] = get_u32(p + 16 + i * 8);
    }
    sent_config = 0; sample_index = 0;
    batch_width = next_batch_width;
    batch_payload[3] = 0;
  }
  config_dirty = 1; /* Retry is idempotent; re-ACK without restarting time. */
  rtt_cfg_sent = 0;
}
static void control_parse(uint8_t *buf, size_t *len_io, uint8_t src) {
  /* Preserve fragmented frames and resync on CRC. */
  size_t len = *len_io;
  while (len >= 2) {
    if (buf[0] != EDT_SYNC0 || buf[1] != EDT_SYNC1) {
      if (src == 1u) batch_request_generation = 0;
      memmove(buf, buf + 1, --len); continue;
    }
    if (len < 6) break;
    size_t payload_len = buf[4] | ((size_t)buf[5] << 8);
    if (payload_len > 76) {
      if (src == 1u) batch_request_generation = 0;
      memmove(buf, buf + 1, --len); continue;
    }
    size_t total = payload_len + 8;
    if (len < total) break;
    uint16_t expected = buf[6 + payload_len] | ((uint16_t)buf[7 + payload_len] << 8);
    if (crc16(buf + 2, (uint32_t)(4 + payload_len)) != expected) {
      if (src == 1u) batch_request_generation = 0;
      memmove(buf, buf + 1, --len); continue;
    }
    uint32_t batch_request = src == 1u ? batch_request_generation : 0u;
    if (src == 1u) batch_request_generation = 0;
    if (src == 1u && buf[2] == EDT_TYPE_BATCH_REQUEST && payload_len == 4u) {
      batch_request_generation = get_u32(buf + 6);
    } else if (buf[2] == EDT_TYPE_SELECT) {
      /* CRC 已通过：先切上行链路再应用选择，确保非法参数的 CONTROL_ERROR 回往新链路 */
      host_link = src;
      host_hb_seen = 1; /* SELECT 同样证明主机在线 */
      apply_selection(buf + 6, payload_len, batch_request);
    } else if (buf[2] == EDT_TYPE_HEARTBEAT) {
      host_link = src; /* 有效心跳同样切换（CRC 已过） */
      if (src != 1u && batch_width) {
        batch_width = batch_payload[3] = 0;
        config_dirty = 1;
        rtt_cfg_sent = 0;
      }
      host_hb_seen = 1;
    }
    len -= total; memmove(buf, buf + total, len);
  }
  *len_io = len;
}
static void poll_control(void) {
  /* Bound the work per sample. RTT 下行（EDT_CTRL 环）。 */
  for (unsigned pass = 0; pass < 4; ++pass) {
    size_t got = edt_rtt_read_down(ctrl_rtt + ctrl_rtt_len, sizeof(ctrl_rtt) - ctrl_rtt_len);
    ctrl_rtt_len += got;
    control_parse(ctrl_rtt, &ctrl_rtt_len, 1u);
    if (!got) break;
  }
}
void edt_scope_control_feed(const uint8_t *data, size_t len) {
  /* PYRo UART 驱动回调链喂入：独立装配缓冲 + 共用解析器，循环消费避免截断尾部有效帧。
   * host_link 只在完整有效帧（CRC 通过的 SELECT/HEARTBEAT）时切换。 */
  if (!data || !len) return;
  while (len > 0) {
    size_t space = sizeof(ctrl_uart) - ctrl_uart_len;
    if (space == 0) {
      memmove(ctrl_uart, ctrl_uart + 1, --ctrl_uart_len);
      space = 1;
    }
    size_t take = len < space ? len : space;
    memcpy(ctrl_uart + ctrl_uart_len, data, take);
    ctrl_uart_len += take;
    data += take;
    len -= take;
    control_parse(ctrl_uart, &ctrl_uart_len, 2u);
  }
}
static uint16_t encode_config_payload(uint8_t* cfg) {
  memset(cfg, 0, 12u + 8u * 8u);
  cfg[0] = ch_count;
  cfg[5] = dynamic_scope ? 2 : 1;
  cfg[6] = dynamic_scope ? 8 : 4;
  cfg[7] = batch_width ? 1u : 0u;
  put_u32(cfg + 1, rate_hz);
  if (dynamic_scope) {
    put_u32(cfg + 8, generation);
    for (unsigned i = 0; i < ch_count; ++i) {
      put_u32(cfg + 12 + 8 * i, ch_addr[i]); put_u32(cfg + 16 + 8 * i, ch_size[i]);
    }
    return (uint16_t)(12u + 8u * ch_count);
  }
  for (unsigned i = 0; i < ch_count; ++i) put_u32(cfg + 8 + 4 * i, (uint32_t)(uintptr_t)ch_source[i]);
  return (uint16_t)(8u + 4u * ch_count);
}
void edt_scope_task(uint32_t now_ms) {
  poll_control();
  /* UART 下行（PYRo 驱动 ISR 环 → 任务态解析），与 RTT 下行同一解析器 */
  edt_uart_poll_control();
  if (host_hb_seen) {
    host_hb_seen = 0;
    host_seen = 1;
    last_host_ms = now_ms;
    host_link_down = 0; /* 主机恢复：SELECT/心跳到达即解除静默 */
  }
  if (host_seen && (uint32_t)(now_ms - last_host_ms) > EDT_HOST_TIMEOUT_MS) {
    /* 主机断连：完全静默（CONFIG/LOG 心跳一并停止）。**配置保持不变**
     * （超时与配置解耦）：心跳恢复后按原配置继续采样——协议承诺
     * "SELECT/心跳即恢复"。空闲态同样适用（换源/停止后旧链路 6s 静默）。 */
    host_link_down = 1;
  }
  if (host_link_down) {
    batch_payload[3] = 0;
    return; /* 完全静默（下行解析已在上方运行，SELECT/心跳可随时唤醒） */
  }
  if (!sent_config || config_dirty || (ch_count && (uint32_t)(now_ms - last_config_ms) >= 1000u)) {
    uint8_t cfg[12 + 8 * 8];
    uint16_t length = encode_config_payload(cfg);
    int ok = send_frame(EDT_TYPE_CONFIG, cfg, length);
    if (!sent_config) {
      if (!ok) return; // Retry CONFIG; never silently drop it at startup.
      sent_config = 1;
      start_ms = now_ms;
    }
    /* On a binding change, do not send data under the previous address map
     * until the new CONFIG has been written successfully. Keep real time. */
    if (!ok && config_dirty) return;
    if (ok) config_dirty = 0;
    last_config_ms = now_ms;
    last_rtt_cfg_try_ms = now_ms;
  } else if (host_link == 0u && !rtt_cfg_sent &&
             (uint32_t)(now_ms - last_rtt_cfg_try_ms) >= EDT_DISCOVERY_RTT_RETRY_MS) {
    /* 发现阶段若 UART 悬空发成功但 RTT 缓冲瞬态满，单独按节拍补发 RTT CONFIG（不打扰 UART） */
    uint8_t cfg[12 + 8 * 8];
    uint16_t length = encode_config_payload(cfg);
    (void)send_frame_link(1u, EDT_TYPE_CONFIG, cfg, length);
    last_rtt_cfg_try_ms = now_ms;
  }
  if (!ch_count) return;
  uint32_t index = (uint32_t)(((uint64_t)(now_ms - start_ms) * rate_hz) / 1000u);
  if (index == sample_index) return;
  sample_index = index; // Advance even on overflow; host can measure true loss.
  if (batch_width) {
    collect_scope_batch(sample_index);
    return;
  }
  if (dynamic_scope) {
    uint8_t payload[8 + 8 * 8]; put_u32(payload, sample_index); put_u32(payload + 4, generation);
    const uint16_t length = read_scope_values(payload + 8);
    if (!length) { ++edt_scope_dropped_frames; return; }
    (void)send_frame(EDT_TYPE_SCOPE_RAW, payload, (uint16_t)(8u + length));
    return;
  }
  for (unsigned i = 0; i < ch_count; ++i)
    if (ch_source[i]) ch_value[i] = *ch_source[i];
  uint8_t payload[4 + sizeof(ch_value)];
  put_u32(payload, sample_index);
  memcpy(payload + 4, ch_value, ch_count * 4u);
  (void)send_frame(EDT_TYPE_SCOPE_INDEXED, payload, (uint16_t)(4u + ch_count * 4u));
}
