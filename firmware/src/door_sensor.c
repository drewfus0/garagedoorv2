#include "door_sensor.h"

static DoorState map_raw_to_state(bool raw_high, bool inverted) {
    // Existing wiring: HIGH = Closed, LOW = Open when inverted == false.
    bool is_closed = inverted ? !raw_high : raw_high;
    return is_closed ? DOOR_STATE_CLOSED : DOOR_STATE_OPEN;
}

void door_sensor_init(DoorSensor *sensor, uint32_t debounce_ms, bool inverted) {
    sensor->debounce_ms = debounce_ms;
    sensor->inverted = inverted;
    sensor->has_raw_sample = false;
    sensor->last_raw_high = false;
    sensor->has_stable_raw = false;
    sensor->stable_raw_high = false;
    sensor->raw_changed_at_ms = 0U;
    sensor->stable_state = DOOR_STATE_UNKNOWN;
}

bool door_sensor_update(DoorSensor *sensor, bool raw_pin_high, uint32_t now_ms) {
    if (!sensor->has_raw_sample) {
        sensor->has_raw_sample = true;
        sensor->last_raw_high = raw_pin_high;
        sensor->raw_changed_at_ms = now_ms;

        if (sensor->debounce_ms == 0U) {
            sensor->has_stable_raw = true;
            sensor->stable_raw_high = raw_pin_high;
            DoorState next = map_raw_to_state(raw_pin_high, sensor->inverted);
            if (next != sensor->stable_state) {
                sensor->stable_state = next;
                return true;
            }
        }
        return false;
    }

    if (raw_pin_high != sensor->last_raw_high) {
        sensor->last_raw_high = raw_pin_high;
        sensor->raw_changed_at_ms = now_ms;
        return false;
    }

    uint32_t stable_for = now_ms - sensor->raw_changed_at_ms;
    if (stable_for >= sensor->debounce_ms) {
        if (!sensor->has_stable_raw || sensor->stable_raw_high != raw_pin_high) {
            sensor->has_stable_raw = true;
            sensor->stable_raw_high = raw_pin_high;
            DoorState next = map_raw_to_state(raw_pin_high, sensor->inverted);
            if (next != sensor->stable_state) {
                sensor->stable_state = next;
                return true;
            }
        }
    }

    return false;
}

bool door_sensor_set_inverted(DoorSensor *sensor, bool inverted) {
    if (sensor->inverted == inverted) {
        return false;
    }
    sensor->inverted = inverted;
    if (!sensor->has_stable_raw) {
        return false;
    }
    DoorState next = map_raw_to_state(sensor->stable_raw_high, sensor->inverted);
    if (next != sensor->stable_state) {
        sensor->stable_state = next;
        return true;
    }
    return false;
}

DoorState door_sensor_state(const DoorSensor *sensor) {
    return sensor->stable_state;
}

const char *door_sensor_state_str(DoorState state) {
    switch (state) {
        case DOOR_STATE_CLOSED:
            return "closed";
        case DOOR_STATE_OPEN:
            return "open";
        case DOOR_STATE_UNKNOWN:
        default:
            return "unknown";
    }
}
