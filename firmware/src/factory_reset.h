#ifndef GARAGEDOOR_FACTORY_RESET_H
#define GARAGEDOOR_FACTORY_RESET_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Hold times for the factory-reset touch pad. The action fires on release, so a person can watch the
// status LED and let go at the stage they want.
#define FACTORY_RESET_KEEP_WIFI_MS 3000U   // hold >= 3 s: forget the Firebase login and LAN secret
#define FACTORY_RESET_ALL_MS       10000U  // hold >= 10 s: also forget WiFi networks and settings
#define FACTORY_RESET_MAX_HOLD_MS  30000U  // hold longer than this: treated as a stuck pad, ignored
#define FACTORY_RESET_RELEASE_MS   150U    // a gap shorter than this does not end a hold

// Capacitive touch: ESP32 touchRead() values drop when the pad is touched. A sample counts as a touch
// below this percentage of the untouched baseline.
#define TOUCH_THRESHOLD_PERCENT 66U

typedef enum {
    FACTORY_RESET_NONE = 0,
    FACTORY_RESET_KEEP_WIFI = 1,
    FACTORY_RESET_ALL = 2
} FactoryResetAction;

typedef enum {
    FACTORY_RESET_STAGE_IDLE = 0,       // not touched, or touched for less than the first stage
    FACTORY_RESET_STAGE_KEEP_WIFI = 1,  // releasing now resets and keeps WiFi
    FACTORY_RESET_STAGE_ALL = 2,        // releasing now resets everything
    FACTORY_RESET_STAGE_STUCK = 3       // held too long; releasing does nothing
} FactoryResetStage;

typedef struct {
    uint32_t keep_wifi_ms;
    uint32_t all_ms;
    uint32_t max_hold_ms;
    uint32_t release_ms;
    bool holding;
    uint32_t hold_started_ms;
    uint32_t last_touch_ms;
} FactoryResetButton;

void factory_reset_init(
    FactoryResetButton *button,
    uint32_t keep_wifi_ms,
    uint32_t all_ms,
    uint32_t max_hold_ms,
    uint32_t release_ms);

// Feeds one sample (true = touched) at `now_ms`. Returns the action to run when a hold has just ended,
// otherwise FACTORY_RESET_NONE.
FactoryResetAction factory_reset_update(FactoryResetButton *button, bool touched, uint32_t now_ms);

// What releasing at `now_ms` would do, for LED feedback.
FactoryResetStage factory_reset_stage(const FactoryResetButton *button, uint32_t now_ms);

// Untouched-baseline tracking for a capacitive pad. The baseline follows slow drift (temperature,
// humidity) only while the pad is not touched, so a long hold does not teach it the touched value.
typedef struct {
    bool has_baseline;
    uint32_t baseline;
} ResetTouchPad;

void reset_pad_init(ResetTouchPad *pad);

// Feeds one raw touchRead() value and returns true if it counts as a touch.
bool reset_pad_update(ResetTouchPad *pad, uint32_t raw);

#ifdef __cplusplus
}
#endif

#endif // GARAGEDOOR_FACTORY_RESET_H
