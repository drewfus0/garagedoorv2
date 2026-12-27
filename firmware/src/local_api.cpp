#include "local_api.h"

#include <ArduinoJson.h>
#include <WiFi.h>
#include <esp_system.h>

#include "version.h"

namespace {
constexpr uint32_t LAN_REBOOT_GRACE_MS = 300U;

const char *resetReasonStr(esp_reset_reason_t reason) {
    switch (reason) {
        case ESP_RST_POWERON:   return "poweron";
        case ESP_RST_EXT:       return "ext";
        case ESP_RST_SW:        return "sw";
        case ESP_RST_PANIC:     return "panic";
        case ESP_RST_INT_WDT:   return "int_wdt";
        case ESP_RST_TASK_WDT:  return "task_wdt";
        case ESP_RST_WDT:       return "wdt";
        case ESP_RST_DEEPSLEEP: return "deepsleep";
        case ESP_RST_BROWNOUT:  return "brownout";
        case ESP_RST_SDIO:      return "sdio";
        default:                return "unknown";
    }
}

const char *encryptionToStr(wifi_auth_mode_t enc) {
    switch (enc) {
        case WIFI_AUTH_OPEN:            return "open";
        case WIFI_AUTH_WEP:             return "wep";
        case WIFI_AUTH_WPA_PSK:         return "wpa";
        case WIFI_AUTH_WPA2_PSK:        return "wpa2";
        case WIFI_AUTH_WPA_WPA2_PSK:    return "wpa_wpa2";
        case WIFI_AUTH_WPA2_ENTERPRISE: return "wpa2_enterprise";
        case WIFI_AUTH_WPA3_PSK:        return "wpa3";
        case WIFI_AUTH_WPA2_WPA3_PSK:   return "wpa2_wpa3";
        default:                        return "unknown";
    }
}

const char *COLLECTED_HEADERS[] = {"X-Nonce", "X-Signature", "X-User"};

// Minimal local setup/control UI served from flash (const data stays in flash on the ESP32).
// Uses sessionStorage for the setup secret, textContent-only DOM updates, and
// HMAC-SHA256 challenge-response (Web Crypto with pure-JS fallback over HTTP LAN/AP).
const char LOCAL_UI_HTML[] PROGMEM = R"rawliteral(<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Garage Door Controller</title>
<style>
:root{font-family:system-ui,-apple-system,sans-serif;color-scheme:dark light}
body{max-width:520px;margin:1.5rem auto;padding:0 1rem;line-height:1.45}
.card{border:1px solid #8884;border-radius:10px;padding:1rem;margin-bottom:1rem}
label{display:block;font-size:.9rem;margin-top:.5rem}
input,button{font:inherit;padding:.5rem .7rem;border-radius:6px;border:1px solid #8886}
input{width:100%;box-sizing:border-box;margin-top:.2rem}
button{cursor:pointer;margin-top:.6rem}
.row{display:flex;gap:.5rem;flex-wrap:wrap;align-items:center}
.pill{display:inline-block;padding:.2rem .6rem;border-radius:999px;background:#8883;font-weight:600}
#secret{font-family:ui-monospace,Consolas,monospace;font-size:.85rem}
.hint{font-size:.85rem;margin-top:.3rem}
.bad{color:#d33}.ok{color:#2a2}
pre{overflow:auto;font-size:.82rem;background:#8882;padding:.5rem;border-radius:6px}
</style>
</head>
<body>
<h1 id="title">Garage Door</h1>
<div class="card">
  <div class="row"><strong>Device:</strong> <span id="devId">-</span> <span class="pill" id="mode">-</span></div>
  <div class="row" style="margin-top:.4rem"><strong>Door:</strong> <span class="pill" id="door">unknown</span> <span id="meta"></span></div>
  <div class="row">
    <button id="btnToggle" type="button">Toggle Garage Door</button>
    <button id="btnRefresh" type="button">Refresh Status</button>
  </div>
</div>
<div class="card">
  <h3 id="authTitle">Setup Secret</h3>
  <p class="hint" id="adoptedNote" hidden>This device is adopted. Sign in with your User ID and per-user LAN key (admin or manage_users needed for WiFi), or use the Android app.</p>
  <label id="uidWrap" hidden>User ID (X-User, required when adopted)
    <input id="uid" type="text" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false" placeholder="Firebase UID">
  </label>
  <label id="secretLabel">64-char hex setup secret (stored in sessionStorage only)
    <input id="secret" type="text" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false" placeholder="Filled in automatically on the setup network">
  </label>
  <div class="hint" id="secretHint"></div>
  <button id="btnSaveSecret" type="button">Use Key</button>
</div>
<div class="card">
  <h3>WiFi Networks</h3>
  <div id="netList"></div>
  <label>SSID <input id="ssid" type="text" autocomplete="off"></label>
  <label>Password (blank keeps existing on update) <input id="pass" type="text" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false"></label>
  <div class="row">
    <button id="btnAddWifi" type="button">Save WiFi</button>
    <button id="btnScan" type="button">Scan</button>
  </div>
  <pre id="scanOut" hidden></pre>
</div>
<pre id="log">Ready.</pre>
<script>
const $=id=>document.getElementById(id);
const log=m=>{$("log").textContent=String(m)};
const enc=s=>new TextEncoder().encode(s);
const toHex=b=>Array.from(b,x=>x.toString(16).padStart(2,"0")).join("");

// Compact pure-JS SHA-256 + HMAC-SHA256 fallback for non-HTTPS LAN/AP origins.
const K=[0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2];
const rotr=(x,n)=>(x>>>n)|(x<<(32-n));
function sha256(msg){
  const l=msg.length,n=((l+9+63)&~63),b=new Uint8Array(n);b.set(msg);b[l]=0x80;
  const dv=new DataView(b.buffer);dv.setUint32(n-8,Math.floor(l/0x20000000),false);dv.setUint32(n-4,(l<<3)>>>0,false);
  let h=[0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19];
  const w=new Uint32Array(64);
  for(let o=0;o<n;o+=64){
    for(let i=0;i<16;i++)w[i]=dv.getUint32(o+i*4,false);
    for(let i=16;i<64;i++){const s0=rotr(w[i-15],7)^rotr(w[i-15],18)^(w[i-15]>>>3),s1=rotr(w[i-2],17)^rotr(w[i-2],19)^(w[i-2]>>>10);w[i]=(w[i-16]+s0+w[i-7]+s1)>>>0;}
    let[a,b0,c,d,e,f,g,h0]=h;
    for(let i=0;i<64;i++){const S1=rotr(e,6)^rotr(e,11)^rotr(e,25),ch=(e&f)^(~e&g),t1=(h0+S1+ch+K[i]+w[i])>>>0,S0=rotr(a,2)^rotr(a,13)^rotr(a,22),mj=(a&b0)^(a&c)^(b0&c),t2=(S0+mj)>>>0;h0=g;g=f;f=e;e=(d+t1)>>>0;d=c;c=b0;b0=a;a=(t1+t2)>>>0;}
    h=[(h[0]+a)>>>0,(h[1]+b0)>>>0,(h[2]+c)>>>0,(h[3]+d)>>>0,(h[4]+e)>>>0,(h[5]+f)>>>0,(h[6]+g)>>>0,(h[7]+h0)>>>0];
  }
  const out=new Uint8Array(32),od=new DataView(out.buffer);h.forEach((v,i)=>od.setUint32(i*4,v,false));return out;
}
async function hmacHex(secret,msg){
  const kBytes=enc(secret),mBytes=enc(msg);
  if(window.crypto&&window.crypto.subtle){
    const key=await crypto.subtle.importKey("raw",kBytes,{name:"HMAC",hash:"SHA-256"},false,["sign"]);
    return toHex(new Uint8Array(await crypto.subtle.sign("HMAC",key,mBytes)));
  }
  let kb=kBytes.length>64?sha256(kBytes):kBytes;const k=new Uint8Array(64);k.set(kb);
  const ip=new Uint8Array(64+mBytes.length),op=new Uint8Array(96);
  for(let i=0;i<64;i++){ip[i]=k[i]^0x36;op[i]=k[i]^0x5c;}
  ip.set(mBytes,64);op.set(sha256(ip),64);return toHex(sha256(op));
}
async function signedFetch(method,path,obj){
  const secret=sessionStorage.getItem("localSecret")||"";
  const uid=(sessionStorage.getItem("lanUid")||"").trim();
  if(!secret)throw new Error("Enter a key first");
  const ch=await (await fetch("/api/v1/challenge")).json();
  const body=obj!==undefined?JSON.stringify(obj):"";
  const canonical=uid?method+"\n"+path+"\n"+ch.nonce+"\n"+uid+"\n"+body:method+"\n"+path+"\n"+ch.nonce+"\n"+body;
  const sig=await hmacHex(secret,canonical);
  const headers={"Content-Type":"application/json","X-Nonce":ch.nonce,"X-Signature":sig};
  if(uid)headers["X-User"]=uid;
  const res=await fetch(path,{method,headers,body:method==="GET"?undefined:body});
  const data=await res.json();
  if(res.status===401)throw new Error(uid?"Unauthorized: wrong User ID or LAN key":"Unauthorized: wrong setup secret, or the device is already adopted (enter User ID and LAN key)");
  if(!res.ok)throw new Error(data.message||data.error||("HTTP "+res.status));
  return data;
}
let isAdopted=false;
async function loadInfo(){
  const info=await (await fetch("/api/v1/info")).json();
  isAdopted=!!info.enrolled;
  $("title").textContent=info.name||"Garage Door";
  $("devId").textContent=info.deviceId+" (v"+info.firmwareVersion+")";
  $("mode").textContent=info.mode;
  $("adoptedNote").hidden=!isAdopted;
  $("uidWrap").hidden=!isAdopted&&!sessionStorage.getItem("lanUid");
  $("authTitle").textContent=isAdopted?"LAN Key":"Setup Secret";
  $("secretLabel").firstChild.textContent=isAdopted?"64-char hex per-user LAN key (stored in sessionStorage only) ":"64-char hex setup secret (stored in sessionStorage only) ";
  $("secret").placeholder=isAdopted?"64-char hex key from /devices/<id>/lanKeys/<uid>":"Filled in automatically on the setup network";
}
async function refreshAll(){
  await loadInfo();
  if(!sessionStorage.getItem("localSecret"))return;
  if(isAdopted&&!(sessionStorage.getItem("lanUid")||"").trim())return;
  const st=await signedFetch("GET","/api/v1/status");
  $("door").textContent=st.doorState;
  const wifiMeta=st.ssid?"WiFi "+st.ssid+" ("+st.rssi+" dBm)":"RSSI "+st.rssi+" dBm";
  $("meta").textContent="IP "+st.ip+" | "+wifiMeta+" | Up "+st.uptimeSec+"s";
  const wl=await signedFetch("GET","/api/v1/wifi/networks");
  const box=$("netList");box.textContent="";
  (wl.networks||[]).forEach(n=>{
    const row=document.createElement("div");row.className="row";
    const span=document.createElement("span");span.textContent=n.ssid+(n.enabled?"":" (disabled)");
    const del=document.createElement("button");del.type="button";del.textContent="Remove";
    del.onclick=async()=>{try{await signedFetch("DELETE","/api/v1/wifi/networks",{ssid:n.ssid});log("Removed "+n.ssid);await refreshAll();}catch(e){log(e.message);}};
    row.append(span,del);box.append(row);
  });
}
// Secrets are 64 lowercase hex chars; drop whitespace/line breaks from pasting and fix case.
function cleanSecret(v){return v.replace(/\s+/g,"").toLowerCase();}
function checkSecret(){
  const v=cleanSecret($("secret").value),h=$("secretHint");
  const bad=v.replace(/[0-9a-f]/g,"");
  if(!v){h.textContent="";h.className="hint";return false;}
  if(bad){h.textContent="Invalid characters: "+[...new Set(bad)].join(" ")+" (only 0-9 and a-f allowed)";h.className="hint bad";return false;}
  if(v.length!==64){h.textContent=v.length+" of 64 characters";h.className="hint bad";return false;}
  h.textContent="64 hex characters: format OK";h.className="hint ok";return true;
}
$("uid").value=sessionStorage.getItem("lanUid")||"";
$("secret").value=sessionStorage.getItem("localSecret")||"";
$("secret").oninput=checkSecret;
checkSecret();
$("btnSaveSecret").onclick=()=>{
  const v=cleanSecret($("secret").value);
  const u=$("uid").value.trim();
  $("secret").value=v;
  $("uid").value=u;
  if(isAdopted&&!u){log("Enter your Firebase User ID");return;}
  if(!checkSecret()){log("Key must be exactly 64 hex characters");return;}
  if(u)sessionStorage.setItem("lanUid",u);else sessionStorage.removeItem("lanUid");
  sessionStorage.setItem("localSecret",v);
  refreshAll().then(()=>log("Authenticated")).catch(e=>log(e.message));
};
$("btnRefresh").onclick=()=>refreshAll().then(()=>log("Refreshed")).catch(e=>log(e.message));
$("btnToggle").onclick=()=>signedFetch("POST","/api/v1/toggle",{}).then(r=>log("Toggle: "+JSON.stringify(r))).catch(e=>log(e.message));
$("btnAddWifi").onclick=()=>signedFetch("POST","/api/v1/wifi/networks",{ssid:$("ssid").value.trim(),password:$("pass").value,enabled:true}).then(r=>{log("Saved WiFi"+($("mode").textContent==="ap"?" (device is reconnecting to WiFi...)":""));$("pass").value="";return refreshAll().catch(()=>{});}).catch(e=>log(e.message));
$("btnScan").onclick=()=>signedFetch("GET","/api/v1/wifi/scan").then(r=>{$("scanOut").hidden=false;$("scanOut").textContent=JSON.stringify(r.networks,null,2);}).catch(e=>log(e.message));
// On the setup network of an unenrolled device, the device offers its secret (403 otherwise).
fetch("/api/v1/setup/secret").then(r=>r.ok?r.json():null).catch(()=>null).then(d=>{
  if(d&&d.localSecret){$("secret").value=d.localSecret;sessionStorage.setItem("localSecret",d.localSecret);checkSecret();log("Setup mode: the device filled in its setup secret");}
  return refreshAll();
}).catch(e=>log(e.message));
</script>
</body>
</html>
)rawliteral";
} // namespace

LocalApi::LocalApi() : server_(80) {}

void LocalApi::begin(
    ConfigStore *store,
    WifiService *wifi,
    RelayController *relay,
    DoorSensor *sensor) {
    store_ = store;
    wifi_ = wifi;
    relay_ = relay;
    sensor_ = sensor;
    hmac_auth_init(&hmac_, HMAC_DEFAULT_TTL_MS);

    server_.collectHeaders(COLLECTED_HEADERS, sizeof(COLLECTED_HEADERS) / sizeof(COLLECTED_HEADERS[0]));

    server_.on("/", HTTP_GET, [this]() { handleRoot(); });
    server_.on("/api/v1/info", HTTP_GET, [this]() { handleInfo(); });
    server_.on("/api/v1/setup/secret", HTTP_GET, [this]() { handleSetupSecret(); });
    server_.on("/api/v1/challenge", HTTP_GET, [this]() { handleChallenge(); });
    server_.on("/api/v1/status", HTTP_GET, [this]() { handleStatus(); });
    server_.on("/api/v1/toggle", HTTP_POST, [this]() { handleToggle(); });
    server_.on("/api/v1/wifi/networks", HTTP_GET, [this]() { handleWifiList(); });
    server_.on("/api/v1/wifi/scan", HTTP_GET, [this]() { handleWifiScan(); });
    server_.on("/api/v1/wifi/networks", HTTP_POST, [this]() { handleWifiUpsert(); });
    server_.on("/api/v1/wifi/networks", HTTP_DELETE, [this]() { handleWifiDelete(); });
    server_.on("/api/v1/device", HTTP_POST, [this]() { handleDeviceUpdate(); });
    server_.on("/api/v1/ota/update", HTTP_POST, [this]() { handleOtaUpdate(); });
    server_.on("/api/v1/reboot", HTTP_POST, [this]() { handleReboot(); });
    // OS connectivity checks from phones and laptops on the setup network. Answering them explicitly
    // (redirect to the setup page) avoids the core's "request handler not found" log on every probe
    // and makes the captive-portal page pop up.
    for (const char *probe : {"/generate_204", "/gen_204", "/hotspot-detect.html", "/library/test/success.html",
                              "/connecttest.txt", "/ncsi.txt", "/redirect", "/canonical.html", "/success.txt"}) {
        server_.on(probe, HTTP_GET, [this]() { handleNotFound(); });
    }
    server_.onNotFound([this]() { handleNotFound(); });

    server_.begin();
    Serial.println(F("[api] Local HTTP JSON API listening on port 80"));
}

void LocalApi::loop() {
    server_.handleClient();
}

bool LocalApi::consumeOtaRequested() {
    bool req = otaRequested_;
    otaRequested_ = false;
    return req;
}

bool LocalApi::consumeRebootRequested() {
    if (rebootRequested_ && (uint32_t)(millis() - rebootRequestedAtMs_) >= LAN_REBOOT_GRACE_MS) {
        rebootRequested_ = false;
        return true;
    }
    return false;
}

bool LocalApi::consumeDoorStateChanged() {
    bool changed = doorStateChanged_;
    doorStateChanged_ = false;
    return changed;
}

bool LocalApi::consumeMetaChanged() {
    bool changed = metaChanged_;
    metaChanged_ = false;
    return changed;
}

bool LocalApi::consumeLocalToggle(String &from, String &uid, bool &executed) {
    if (!localTogglePending_) {
        return false;
    }
    localTogglePending_ = false;
    from = localToggleFrom_;
    uid = localToggleUid_;
    executed = localToggleExecuted_;
    return true;
}

bool LocalApi::consumeCloudCredentialsChanged() {
    bool changed = cloudCredentialsChanged_;
    cloudCredentialsChanged_ = false;
    return changed;
}

void LocalApi::sendJson(int statusCode, const String &json) {
    server_.sendHeader(F("Cache-Control"), F("no-store"));
    server_.sendHeader(F("X-Content-Type-Options"), F("nosniff"));
    server_.send(statusCode, F("application/json"), json);
}

void LocalApi::sendError(int statusCode, const char *code, const char *message) {
    JsonDocument doc;
    doc["error"] = code;
    doc["message"] = message;
    String out;
    serializeJson(doc, out);
    sendJson(statusCode, out);
}

uint32_t LocalApi::clientId() {
    // Nonces are bound to the requester's IPv4 address (see hmac_auth_issue_nonce).
    return static_cast<uint32_t>(server_.client().remoteIP());
}

// Authenticates a signed request and checks the caller's level.
// - With X-User: the per-user key for that uid (LAN API v2 message format, uid included).
// - Without: the setup secret (v1 format). It has full access while the device is unenrolled and is
//   refused once enrolled: an enrolled device only accepts per-user keys.
// Sends 401 (bad signature, unknown user) or 403 (level too low) itself and returns false.
bool LocalApi::verifyHmac(const char *method, const char *path, const String &body, LanLevel minLevel) {
    String nonce = server_.header(F("X-Nonce"));
    String sig = server_.header(F("X-Signature"));
    String uid = server_.header(F("X-User"));
    callerUid_ = String();

    LanLevel level = LAN_LEVEL_NONE;
    bool ok = false;
    if (uid.length() > 0) {
        const LanKeyTable &keys = store_->lanKeys();
        int index = lan_uid_is_valid(uid.c_str()) ? lan_table_find(&keys, uid.c_str()) : -1;
        // An unknown uid still runs the check (with a key nothing can match) so the nonce is
        // consumed exactly as for a wrong signature.
        const char *key = index >= 0 ? keys.entries[index].key : "-";
        ok = hmac_auth_verify_user_request(&hmac_, clientId(), key, method, path, nonce.c_str(),
                                           uid.c_str(), body.c_str(), body.length(), sig.c_str(), millis());
        ok = ok && index >= 0;
        if (ok) {
            level = static_cast<LanLevel>(keys.entries[index].level);
            callerUid_ = uid;
        }
    } else {
        // Enrolled: still run the check with a key nothing can match, so the nonce is consumed.
        const char *secret = isEnrolled() ? "-" : store_->config().localSecret.c_str();
        ok = hmac_auth_verify_request(&hmac_, clientId(), secret, method, path, nonce.c_str(),
                                      body.c_str(), body.length(), sig.c_str(), millis());
        ok = ok && !isEnrolled();
        level = LAN_LEVEL_ADMIN;
    }

    if (!ok) {
        sendError(401, "unauthorized", "Invalid or expired HMAC challenge signature");
        return false;
    }
    if (level < minLevel) {
        sendError(403, "insufficient_level", "Your access level does not allow this request");
        return false;
    }
    return true;
}

void LocalApi::handleRoot() {
    server_.sendHeader(F("Cache-Control"), F("no-store"));
    server_.sendHeader(F("X-Content-Type-Options"), F("nosniff"));
    server_.send_P(200, PSTR("text/html; charset=utf-8"), LOCAL_UI_HTML);
}

void LocalApi::handleInfo() {
    const DeviceConfig &cfg = store_->config();
    JsonDocument doc;
    doc["deviceId"] = cfg.deviceId;
    doc["name"] = cfg.name;
    doc["firmwareVersion"] = FIRMWARE_VERSION;
    doc["apiVersion"] = LOCAL_API_VERSION;
    doc["mode"] = wifi_->modeStr();
    doc["enrolled"] = isEnrolled();

    String out;
    serializeJson(doc, out);
    sendJson(200, out);
}

bool LocalApi::isEnrolled() const {
    return store_->isEnrolled();
}

// True when this request arrived on the setup network's interface. The setup AP can now run next to
// the home WiFi (while unenrolled), so the check is the local address the connection was accepted
// on, not the client's subnet: a home LAN that also uses 192.168.4.0/24 must not count as setup.
bool LocalApi::clientOnSetupAp() {
    if (!wifi_->isSetupApActive()) {
        return false;
    }
    IPAddress ap = WiFi.softAPIP();
    if (server_.client().localIP() != ap) {
        return false;
    }
    return WiFi.status() != WL_CONNECTED || WiFi.localIP() != ap;
}

// Trust on first use: an unenrolled device hands its setup secret to clients that joined its own
// WPA2 setup network (whose password is derived from the private FACTORY_AP_SALT). The secret only
// works until the device is enrolled, and is never shown over the home LAN.
void LocalApi::handleSetupSecret() {
    if (!clientOnSetupAp() || isEnrolled()) {
        sendError(403, "not_in_setup", "The secret is only shown to setup-network clients of an unenrolled device");
        return;
    }
    JsonDocument doc;
    doc["deviceId"] = store_->config().deviceId;
    doc["localSecret"] = store_->config().localSecret;
    String out;
    serializeJson(doc, out);
    sendJson(200, out);
}

void LocalApi::handleChallenge() {
    uint8_t rnd[HMAC_NONCE_BYTES];
    ConfigStore::fillRandomBytes(rnd, sizeof(rnd));

    char nonceHex[HMAC_NONCE_HEX_LEN + 1];
    hmac_auth_issue_nonce(&hmac_, rnd, millis(), clientId(), nonceHex);

    JsonDocument doc;
    doc["nonce"] = nonceHex;
    doc["expiresInSec"] = HMAC_DEFAULT_TTL_MS / 1000U;

    String out;
    serializeJson(doc, out);
    sendJson(200, out);
}

void LocalApi::handleStatus() {
    if (!verifyHmac("GET", "/api/v1/status", String(), LAN_LEVEL_TOGGLE)) {
        return;
    }

    uint32_t nowMs = millis();
    JsonDocument doc;
    doc["doorState"] = door_sensor_state_str(door_sensor_state(sensor_));
    doc["uptimeSec"] = nowMs / 1000U;
    doc["freeHeap"] = ESP.getFreeHeap();
    doc["rssi"] = wifi_->currentRssi();
    doc["ssid"] = wifi_->currentSsid();
    doc["ip"] = wifi_->currentIp();
    doc["firebaseConnected"] = firebaseConnected_;
    doc["resetReason"] = resetReasonStr(esp_reset_reason());
    doc["sensorInverted"] = store_->config().sensorInverted;
    doc["relayActive"] = relay_controller_is_energized(relay_);
    doc["cooldownRemainingMs"] = relay_controller_cooldown_remaining_ms(relay_, nowMs);

    String out;
    serializeJson(doc, out);
    sendJson(200, out);
}

void LocalApi::handleToggle() {
    if (!isEnrolled()) {
        sendJson(403, F("{\"error\":\"device_not_adopted\"}"));
        return;
    }

    String body = server_.arg("plain");
    if (!verifyHmac("POST", "/api/v1/toggle", body, LAN_LEVEL_TOGGLE)) {
        return;
    }

    uint32_t nowMs = millis();
    String from = server_.client().remoteIP().toString();
    if (!relay_controller_trigger(relay_, nowMs)) {
        Serial.printf("[api] LAN toggle from %s rejected by cooldown\n", from.c_str());
        localToggleFrom_ = from;
        localToggleUid_ = callerUid_;
        localToggleExecuted_ = false;
        localTogglePending_ = true;
        JsonDocument doc;
        doc["error"] = "cooldown";
        doc["cooldownRemainingMs"] = relay_controller_cooldown_remaining_ms(relay_, nowMs);
        String out;
        serializeJson(doc, out);
        sendJson(429, out);
        return;
    }

    Serial.printf("[api] LAN toggle from %s\n", from.c_str());
    localToggleFrom_ = from;
    localToggleUid_ = callerUid_;
    localToggleExecuted_ = true;
    localTogglePending_ = true;
    JsonDocument doc;
    doc["status"] = "triggered";
    doc["pulseMs"] = relay_->pulse_ms;
    String out;
    serializeJson(doc, out);
    sendJson(200, out);
}

void LocalApi::handleWifiList() {
    if (!verifyHmac("GET", "/api/v1/wifi/networks", String(), LAN_LEVEL_MANAGE_USERS)) {
        return;
    }

    const DeviceConfig &cfg = store_->config();
    JsonDocument doc;
    JsonArray arr = doc["networks"].to<JsonArray>();
    for (size_t i = 0; i < cfg.wifiCount; ++i) {
        JsonObject item = arr.add<JsonObject>();
        item["ssid"] = cfg.wifiNetworks[i].ssid;
        item["enabled"] = cfg.wifiNetworks[i].enabled;
    }

    String out;
    serializeJson(doc, out);
    sendJson(200, out);
}

void LocalApi::handleWifiScan() {
    if (!verifyHmac("GET", "/api/v1/wifi/scan", String(), LAN_LEVEL_MANAGE_USERS)) {
        return;
    }

    // Don't tick here: only loop()'s pin write may start a pulse timer. loop() ticks every pass,
    // so is_energized() is current.
    if (relay_controller_is_energized(relay_)) {
        sendError(503, "relay_busy", "Cannot scan WiFi while relay pulse is active");
        return;
    }

    int n = WiFi.scanNetworks(/*async=*/false, /*show_hidden=*/false);
    JsonDocument doc;
    JsonArray arr = doc["networks"].to<JsonArray>();
    for (int i = 0; i < n; ++i) {
        JsonObject item = arr.add<JsonObject>();
        item["ssid"] = WiFi.SSID(i);
        item["rssi"] = WiFi.RSSI(i);
        item["channel"] = WiFi.channel(i);
        item["encryption"] = encryptionToStr(WiFi.encryptionType(i));
    }
    WiFi.scanDelete();

    String out;
    serializeJson(doc, out);
    sendJson(200, out);
}

void LocalApi::handleWifiUpsert() {
    String body = server_.arg("plain");
    if (!verifyHmac("POST", "/api/v1/wifi/networks", body, LAN_LEVEL_MANAGE_USERS)) {
        return;
    }

    JsonDocument doc;
    if (deserializeJson(doc, body)) {
        sendError(400, "invalid_json", "Request body must be valid JSON");
        return;
    }

    String ssid = doc["ssid"] | "";
    String password = doc["password"] | "";
    bool enabled = doc["enabled"] | true;

    if (ssid.isEmpty() || ssid.length() > 32) {
        sendError(400, "invalid_ssid", "SSID must be 1..32 characters");
        return;
    }

    if (!store_->upsertWifiNetwork(ssid, password, enabled)) {
        sendError(400, "save_failed", "Failed to save WiFi network (max 5 networks)");
        return;
    }

    if (wifi_->isApMode() && enabled) {
        wifi_->requestReconnect();
    }

    JsonDocument resp;
    resp["status"] = "saved";
    resp["ssid"] = ssid;
    String out;
    serializeJson(resp, out);
    sendJson(200, out);
}

void LocalApi::handleWifiDelete() {
    String body = server_.arg("plain");
    if (!verifyHmac("DELETE", "/api/v1/wifi/networks", body, LAN_LEVEL_MANAGE_USERS)) {
        return;
    }

    JsonDocument doc;
    if (deserializeJson(doc, body)) {
        sendError(400, "invalid_json", "Request body must be valid JSON");
        return;
    }

    String ssid = doc["ssid"] | "";
    if (ssid.isEmpty()) {
        sendError(400, "invalid_ssid", "SSID is required");
        return;
    }

    if (!store_->removeWifiNetwork(ssid)) {
        sendError(404, "not_found", "WiFi network not found");
        return;
    }

    JsonDocument resp;
    resp["status"] = "deleted";
    resp["ssid"] = ssid;
    String out;
    serializeJson(resp, out);
    sendJson(200, out);
}

void LocalApi::handleDeviceUpdate() {
    String body = server_.arg("plain");
    if (!verifyHmac("POST", "/api/v1/device", body, LAN_LEVEL_MANAGE_USERS)) {
        return;
    }

    JsonDocument doc;
    if (deserializeJson(doc, body)) {
        sendError(400, "invalid_json", "Request body must be valid JSON");
        return;
    }

    // Validate every field before touching the config, so a bad request changes nothing.
    struct StringField {
        const char *key;
        size_t maxLen;
        bool allowEmpty;
    };
    static const StringField kFields[] = {
        {"name", 64, false},
        {"firebaseApiKey", 128, true},
        {"firebaseDbUrl", 200, true},
        {"firebaseEmail", 128, true},
        {"firebasePassword", 128, true},
    };
    for (const StringField &f : kFields) {
        JsonVariant v = doc[f.key];
        if (v.isNull()) {
            continue;
        }
        if (!v.is<const char *>()) {
            sendError(400, "invalid_field", "String field has the wrong type");
            return;
        }
        size_t len = strlen(v.as<const char *>());
        if (len > f.maxLen || (!f.allowEmpty && len == 0)) {
            sendError(400, "invalid_field", "String field is empty or too long");
            return;
        }
    }
    if (!doc["sensorInverted"].isNull() && !doc["sensorInverted"].is<bool>()) {
        sendError(400, "invalid_field", "sensorInverted must be a boolean");
        return;
    }
    const char *dbUrl = doc["firebaseDbUrl"] | "";
    if (strlen(dbUrl) > 0 && strncmp(dbUrl, "https://", 8) != 0) {
        sendError(400, "invalid_field", "firebaseDbUrl must start with https://");
        return;
    }

    DeviceConfig &cfg = store_->config();
    const DeviceConfig before = cfg;  // restored if the save fails

    auto applyString = [&](const char *key, String &target) -> bool {
        if (doc[key].isNull()) {
            return false;
        }
        String val = doc[key].as<String>();
        if (target == val) {
            return false;
        }
        target = val;
        return true;
    };
    bool nameChanged = applyString("name", cfg.name);
    bool credsChanged = false;
    credsChanged |= applyString("firebaseApiKey", cfg.firebase.apiKey);
    credsChanged |= applyString("firebaseDbUrl", cfg.firebase.databaseUrl);
    credsChanged |= applyString("firebaseEmail", cfg.firebase.email);
    credsChanged |= applyString("firebasePassword", cfg.firebase.password);
    if (credsChanged && !cfg.firebase.email.isEmpty() && !cfg.firebase.password.isEmpty()) {
        // A login handed over by the app's enrollment flow: the admin already created and mapped it.
        // The setup secret that signed this request stops working now that the device is enrolled;
        // replace it too, so a copy kept from setup is useless even after a later reset.
        cfg.firebase.registered = true;
        cfg.firebase.adopted = true;
        cfg.localSecret = ConfigStore::newRandomKey();
    }
    if (!doc["sensorInverted"].isNull()) {
        cfg.sensorInverted = doc["sensorInverted"].as<bool>();
    }

    if (!store_->save()) {
        cfg = before;
        sendError(500, "save_failed", "Failed to persist configuration; nothing was changed");
        return;
    }

    // Apply runtime effects only once the new config is on flash.
    if (door_sensor_set_inverted(sensor_, cfg.sensorInverted)) {
        doorStateChanged_ = true;
    }
    if (nameChanged) {
        metaChanged_ = true;
    }
    if (credsChanged) {
        cloudCredentialsChanged_ = true;
    }

    JsonDocument resp;
    resp["status"] = "updated";
    resp["name"] = cfg.name;
    resp["sensorInverted"] = cfg.sensorInverted;
    String out;
    serializeJson(resp, out);
    sendJson(200, out);
}

void LocalApi::handleOtaUpdate() {
    String body = server_.arg("plain");
    if (!verifyHmac("POST", "/api/v1/ota/update", body, LAN_LEVEL_OTA_REBOOT)) {
        return;
    }

    otaRequested_ = true;
    JsonDocument resp;
    resp["status"] = "scheduled";
    String out;
    serializeJson(resp, out);
    sendJson(202, out);
}

void LocalApi::handleReboot() {
    String body = server_.arg("plain");
    if (!verifyHmac("POST", "/api/v1/reboot", body, LAN_LEVEL_OTA_REBOOT)) {
        return;
    }
    if (relay_controller_is_energized(relay_)) {
        sendError(503, "relay_busy", "Cannot reboot while relay pulse is active");
        return;
    }

    rebootRequested_ = true;
    rebootRequestedAtMs_ = millis();
    JsonDocument resp;
    resp["status"] = "rebooting";
    String out;
    serializeJson(resp, out);
    sendJson(202, out);
}

void LocalApi::handleNotFound() {
    if (clientOnSetupAp() && !server_.uri().startsWith(F("/api/"))) {
        // Captive portal redirect to the setup page for clients on the setup network.
        server_.sendHeader(F("Location"), String(F("http://")) + WiFi.softAPIP().toString() + F("/"), true);
        server_.send(302, F("text/plain"), F(""));
        return;
    }
    sendError(404, "not_found", "Endpoint not found");
}
