#ifndef GARAGEDOOR_RELAY_CONTROLLER_H
#define GARAGEDOOR_RELAY_CONTROLLER_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define RELAY_DEFAULT_PULSE_MS    500U
#define RELAY_DEFAULT_COOLDOWN_MS 3000U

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
} RelayController;

void relay_controller_init(RelayController *ctrl, uint32_t pulse_ms, uint32_t cooldown_ms);

// Attempts to start a relay pulse at `now_ms`.
// Returns true if pulse started, false if already pulsing or in cooldown.
bool relay_controller_trigger(RelayController *ctrl, uint32_t now_ms);

// Advances the state machine to `now_ms`.
// Returns true if the relay output should currently be energized (HIGH).
bool relay_controller_tick(RelayController *ctrl, uint32_t now_ms);

// Returns true iff the relay is currently in RELAY_STATE_PULSING.
bool relay_controller_is_energized(const RelayController *ctrl);

// Returns remaining milliseconds until the next trigger is permitted (0 when idle).
uint32_t relay_controller_cooldown_remaining_ms(const RelayController *ctrl, uint32_t now_ms);

#ifdef __cplusplus
}
#endif

#endif // GARAGEDOOR_RELAY_CONTROLLER_H
