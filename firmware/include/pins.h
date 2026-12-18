#ifndef GARAGEDOOR_PINS_H
#define GARAGEDOOR_PINS_H

// LOLIN D32 PRO v2.0.0 (ESP32-WROVER) GPIO pin assignments.
//
// Avoid on this board: GPIO0/2/12/15 (boot strapping; GPIO12 also selects the 1.8 V flash
// voltage), GPIO16/17 (wired to PSRAM, not on the header), GPIO34-39 (input-only, no pull-ups),
// GPIO14/27/32/33 (shared with the LOLIN TFT connector).

// Relay: Panasonic AQY212EH PhotoMOS (opto-isolated SSR) input LED, driven through a series
// resistor (~330 ohm gives ~6 mA). GPIO26 floats during reset/boot and is never driven by the
// boot ROM, so the relay stays off until setup() drives it LOW.
#define PIN_GARAGE_RELAY 26  // OUTPUT, idle LOW, 300 ms HIGH pulse

// Reed switch to GND. GPIO4 doubles as the TF-card CS line and has an onboard 10k pull-up (R2),
// which also helps on a long sensor cable. Leave the TF slot empty.
#define PIN_DOOR_SENSOR  4   // INPUT_PULLUP, debounced reed switch

// Onboard blue LED: 3V3 -> 2k -> LED -> GPIO5, so it is active LOW. GPIO5 is a strapping pin,
// which is harmless here (it flickers during boot).
#define PIN_STATUS_LED   5   // LED_BUILTIN, active LOW

// Factory-reset touch pad: a bare wire or metal pad on GPIO13 (touch channel T4). The board has no
// BOOT button, and GPIO13 is not a strapping pin and not on the TFT connector. Hold 3 s: reset and
// keep WiFi; hold 10 s: reset everything (see factory_reset.h). Nothing attached = never triggers.
#define PIN_RESET_TOUCH  13  // touchRead(), capacitive

#define RELAY_ACTIVE_LEVEL   HIGH
#define RELAY_INACTIVE_LEVEL LOW

#define STATUS_LED_ON  LOW
#define STATUS_LED_OFF HIGH

#endif // GARAGEDOOR_PINS_H
