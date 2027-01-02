#ifndef K10_LANG_H
#define K10_LANG_H

/* Language packs (LANGUAGE-PACKS.md): translations, glyphs and input tables in the external
 * flash, for any language. English stays in the firmware and is shown for whatever a pack does
 * not have. Nothing here knows a language. */
#include <stdbool.h>
#include <stdint.h>

#define K10_LANG_BASE  0x001A6000u
#define K10_LANG_END   0x001E4000u

/* FNV-1a of the class and its slash: the key of a text goes on from here. */
#define K10_LANG_MENU  0x5848080Fu   /* "menu/" */
#define K10_LANG_CAT   0x512D12F8u   /* "cat/"  */
#define K10_LANG_VAL   0x8AC457A9u   /* "val/"  */
#define K10_LANG_MSG   0x9715D3D7u   /* "msg/"  */
#define K10_LANG_APP   0x1AE5C36Bu   /* "name/": an app in the list */

#define K10_LANG_NAME  24u           /* a buffer for a menu or category name */

#ifdef ENABLE_K10_LANG
/* Looks for a pack. All of it is checked when its header was written, the last thing; at the start
 * only the header, for the CRC of a full pack takes 0.7 s. */
void K10_LANG_Check(bool all);
/* The host has written `size` bytes at `address`. */
void K10_LANG_Written(uint32_t address, uint32_t size);

/* The translation of `english`, in `buffer` (UTF-8, cut to `size`); `english` itself when there is
 * none. The two may be the same place. */
const char *K10_LANG_Text(uint32_t class, const char *english, char *buffer, uint8_t size);

/* UTF-8 text, `pitch` from 8: 12 pixel glyphs on the pages `to` and below, else 8 pixel glyphs on one
 * page. ASCII in the font of the firmware. Stops after `room` columns. Returns the columns used;
 * `to` NULL: only that. */
uint8_t K10_LANG_Draw(const char *s, uint8_t *to, uint8_t pitch, const uint8_t *font, uint8_t room);
uint8_t K10_LANG_Width(const char *s, uint8_t pitch);

bool    K10_LANG_Large(void);                   /* CJK: the names of the menu list all large, the status bar in English */
bool    K10_LANG_Wide(const char *s);           /* not ASCII alone */
uint8_t K10_LANG_Size(const char *s);           /* bytes of the first character */
void    K10_LANG_Trim(char *s);                 /* drops a last character that was cut */
#else
static inline const char *K10_LANG_Text(uint32_t class, const char *english, char *buffer, uint8_t size)
{
    (void)class; (void)buffer; (void)size;
    return english;
}
#endif

#endif
