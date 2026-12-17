#ifndef GARAGEDOOR_OTA_SIGNING_KEY_H
#define GARAGEDOOR_OTA_SIGNING_KEY_H

#include <pgmspace.h>

// RSA-2048 public key that verifies OTA firmware signatures (PKCS#1 v1.5, SHA-256).
// The matching private key is NOT in the repo; scripts/release-firmware.sh reads it from
// $OTA_SIGNING_KEY or ~/.garagedoor/ota_signing_private.pem. Losing it means future
// firmware can only be installed over USB. Replacing this key requires a USB flash or one
// last OTA signed with the old key.
static const char OTA_SIGNING_PUBLIC_KEY_PEM[] PROGMEM = R"PEM(
-----BEGIN PUBLIC KEY-----
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAxY7CArART7SVQzpvP6Gf
PB+aXRzkThTBJ5+/CtbGWHtvamQAVruk7fi6py+s5uBUQfHV5gNo29JKmsY60XtI
L/VIGIsJuGau/DCgfLCLkYblthePPatfpfv4MpJ4uFb+U+YfJ+obnHjDNdPdsTcK
mnAJeBLea0mmeieKz6mnX5SUh7a3emSW/gA7aryDQVWJP1QzkrgbDP/yUBtt6QJs
buoqAkpTttk1So1gkIVxIFtv/nGcLR/iUnqjvwC5BI6qTTLKyJdhbdzMKaKuqs9o
xdqLV0GHR5iR8hDWhoU3lP+Ed+QaEnRLpwgWsF5uA5uCSnDe4VO6kFOmt1AhP9oX
SwIDAQAB
-----END PUBLIC KEY-----
)PEM";

#endif // GARAGEDOOR_OTA_SIGNING_KEY_H
