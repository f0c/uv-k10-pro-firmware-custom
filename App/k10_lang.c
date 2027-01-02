/* Language packs: see k10_lang.h, and LANGUAGE-PACKS.md for the format. */
#include <string.h>

#include "k10_lang.h"
#include "driver/mb_flash.h"
#include "driver/py25q16.h"
#include "driver/st7565.h"
#include "font.h"
#include "ui/helper.h"

#define TAG(a, b, c, d) ((uint32_t)(a) | (uint32_t)(b) << 8 | (uint32_t)(c) << 16 | (uint32_t)(d) << 24)

typedef struct {
    uint32_t magic;
    uint8_t  major, minor;
    uint16_t version;
    uint32_t length, crc;       /* of all that follows */
    char     tag[12];
    uint16_t sections, flags;   /* flags: 1 = the names of the menu list large */
} header_t;
#define CRC_FROM 16u
_Static_assert(sizeof(header_t) == 32, "LANGUAGE-PACKS.md, header");

/* addresses of the sections in use, 0: there is none */
static uint32_t gText, gGlyphs[2];      /* 12 and 8 pixels */
static bool     gLarge;

#define get(address, to) PY25Q16_ReadBufferPhysical((address), &(to), sizeof(to))

void K10_LANG_Check(bool all)
{
    header_t h;
    uint32_t crc, s[3];

    gText = gGlyphs[0] = gGlyphs[1] = 0;
    get(K10_LANG_BASE, h);
    if (h.magic != TAG('K', '1', '0', 'L') || h.major != 1 ||
        h.length <= sizeof(h) || h.length > K10_LANG_END - K10_LANG_BASE ||
        h.sections > 16u ||
        (all && (MB_ExternalFlashCrc32(K10_LANG_BASE + CRC_FROM, h.length - CRC_FROM, &crc) != MB_OK || crc != h.crc)))
        return;

    gLarge = h.flags & 1u;
    for (uint32_t at = K10_LANG_BASE + sizeof(h); h.sections--; at += sizeof(s)) {
        get(at, s);
        s[1] += K10_LANG_BASE;
        if (s[0] == TAG('T', 'E', 'X', 'T'))
            gText = s[1];
        else if (s[0] == TAG('G', 'L', '1', '2'))
            gGlyphs[0] = s[1];
        else if (s[0] == TAG('G', 'L', '0', '8'))
            gGlyphs[1] = s[1];
    }
}

void K10_LANG_Written(uint32_t address, uint32_t size)
{
    if (address >= K10_LANG_END || address + size <= K10_LANG_BASE)
        return;
    gText = gGlyphs[0] = gGlyphs[1] = 0;    /* half a pack: English until its header comes, the last thing */
    if (address <= K10_LANG_BASE)
        K10_LANG_Check(true);
}

const char *K10_LANG_Text(uint32_t key, const char *english, char *out, uint8_t size)
{
    uint16_t low = 0, high;
    uint32_t e[2];

    if (!gText)
        return english;
    for (const char *s = english; *s; )
        key = (key ^ (uint8_t)*s++) * 0x01000193u;
    get(gText, high);
    while (low < high) {
        const uint16_t mid = (low + high) / 2u;
        get(gText + 4u + mid * 8u, e);
        if (e[0] == key) {
            PY25Q16_ReadBufferPhysical(gText + e[1], out, size);
            out[size - 1u] = 0;
            K10_LANG_Trim(out);
            return out;
        }
        if (e[0] < key)
            low = mid + 1u;
        else
            high = mid;
    }
    return english;
}

bool K10_LANG_Large(void) { return gText && gLarge; }

bool K10_LANG_Wide(const char *s)
{
    while (*s)
        if ((uint8_t)*s++ >= 0x80u)
            return true;
    return false;
}

static uint8_t lead(uint8_t c)      /* bytes a character that starts with c should have */
{
    return c < 0xC2u ? 1u : c < 0xE0u ? 2u : c < 0xF0u ? 3u : c < 0xF5u ? 4u : 1u;
}

uint8_t K10_LANG_Size(const char *s)
{
    const uint8_t n = lead((uint8_t)*s);
    for (uint8_t i = 1; i < n; i++)
        if (((uint8_t)s[i] & 0xC0u) != 0x80u)
            return 1;
    return n;
}

void K10_LANG_Trim(char *s)
{
    char *p = s + strlen(s);
    while (p > s && ((uint8_t)p[-1] & 0xC0u) == 0x80u)
        p--;
    if (p > s && strlen(p - 1) < lead((uint8_t)p[-1]))
        p[-1] = 0;
}

/* The columns of the character at s, which has n bytes, as they go on two pages (the 12 pixel ones
 * one row down). Returns how far the next one is. */
static uint8_t glyph(const char *s, uint8_t n, uint16_t *column, bool small, uint8_t pitch)
{
    const uint32_t base = gGlyphs[small];
    uint32_t c = (uint8_t)*s & (0x7Fu >> n);
    uint8_t  page = 0, b[18];
    struct { uint32_t at; uint8_t has[32]; } r;

    memset(column, 0, 12u * sizeof(*column));
    for (uint8_t i = 1; i < n; i++)
        c = c << 6 | ((uint8_t)s[i] & 0x3Fu);
    if (base && n > 1u && c < 0x10000u)
        get(base + (c >> 8), page);
    if (page) {
        const uint8_t low = (uint8_t)c;
        get(base + 256u + (page - 1u) * sizeof(r), r);
        if (r.has[low >> 3] >> (low & 7u) & 1u) {
            uint16_t i = 0;
            uint8_t  wide = 0;
            for (uint8_t k = 0; k < low; k++)
                i += r.has[k >> 3] >> (k & 7u) & 1u;
            PY25Q16_ReadBufferPhysical(base + r.at + i * (small ? 8u : 18u), b, sizeof(b));
            for (uint8_t k = 0; k < (small ? 8u : 12u); k++) {
                const uint8_t *q = b + k / 2u * 3u;
                column[k] = small ? b[k] : (q[k & 1u] | q[(k & 1u) + 1u] << 8) >> (k & 1u) * 4u << 1 & 0x1FFE;
                if (column[k])
                    wide = k + 2u;
            }
            /* accented letters as wide as they are, CJK on its grid */
            return c >= 0x2E80u ? (small ? 8u : 12u) : small && wide > 8u ? 8u : wide;
        }
    }
    /* none: an empty box */
    for (uint8_t k = 0; k + 1u < pitch; k++)
        column[k] = (k && k + 2u < pitch ? 0x41u : 0x7Fu) << (small ? 0 : 3);
    return pitch;
}

uint8_t K10_LANG_Draw(const char *s, uint8_t *to, uint8_t pitch, const uint8_t *font, uint8_t room)
{
    uint16_t   column[12];
    uint8_t    at = 0;
    const bool small = pitch < 8u;

    while (*s) {
        const uint8_t n = K10_LANG_Size(s);
        const uint8_t c = (uint8_t)*s;
        const uint8_t w = c < 0x80u ? pitch : glyph(s, n, column, small, pitch);
        if (at + w > room + 2u)             /* the last one needs no space behind it */
            break;
        if (to && c > ' ' && c < 0x80u) {
            const char one[2] = { (char)c, 0 };
            if (small)
                UI_PrintStringBuffer(one, to + at, font);
            else if (c < 0x7Fu)
                FONT_DrawBigGlyph(c - '!', to + at, to + at + LCD_WIDTH);
        } else if (to && c >= 0x80u) {
            for (uint8_t k = 0; k < 12u && at + k < room; k++) {
                to[at + k] |= (uint8_t)column[k];
                if (!small)
                    to[at + k + LCD_WIDTH] |= (uint8_t)(column[k] >> 8);
            }
        }
        at += w;
        s += n;
    }
    return at;
}

uint8_t K10_LANG_Width(const char *s, uint8_t pitch)
{
    return K10_LANG_Draw(s, NULL, pitch, NULL, 240u);
}
