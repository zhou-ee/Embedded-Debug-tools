#ifndef EDT_SCOPE_H
#define EDT_SCOPE_H
#include <stdint.h>

/* ch_count = 0: generic dynamic scope; the Agent sends addresses/sizes/rate. */
void edt_scope_init(uint32_t rate_hz, uint8_t ch_count);
/* Bind a target f32 variable. Its address is advertised in CONFIG and its
 * value is copied at each sample. Keep the variable alive while streaming. */
void edt_scope_bind_channel(uint8_t idx, const volatile float* source);
void edt_scope_set_channel(uint8_t idx, float value);
void edt_scope_task(uint32_t now_ms);
void edt_log_send(const char* text);
/* Weak defaults cover this STM32G431 example's RAM/FLASH. Other targets may
 * override the range check/reader once; no per-variable registration needed. */
int edt_scope_address_valid(uint32_t addr, uint32_t size);
int edt_scope_read_target(uint32_t addr, uint8_t* data, uint32_t size);

#endif
