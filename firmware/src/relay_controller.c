#include "relay_controller.h"

void relay_controller_init(RelayController *ctrl, uint32_t pulse_ms, uint32_t cooldown_ms) {
    ctrl->state = RELAY_STATE_IDLE;
    ctrl->pulse_ms = pulse_ms > 0U ? pulse_ms : RELAY_DEFAULT_PULSE_MS;
    ctrl->cooldown_ms = cooldown_ms;
    ctrl->state_started_ms = 0U;
    ctrl->pulse_timer_started = false;
}

bool relay_controller_trigger(RelayController *ctrl, uint32_t now_ms) {
    // An armed pulse whose timer has not started is busy; ticking here would start its timer
    // without the pin being driven, shortening the pulse.
    if (ctrl->state == RELAY_STATE_PULSING && !ctrl->pulse_timer_started) {
        return false;
    }

    // Advance state first in case cooldown just expired before trigger was called.
    relay_controller_tick(ctrl, now_ms);

    if (ctrl->state != RELAY_STATE_IDLE) {
        return false;
    }

    ctrl->state = RELAY_STATE_PULSING;
    ctrl->pulse_timer_started = false;
    ctrl->state_started_ms = now_ms;
    return true;
}

bool relay_controller_tick(RelayController *ctrl, uint32_t now_ms) {
    if (ctrl->state == RELAY_STATE_PULSING) {
        if (!ctrl->pulse_timer_started) {
            ctrl->pulse_timer_started = true;
            ctrl->state_started_ms = now_ms;
            return true;
        }
        uint32_t elapsed = now_ms - ctrl->state_started_ms;
        if (elapsed >= ctrl->pulse_ms) {
            if (ctrl->cooldown_ms == 0U) {
                ctrl->state = RELAY_STATE_IDLE;
            } else {
                uint32_t extra = elapsed - ctrl->pulse_ms;
                if (extra >= ctrl->cooldown_ms) {
                    ctrl->state = RELAY_STATE_IDLE;
                } else {
                    ctrl->state = RELAY_STATE_COOLDOWN;
                    ctrl->state_started_ms = now_ms - extra;
                }
            }
        }
    } else if (ctrl->state == RELAY_STATE_COOLDOWN) {
        uint32_t elapsed = now_ms - ctrl->state_started_ms;
        if (elapsed >= ctrl->cooldown_ms) {
            ctrl->state = RELAY_STATE_IDLE;
        }
    }

    return ctrl->state == RELAY_STATE_PULSING;
}

bool relay_controller_is_energized(const RelayController *ctrl) {
    return ctrl->state == RELAY_STATE_PULSING;
}

uint32_t relay_controller_cooldown_remaining_ms(const RelayController *ctrl, uint32_t now_ms) {
    if (ctrl->state == RELAY_STATE_IDLE) {
        return 0U;
    }

    if (ctrl->state == RELAY_STATE_PULSING) {
        uint32_t total = ctrl->pulse_ms + ctrl->cooldown_ms;
        if (!ctrl->pulse_timer_started) {
            return total;
        }
        uint32_t elapsed = now_ms - ctrl->state_started_ms;
        return (elapsed >= total) ? 0U : (total - elapsed);
    }

    // RELAY_STATE_COOLDOWN
    uint32_t elapsed = now_ms - ctrl->state_started_ms;
    return (elapsed >= ctrl->cooldown_ms) ? 0U : (ctrl->cooldown_ms - elapsed);
}
