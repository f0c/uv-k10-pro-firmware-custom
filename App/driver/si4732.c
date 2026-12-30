/* Si4732 (UV-K10 Pro, optional AM/SW/SSB receiver on the PB8/PB9 bus shared
 * with the BK1080). Command interface as stock 0x8019c34 / 0x801a180 /
 * 0x801a1b8: 8-bit address 0x22 (write) / 0x23 (read), every command waits for
 * CTS (status bit 7) first. Detection, raw commands and the SSB patch (15,832 B at
 * external flash 0xA0000); the receiver is worked by the overlay app SW Radio. */

#include "driver/si4732.h"
#include "py32f0xx.h"
#include "driver/i2c.h"
#include "driver/system.h"
#include "driver/py25q16.h"

#define SI_W 0x22u
#define SI_R 0x23u

static int8_t gSi4732Present = -1;   /* -1 unknown, 0 no, 1 yes */

/* Like stock (0x801a1b8), a missing ACK is not an error: a bus without the
 * chip reads 0xFF, which GET_REV (part 0x20) rejects. */
static bool si_status(uint8_t *status)
{
    I2C_Start();
    I2C_Write(SI_R);
    *status = I2C_Read(true);
    I2C_Stop();
    return true;
}

/* Poll CTS for up to timeout_ms; false if no chip answers or it never clears. */
static bool si_wait_cts(uint16_t timeout_ms)
{
    uint8_t st;
    for (uint16_t i = 0; i <= timeout_ms; i++) {
        if (!si_status(&st))
            return false;
        if (st & 0x80u)
            return true;
        SYSTEM_DelayMs(1);
    }
    return false;
}

static bool si_cmd(const uint8_t *cmd, uint8_t n)
{
    I2C_Start();
    I2C_Write(SI_W);
    I2C_WriteBuffer(cmd, n);
    I2C_Stop();
    return true;
}

static bool si_resp(uint8_t *buf, uint8_t n)
{
    I2C_Start();
    I2C_Write(SI_R);
    I2C_ReadBuffer(buf, n);   /* returns the byte count, no error path */
    I2C_Stop();
    return true;
}

bool SI4732_Detect(void)
{
    if (gSi4732Present >= 0)
        return gSi4732Present == 1;

    gSi4732Present = 0;

    /* POWER_UP: FM, crystal oscillator on, analog audio out */
    static const uint8_t power_up[3] = { 0x01, 0x10, 0x05 };
    static const uint8_t get_rev[1]  = { 0x10 };
    static const uint8_t power_down[1] = { 0x11 };
    uint8_t rev[9];

    if (!si_wait_cts(5) || !si_cmd(power_up, sizeof(power_up)))
        return false;
    /* crystal start-up can take ~500 ms */
    if (si_wait_cts(800) && si_cmd(get_rev, sizeof(get_rev)) &&
        si_wait_cts(50) && si_resp(rev, sizeof(rev)) && rev[1] == 0x20)
        gSi4732Present = 1;

    si_wait_cts(50);
    si_cmd(power_down, sizeof(power_down));
    return gSi4732Present == 1;
}


static bool si_run(const uint8_t *cmd, uint8_t n, uint16_t cts_ms)
{
    return si_wait_cts(20) && si_cmd(cmd, n) && si_wait_cts(cts_ms);
}

/* Raw command for the overlay apps: CTS, command, CTS (cts_ms), response. */
bool SI4732_Io(const uint8_t *cmd, uint8_t n, uint8_t *resp, uint8_t rn, uint16_t cts_ms)
{
    if (!si_run(cmd, n, cts_ms))
        return false;
    return rn == 0 || si_resp(resp, rn);
}

/* SSB patch (stock 0x8019af4): 15,832 B of 8-byte commands at external flash
 * 0xA0000, sent right after POWER_UP 01 31 05 (patch mode, AM). ~2 s. */
bool SI4732_LoadSsbPatch(void)
{
    uint8_t b[8];
    for (uint16_t off = 0; off < 15832u; off += 8u) {
        PY25Q16_ReadBufferPhysical(0x0A0000u + off, b, sizeof(b));
        if (!si_wait_cts(20) || !si_cmd(b, sizeof(b)))
            return false;
    }
    return si_wait_cts(50);
}

void SI4732_PowerDown(void)
{
    static const uint8_t pd[1] = { 0x11 };
    si_run(pd, sizeof(pd), 20);
}
