/*
 * Lang Input - how an app types another script and speaks another language, with the language
 * pack in the flash (LANGUAGE-PACKS.md). An example to start from: it knows no language.
 *
 * In ChName, F after "ABC" opens it (packed with --shortcut input) and the text goes back to the
 * name editor. Opened from Apps it only lets you try.
 *
 *   0-9       the keys of the pack's input table; the characters they stand for appear
 *   UP, DOWN  mark one of them, on to the next page; * the next page
 *   MENU      takes the one marked; with no keys typed: done
 *   EXIT      the last key goes, then the last character; with nothing left: out, unchanged
 */
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include "../app_api.h"

#define TEXT_MAX 15u                    /* bytes of a channel name */
static const app_api_t *A;
static char    text[TEXT_MAX + 1], keys[12], page[APP_LANG_PICK];
static uint8_t pick, count;

static uint8_t len(const char *s) { uint8_t n = 0; while (s[n]) n++; return n; }
static uint8_t size(const char *s)      /* bytes of the character at s */
{
    const uint8_t c = (uint8_t)*s;
    return c < 0xC0u ? 1u : c < 0xE0u ? 2u : c < 0xF0u ? 3u : 4u;
}

/* a text of the app in the radio's language */
static const char *T(const char *s, char *buf, uint8_t n) { return A->k10_lang(APP_LANG_APP, s, buf, n); }

static void look_up(void)
{
    count = 0;
    if (keys[0] && A->k10_lang(APP_LANG_IME, keys, page, sizeof(page)) == page)
        for (const char *p = page; *p; p += size(p))
            count++;
    if (pick >= count)
        pick = 0;
}

static void draw(void)
{
    char t[24];
    A->display_clear();
    A->print_bold(T("Input", t, sizeof(t)), 0, 127, 0);
    A->print_string(text, 0, 0, 1, 8);
    const uint8_t x = A->k10_lang_width(text, 8);
    if (x < 127u)
        for (uint8_t i = 1; i < 3u; i++)
            A->fb[i][x] = i == 1u ? 0xFC : 0x3F;       /* the cursor */
    A->print_normal(keys, 0, 0, 3);
    if (count) {
        A->print_string(page, 0, 0, 4, 8);
        const char *p = page;
        for (uint8_t i = 0; i < pick; i++)
            p += size(p);
        char one[5], before[APP_LANG_PICK];
        uint8_t n = 0;
        for (; n < size(p); n++) one[n] = p[n];
        one[n] = 0;
        for (n = 0; page + n < p; n++) before[n] = page[n];
        before[n] = 0;
        const uint8_t from = A->k10_lang_width(before, 8), to = from + A->k10_lang_width(one, 8);
        for (uint8_t i = from; i < to && i < 128u; i++) {
            A->fb[4][i] ^= 0xFE;
            A->fb[5][i] ^= 0x7F;
        }
    } else if (keys[0]) {
        A->print_normal(T("Nothing", t, sizeof(t)), 0, 0, 5);
    }
    A->blit_full();
}

static bool next_page(void)
{
    const uint8_t n = len(keys);
    if (!count || n + 1u >= sizeof(keys))
        return false;
    keys[n] = '*'; keys[n + 1u] = 0;
    look_up();
    if (count) {
        pick = 0;
        return true;
    }
    keys[n] = 0;
    look_up();
    return false;
}

static void key(uint8_t k)
{
    uint8_t n = len(keys);
    if (k <= APP_KEY_9) {
        while (n && keys[n - 1u] == '*') n--;
        if (n < 8u) { keys[n] = (char)('0' + k); keys[n + 1u] = 0; }
        pick = 0;
    } else if (k == APP_KEY_STAR) {
        next_page();
    } else if (k == APP_KEY_DOWN) {
        if (pick + 1u < count) pick++; else next_page();
    } else if (k == APP_KEY_UP) {
        if (pick) pick--;
        else if (n && keys[n - 1u] == '*') { keys[n - 1u] = 0; look_up(); pick = count - 1u; }
    } else if (k == APP_KEY_MENU && count) {
        const char *p = page;
        for (uint8_t i = 0; i < pick; i++) p += size(p);
        uint8_t at = len(text);
        if (at + size(p) <= TEXT_MAX) {
            for (uint8_t i = size(p); i; i--) text[at++] = *p++;
            text[at] = 0;
            keys[0] = 0;
        }
    } else if (k == APP_KEY_EXIT) {
        if (n) {
            while (n > 1u && keys[n - 1u] == '*') n--;
            keys[n - 1u] = 0; pick = 0;
        } else {
            n = len(text);
            while (n && ((uint8_t)text[n - 1u] & 0xC0u) == 0x80u) n--;
            text[n ? n - 1u : 0u] = 0;
        }
    }
    look_up();
}

__attribute__((section(".text.entry"), used))
void app_main(const app_api_t *api)
{
    A = api;
    if (api->api_size < APP_API_SIZE_K10_LANG || !api->k10_lang) {
        api->display_clear();
        api->print_normal("UPDATE FIRMWARE", 0, 127, 3);
        api->blit_full();
        api->delay_ms(2000);
        return;
    }
    char name[16];
    if (api->k10_aprs(APP_K10_TEXT, name, 0) >= 0) {
        uint8_t n = 0;
        for (; n < TEXT_MAX && name[n]; n++) text[n] = name[n];
        while (n && text[n - 1u] == ' ') n--;
        text[n] = 0;
    }
    draw();
    for (uint8_t prev = api->get_key();;) {     /* the key that opened it may still be down */
        const uint8_t k = api->get_key();
        if (k == prev) { api->delay_ms(20); continue; }
        prev = k;
        if (k == APP_KEY_INVALID) continue;
        if (!keys[0] && k == APP_KEY_MENU) {
            if (text[0]) api->k10_aprs(APP_K10_TEXT, text, len(text));
            return;
        }
        if (!keys[0] && !text[0] && k == APP_KEY_EXIT)
            return;
        key(k);
        draw();
    }
}
