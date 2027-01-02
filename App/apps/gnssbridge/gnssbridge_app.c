/* GNSS Bridge - a test tool: the built-in receiver on the USB port, for tools/gnss_test.py.
 * From the computer: a length (1 to 64) and that many bytes for the receiver, or 0xF0 / 0xF1: its
 * power off / on. To the computer: what the receiver says, as it is. EXIT ends it. */
#include <stdint.h>
#include <stdbool.h>
#include "../app_api.h"
#define REG(a) (*(volatile uint32_t *)(a))
#define USART_SR  REG(0x40013800u)
#define USART_DR  REG(0x40013804u)
#define RING_LEFT REG(0x40020020u)      /* DMA1 channel 2: the firmware's receive ring of 256 bytes */
#define RING_AT   REG(0x40020028u)

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api)
{
    uint8_t in[32], out[60], left = 0, shown = 0xFF, on = 1;
    uint32_t idle = 0;
    api->radio_ctl(APP_RADIO_GNSS_LINE, 0, 0);          /* powered, 9600 baud, the sentences are ours */
    const uint8_t *const ring = (const uint8_t *)RING_AT;
    uint8_t rd = (uint8_t)(256u - RING_LEFT);
    while (api->get_key() != APP_KEY_EXIT) {
        const bool host = api->serial_ctl(APP_SERIAL_USB, 0) & APP_SERIAL_HOST;
        const uint8_t state = (uint8_t)(host | on << 1);
        if (state != shown) {
            shown = state;
            api->display_clear();
            api->print_bold("GNSS BRIDGE", 0, 127, 1);
            api->print_normal(host ? "USB connected" : "waiting for USB", 0, 127, 3);
            api->print_normal(on ? "receiver on" : "receiver off", 0, 127, 4);
            api->blit_full();
        }
        const uint16_t n = api->serial_read(APP_SERIAL_USB, in, sizeof in);
        for (uint16_t i = 0; i < n; i++) {
            const uint8_t c = in[i];
            if (left) {
                left--;
                for (uint32_t w = 0; !(USART_SR & 0x80u) && w < 100000u; w++) {}
                USART_DR = c;
            } else if (c == 0xF0u || c == 0xF1u) {
                on = c & 1u;
                const uint16_t v = api->bk_read(0x33);
                api->bk_write(0x33, (uint16_t)(on ? v | 1u : v & ~1u));
            } else if (c <= 64u) {
                left = c;
            }
        }
        uint8_t k = 0;
        const uint8_t wr = (uint8_t)(256u - RING_LEFT);
        while (k < sizeof out && rd != wr)
            out[k++] = ring[rd++];
        if (k && host)
            api->serial_write(APP_SERIAL_USB, out, k);
        if (!n && !k && ++idle) api->delay_ms(2);
    }
    if (!on)
        api->bk_write(0x33, (uint16_t)(api->bk_read(0x33) | 1u));
}
