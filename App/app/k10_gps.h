#ifndef APP_K10_GPS_H
#define APP_K10_GPS_H

#include <stdbool.h>
#include <stdint.h>

/* UV-K10 Pro built-in GNSS. The "GPS" setting (menu / side-key action) keeps
 * the module on in the background; the status page is the GNSS app. */
int32_t K10_GPS_Line(char *out, bool sky);   /* its sentences, APP_GNSS_LINE_MAX bytes */
void K10_GPS_SetEnabled(bool on);
void K10_GPS_Release(void);             /* off, whatever the setting: the main loop turns it on again */
void K10_GPS_Service10ms(void);
void K10_GPS_AppPoll(void);
bool K10_GPS_HasFix(void);
bool K10_GPS_Active(void);     /* GPS on and NMEA coming */
bool K10_GPS_Pos(int32_t *lat_ude, int32_t *lon_ude);
bool K10_GPS_ParseAprs(const char *la, const char *lo, int32_t *lat_ude, int32_t *lon_ude);
typedef struct { uint16_t kmh, course; int16_t alt; } k10_gps_move_t;
void K10_GPS_Move(k10_gps_move_t *m);   /* of the last sentences, 0 without a fix */
bool K10_GPS_Epoch(uint32_t *t);
bool K10_GPS_Utc(uint8_t hms[3]);
/* position from the phone (BLE handshake 0x02BC): lat/lon ddmm.mmmm x 10000 */
void K10_GPS_SetPhonePos(uint32_t lat, char ns, uint32_t lon, char ew);
bool K10_GPS_PhonePos(int32_t *lat_ude, int32_t *lon_ude);   /* the phone's, microdegrees */
/* unified best own position: 1) GNSS fix, 2) BLE phone, 3) APRS TX stored fixed */
bool K10_GPS_BestPos(int32_t *lat_ude, int32_t *lon_ude);
/* for overlay apps (API gps_position): unified best position;
 * centi-arcseconds (360000 per degree) */
bool K10_GPS_AppPos(int32_t *lat_cas, int32_t *lon_cas);

#endif
