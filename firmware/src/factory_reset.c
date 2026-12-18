#include "factory_reset.h"

#include <stddef.h>

void factory_reset_init(
    FactoryResetButton *button,
    uint32_t keep_wifi_ms,
    uint32_t all_ms,
    uint32_t max_hold_ms,
    uint32_t release_ms) {
    if (button == NULL) {
        return;
    }
    button->keep_wifi_ms = keep_wifi_ms;
    button->all_ms = all_ms;
    button->max_hold_ms = max_hold_ms;
    button->release_ms = release_ms;
    button->holding = false;
    button->hold_started_ms = 0U;
    button->last_touch_ms = 0U;
}

static FactoryResetStage stage_for_duration(const FactoryResetButton *button, uint32_t held_ms) {
    if (held_ms > button->max_hold_ms) {
        return FACTORY_RESET_STAGE_STUCK;
    }
    if (held_ms >= button->all_ms) {
        return FACTORY_RESET_STAGE_ALL;
    }
    if (held_ms >= button->keep_wifi_ms) {
        return FACTORY_RESET_STAGE_KEEP_WIFI;
    }
    return FACTORY_RESET_STAGE_IDLE;
}

FactoryResetAction factory_reset_update(FactoryResetButton *button, bool touched, uint32_t now_ms) {
    if (button == NULL) {
        return FACTORY_RESET_NONE;
    }

    if (touched) {
        if (!button->holding) {
            button->holding = true;
            button->hold_started_ms = now_ms;
        }
        button->last_touch_ms = now_ms;
        return FACTORY_RESET_NONE;
    }

    if (!button->holding) {
        return FACTORY_RESET_NONE;
    }
    // Brief dropouts (a finger shifting on the pad) do not end the hold.
    if ((uint32_t)(now_ms - button->last_touch_ms) < button->release_ms) {
        return FACTORY_RESET_NONE;
    }

    button->holding = false;
    uint32_t held_ms = (uint32_t)(button->last_touch_ms - button->hold_started_ms);
    switch (stage_for_duration(button, held_ms)) {
        case FACTORY_RESET_STAGE_KEEP_WIFI:
            return FACTORY_RESET_KEEP_WIFI;
        case FACTORY_RESET_STAGE_ALL:
            return FACTORY_RESET_ALL;
        default:
            return FACTORY_RESET_NONE;
    }
}

FactoryResetStage factory_reset_stage(const FactoryResetButton *button, uint32_t now_ms) {
    if (button == NULL || !button->holding) {
        return FACTORY_RESET_STAGE_IDLE;
    }
    return stage_for_duration(button, (uint32_t)(now_ms - button->hold_started_ms));
}

void reset_pad_init(ResetTouchPad *pad) {
    if (pad == NULL) {
        return;
    }
    pad->has_baseline = false;
    pad->baseline = 0U;
}

bool reset_pad_update(ResetTouchPad *pad, uint32_t raw) {
    if (pad == NULL || raw == 0U) {
        // touchRead() returns 0 on a read error; never treat that as a touch.
        return false;
    }
    if (!pad->has_baseline) {
        pad->has_baseline = true;
        pad->baseline = raw;
        return false;
    }

    bool touched = (uint64_t)raw * 100U < (uint64_t)pad->baseline * TOUCH_THRESHOLD_PERCENT;
    if (!touched) {
        // Slow exponential average (1/16 per sample) so drift is followed but noise is not.
        uint32_t base = pad->baseline;
        if (raw > base) {
            pad->baseline = base + (raw - base + 15U) / 16U;
        } else {
            pad->baseline = base - (base - raw) / 16U;
        }
    }
    return touched;
}
