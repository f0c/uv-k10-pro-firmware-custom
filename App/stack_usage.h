/* Copyright 2026 Armel F4HWN
 * Licensed under the Apache License, Version 2.0.
 */

#ifndef STACK_USAGE_H
#define STACK_USAGE_H

#include <stdint.h>

/* Overlay apps keep up to 3.6 KB on the stack, more than the UV-K10 Pro has
 * left. Buffers that are idle while an app runs are marked APP_LENT: the
 * linker puts them last, and the app's stack may grow over them. Whoever uses
 * one must set it up again after an app. Never mark anything that an interrupt,
 * the BLE link or app_get_key uses. */
#ifdef ENABLE_K10
#define APP_LENT __attribute__((section(".bss._app_lent")))
/* the same, next to the stack: an app that receives without the phone's audio takes these alone */
#define APP_LENT_AUDIO __attribute__((section(".bss._app_lent_audio")))
/* the nearest to the stack: nothing touches them while an app runs, whatever it does */
#define APP_LENT_IDLE __attribute__((section(".bss._app_lent_idle")))
extern uint8_t _app_lent;
#define STACK_BOTTOM _app_lent
#else
#define APP_LENT
#define APP_LENT_AUDIO
#define APP_LENT_IDLE
extern uint8_t _ebss;
#define STACK_BOTTOM _ebss
#endif

void STACK_WatermarkInit(void);
uint32_t STACK_FreeNow(void);
uint32_t STACK_FreeMinimum(void);

#endif
