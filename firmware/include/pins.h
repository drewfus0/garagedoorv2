#ifndef GARAGEDOOR_PINS_H
#define GARAGEDOOR_PINS_H

// WeMos D1 Mini Pro (ESP8266EX) GPIO pin assignments.
// GPIO5 (D1) and GPIO4 (D2) are safe non-boot-strapping pins that do not glitch HIGH on reset.

#define PIN_GARAGE_RELAY 5  // D1 - OUTPUT, idle LOW, 500 ms HIGH pulse
#define PIN_DOOR_SENSOR  4  // D2 - INPUT_PULLUP, debounced reed switch
#define PIN_STATUS_LED   2  // D4 - LED_BUILTIN, active LOW

#define RELAY_ACTIVE_LEVEL   HIGH
#define RELAY_INACTIVE_LEVEL LOW

#define STATUS_LED_ON  LOW
#define STATUS_LED_OFF HIGH

#endif // GARAGEDOOR_PINS_H
