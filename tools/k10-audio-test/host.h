#ifndef HOST_H
#define HOST_H
#include <stdint.h>
#include <stdbool.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <math.h>
#include "k10_lang.h"
int ACTION_AppText(char *p, uint16_t n);
#define __disable_irq()
#define __enable_irq()
#define ADC1 (&ADC1R)
#define DMA1 0
#define TIM3 0
enum { LL_ADC_CHANNEL_8, LL_ADC_CHANNEL_9, LL_ADC_SAMPLINGTIME_41CYCLES_5, LL_ADC_REG_RANK_1, LL_ADC_REG_TRIG_EXT_TIM3_TRGO,
       LL_ADC_REG_TRIG_SOFTWARE, LL_ADC_REG_DMA_TRANSFER_UNLIMITED, LL_ADC_REG_DMA_TRANSFER_NONE, LL_ADC_REG_TRIG_EXT_RISING,
       LL_AHB1_GRP1_PERIPH_DMA1, LL_DMA_CHANNEL_1, LL_SYSCFG_DMA_MAP_ADC1, LL_DMA_DIRECTION_PERIPH_TO_MEMORY, LL_DMA_MODE_CIRCULAR,
       LL_DMA_PERIPH_NOINCREMENT, LL_DMA_PDATAALIGN_HALFWORD, LL_DMA_MEMORY_INCREMENT, LL_DMA_MDATAALIGN_HALFWORD, LL_DMA_PRIORITY_MEDIUM,
       DMA1_Channel1_IRQn, LL_APB1_GRP1_PERIPH_TIM3, LL_TIM_TRGO_UPDATE, LL_APB1_GRP2_PERIPH_ADC1,
       FUNCTION_FOREGROUND, FUNCTION_TRANSMIT, FUNCTION_MONITOR, FUNCTION_INCOMING, FUNCTION_RECEIVE, FUNCTION_POWER_SAVE };
typedef struct { uint32_t Direction, Mode, PeriphOrM2MSrcAddress, PeriphOrM2MSrcIncMode, PeriphOrM2MSrcDataSize, MemoryOrM2MDstAddress,
                 MemoryOrM2MDstIncMode, MemoryOrM2MDstDataSize, NbData, Priority; } LL_DMA_InitTypeDef;
typedef struct { uint32_t DR; } adc_t; extern adc_t ADC1R;
#define ADC1_DUMMY
#define X(...) ((void)0)
#define LL_ADC_SetChannelSamplingTime X
#define LL_ADC_REG_SetSequencerRanks X
#define LL_ADC_REG_SetTriggerSource X
#define LL_ADC_REG_SetDMATransfer X
#define LL_SYSCFG_SetDMARemap X
#define LL_DMA_StructInit(p) memset(p, 0, sizeof(*(p)))
#define LL_DMA_Init X
#define LL_DMA_ClearFlag_GI1 X
#define LL_DMA_EnableIT_HT X
#define LL_DMA_EnableIT_TC X
#define NVIC_SetPriority X
#define NVIC_EnableIRQ X
#define NVIC_DisableIRQ X
#define LL_DMA_EnableChannel X
#define LL_DMA_DisableChannel X
#define LL_AHB1_GRP1_EnableClock X
#define LL_APB1_GRP1_EnableClock X
#define LL_TIM_DisableCounter X
#define LL_TIM_EnableCounter X
#define LL_TIM_SetPrescaler X
#define LL_TIM_SetAutoReload X
#define LL_TIM_SetTriggerOutput X
#define LL_TIM_GenerateEvent_UPDATE X
#define LL_ADC_REG_StartConversionExtTrig X
#define LL_ADC_REG_StartConversionSWStart X
#define LL_ADC_ClearFlag_EOS X
#define LL_ADC_IsActiveFlag_EOS(a) 1
#define LL_ADC_REG_ReadConversionData12(a) 1234
#define LL_APB1_GRP2_ForceReset X
#define LL_APB1_GRP2_ReleaseReset X
#define LL_DMA_IsActiveFlag_HT1(a) 0
#define LL_DMA_IsActiveFlag_TC1(a) 0
#define LL_DMA_ClearFlag_HT1 X
#define LL_DMA_ClearFlag_TC1 X
uint32_t LL_DMA_GetDataLength(int d, int ch);
int LL_ADC_REG_GetTriggerSource(void *a); int LL_ADC_REG_GetDMATransfer(void *a);
void BOARD_ADC_Init(void);
extern int gCurrentFunction;
bool K10_BLE_Linked(void); bool K10_BLE_SendAudio(const uint8_t *p, uint16_t n);
#define APP_LENT
#define APP_LENT_AUDIO
#define LL_ADC_REG_StopConversionExtTrig X
bool FUNCTION_IsRx(void); bool K10_PROTO_SiActive(void); typedef struct { uint8_t Rssi, Snr; } K10_SiStatus_t; const K10_SiStatus_t *K10_PROTO_Si(void); void K10_PROTO_Wake(void);
bool K10_PROTO_CalTxActive(void); void K10_BLE_ClearScratch(void); bool APP_OverlayRunning(void);
extern int16_t gK10VfoRssi[2]; extern struct eeprom { uint8_t RX_VFO; } gEeprom;
/* k10_aprs.c */
enum { DISPLAY_MAIN = 1, DISPLAY_MENU = 2 }; extern int gScreenToDisplay;
typedef enum { KEY_INVALID = 19, KEY_EXIT = 13, KEY_PTT = 16, KEY_UP = 11, KEY_DOWN = 12, KEY_MENU = 10 } KEY_Code_t;
KEY_Code_t KEYBOARD_Poll(void);
void PY25Q16_ReadBuffer(uint32_t a, void *p, uint32_t n); void PY25Q16_WriteBuffer(uint32_t a, const void *p, uint32_t n, bool app);
void PY25Q16_SectorErase(uint32_t a);
void ST7565_BlitFullScreen(void); void SYSTEM_DelayMs(uint32_t ms); void UI_DisplayClear(void);
void UI_PrintStringSmallNormal(const char *s, uint8_t a, uint8_t b, uint8_t l); void UI_PrintStringSmallBold(const char *s, uint8_t a, uint8_t b, uint8_t l);
#define FONT_SMALL_PITCH 6
typedef struct { uint16_t year; uint8_t month, day, hour, min, sec; } k10_tm_t;
uint32_t K10_Clock_ToLocal(uint32_t utc); void K10_Clock_Split(uint32_t t, k10_tm_t *tm);
void UI_PrintString(const char *s, uint8_t a, uint8_t b, uint8_t l, uint8_t w);
void GUI_DisplaySmallest(const char *s, uint8_t x, uint8_t y, bool sb, bool fill);
extern uint8_t gFrameBuffer[7][128];
#define LCD_WIDTH 128
extern bool gUpdateDisplay, gUpdateStatus; extern uint8_t gSetting_k10_aprs_pos;
uint32_t K10_Clock_Utc(void); bool K10_Clock_Valid(void);
bool K10_GPS_Pos(int32_t *la, int32_t *lo); bool K10_GPS_PhonePos(int32_t *la, int32_t *lo);
void PY25Q16_SectorErasePhysical(uint32_t a); void PY25Q16_WriteBufferPhysical(uint32_t a, const void *p, uint32_t n);
void K10_Clock_FromHost(uint32_t t); void K10_Clock_ShortText(char *s, uint32_t utc); uint32_t K10_Clock_Local(void);
bool K10_GPS_BestPos(int32_t *la, int32_t *lo); void BACKLIGHT_TurnOn(void);
extern uint8_t gInputBoxIndex; extern bool gWasFKeyPressed;
/* the automatic ACK and the beacon: App/apps/aprs/test/k10.py; here they are off */
#define APP_OK 0
#define APRS_OPT_ACK 2u
#define APRS_OPT_BEACON 4u
#define APRS_OPT_PHONE 0x20u
#define APP_K10_APRS_OUT 0x322000u
#define APP_K10_APRS_OUT_MAX 158u
bool APP_OverlayRunning(void);
#include "apps/aprs_profile.h"
enum { MODULATION_FM, BK4819_REG_0C = 0x0C, BK4819_REG_67 = 0x67, SCAN_OFF = 0 };
typedef struct { uint32_t Frequency; } fr_t; typedef struct { fr_t *pRX, *pTX; bool TX_LOCK; int Modulation; } VFO_Info_t;
extern VFO_Info_t *gRxVfo, *gTxVfo; extern uint8_t gBatteryDisplayLevel; extern bool gPttIsPressed; extern int8_t gScanStateDir;
uint32_t SCHEDULER_GetTick10ms(void); uint16_t BK4819_ReadRegister(int r); uint8_t SETTINGS_FetchAprsOptions(void);
bool APP_AprsStation(char *c, uint8_t *r); uint8_t APP_RunNamedService(const char *n); bool TX_refused(uint32_t f, bool l);
bool GPIO_IsPttPressed(void); bool SerialConfigInProgress(void);
/* app_api.h asserts 32-bit offsets: what k10_aprs.c uses of it */
typedef struct { int32_t lat_cas, lon_cas; } app_gps_position_t;
enum { APP_K10_APRS_POSITION = 0, APP_K10_APRS_LOG_TX = 1, APP_K10_APRS_ONESHOT = 2, APP_K10_APRS_LOG_COUNT = 3, APP_K10_APRS_LOG_GET = 4,
       APP_K10_APRS_LOG_RX = 5, APP_K10_APRS_VIEW = 6, APP_K10_TEXT = 23, APP_K10_TIME = 7, APP_K10_APRS_ACK = 12 , APP_K10_GNSS = 9, APP_K10_SCAN_RESULT = 10, APP_K10_SAVE_CH = 11, APP_K10_RFLOG = 20, APP_K10_TRACK = 21 };
static int K10_RFLOG_App(uint16_t n) { (void)n; return 0; }
static int K10_TRACK_App(void *p, uint16_t n) { (void)p; (void)n; return 0; } int beaconed, smartDue; static bool K10_TRACK_BeaconDue(void) { return smartDue; } static void K10_TRACK_Beaconed(void) { beaconed++; smartDue = 0; }
typedef struct { char when[12]; uint8_t dir, pad; uint16_t len; uint8_t frame[232]; } app_k10_aprs_rec_t;
void UART_K10_ForwardAprs(const uint8_t *f, uint16_t n);

/* aprs_ctl */
enum { APP_APRS_POLL, APP_APRS_BUSY, APP_APRS_COUNT, APP_APRS_READ, APP_APRS_CLEAR, APP_APRS_TX_JOB, APP_APRS_TX_GUARD, APP_APRS_TX_DONE,
       APP_APRS_RX_STOP, APP_APRS_ACK_ID, APP_APRS_TAKE_ACK, APP_APRS_POLL_RESET_RX = 1, APP_APRS_ERROR = -1, APP_APRS_TX_JOB_BEACON = 1, APP_APRS_TX_JOB_ACK, APP_APRS_TX_JOB_PHONE };
typedef struct { uint16_t len; int16_t rssi; uint8_t buf[330]; } app_aprs_frame_t;
typedef struct { uint8_t kind, id_len, source[7], id[5]; } app_aprs_tx_job_t;
uint8_t APP_AprsInterval(void); bool APP_OverlayShortcutInstalled(uint8_t s); enum { APP_SHORTCUT_APRS = 6 }; int16_t BK4819_GetRSSI_dBm(void);

/* what the services for the apps GNSS and Freq Scan touch */
typedef int DCS_CodeType_t;
static bool gSetting_k10_gps, gRequestSaveSettings, gScanUseCssResult;
static DCS_CodeType_t gScanCssResultType; static uint8_t gScanCssResultCode;
static int APP_StagedChannel(uint16_t ch) { (void)ch; return 0; }
#ifndef HOST_SI
#define HOST_SI
enum { APP_K10_SI = 8, APP_K10_SI_TUNED = 2, APP_K10_SI_QUIET = 4, APP_K10_TIME_SET = 0xFFFF };
static void APP_PhoneSw(void) {}
enum { APP_PHONE_SW = 2 };
static uint8_t APP_PhoneWelcome(void) { return 0; }
static int K10_PROTO_SiService(void *p, uint16_t n) { return 0; }
#endif
#ifndef HOST_BK
#define HOST_BK
#define BK4819_GPIO1_PIN29_PA_ENABLE 1
bool BK4819_IsGpioOutSet(int g);
int16_t BK4819_GetRSSI_dBm(void);
#endif
#endif
