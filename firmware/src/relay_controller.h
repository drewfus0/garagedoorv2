#ifndef GARAGEDOOR_RELAY_CONTROLLER_H
#define GARAGEDOOR_RELAY_CONTROLLER_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define RELAY_DEFAULT_PULSE_MS    300U
#define RELAY_DEFAULT_COOLDOWN_MS 300U

typedef enum {
    RELAY_STATE_IDLE = 0,
    RELAY_STATE_PULSING = 1,
    RELAY_STATE_COOLDOWN = 2
} RelayState;

typedef struct {
    RelayState state;
    uint32_t pulse_ms;
    uint32_t cooldown_ms;
    uint32_t state_started_ms;
    // True once the current pulse's timer has started. A trigger only arms the pulse; the
    // timer starts on the first tick, which is the same call that drives the relay pin HIGH. This keeps
    // the full pulse length even when other work runs between trigger and the pin write.
    bool pulse_timer_started;
} RelayController;

void relay_controller_init(RelayController *ctrl, uint32_t pulse_ms, uint32_t cooldown_ms);

// Arms a relay pulse. The pulse timer starts on the next relay_controller_tick(), so the
// caller that drives the pin must tick promptly. is_energized() is true from the trigger on.
// Returns true if armed, false if already pulsing (or armed) or in cooldown.
bool relay_controller_trigger(RelayController *ctrl, uint32_t now_ms);

// Advances the state machine to `now_ms` (starting the timer of a freshly armed pulse).
// Returns true if the relay output should currently be energized (HIGH).
// Only the code that writes the relay pin should call this.
bool relay_controller_tick(RelayController *ctrl, uint32_t now_ms);

// Returns true iff a pulse is armed or in progress (RELAY_STATE_PULSING).
bool relay_controller_is_energized(const RelayController *ctrl);

// Returns remaining milliseconds until the next trigger is permitted (0 when idle).
uint32_t relay_controller_cooldown_remaining_ms(const RelayController *ctrl, uint32_t now_ms);

#ifdef __cplusplus
}
#endif

#endif // GARAGEDOOR_RELAY_CONTROLLER_H
