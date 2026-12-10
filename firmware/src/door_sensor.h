#ifndef GARAGEDOOR_DOOR_SENSOR_H
#define GARAGEDOOR_DOOR_SENSOR_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define DOOR_SENSOR_DEFAULT_DEBOUNCE_MS 50U

typedef enum {
    DOOR_STATE_UNKNOWN = 0,
    DOOR_STATE_CLOSED = 1,
    DOOR_STATE_OPEN = 2
} DoorState;

typedef struct {
    uint32_t debounce_ms;
    bool inverted;
    bool has_raw_sample;
    bool last_raw_high;
    bool has_stable_raw;
    bool stable_raw_high;
    uint32_t raw_changed_at_ms;
    DoorState stable_state;
} DoorSensor;

void door_sensor_init(DoorSensor *sensor, uint32_t debounce_ms, bool inverted);

// Feeds a raw GPIO sample (true = HIGH, false = LOW) at timestamp `now_ms`.
// Returns true if the debounced DoorState changed.
bool door_sensor_update(DoorSensor *sensor, bool raw_pin_high, uint32_t now_ms);

// Updates polarity configuration. Returns true if the derived DoorState changed.
bool door_sensor_set_inverted(DoorSensor *sensor, bool inverted);

DoorState door_sensor_state(const DoorSensor *sensor);

const char *door_sensor_state_str(DoorState state);

#ifdef __cplusplus
}
#endif

#endif // GARAGEDOOR_DOOR_SENSOR_H
