#ifndef EDT_RTT_H
#define EDT_RTT_H
#include <stdint.h>
#include <stddef.h>

void edt_rtt_init(void);
size_t edt_rtt_write(const uint8_t* data, size_t len);
size_t edt_rtt_write_log(const uint8_t* data, size_t len);
size_t edt_rtt_read_down(uint8_t* data, size_t len);

#endif
