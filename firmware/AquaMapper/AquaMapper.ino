#include <Arduino.h>
#include <DallasTemperature.h>
#include <OneWire.h>
#include <WebServer.h>
#include <WiFi.h>
#include <driver/gpio.h>
#include <esp_random.h>
#include <math.h>
#include "config.h"
#include "MotionLease.h"

#if __has_include("secrets.h")
#include "secrets.h"
#else
#include "secrets.example.h"
#endif

namespace {
WebServer server(80);
OneWire oneWire(TEMP_PIN);
DallasTemperature thermometer(&oneWire);
MotionLease lease;
portMUX_TYPE motorLock = portMUX_INITIALIZER_UNLOCKED;
constexpr gpio_num_t STANDBY = static_cast<gpio_num_t>(STBY);
constexpr char AUTH_HEADER[] = "X-Aqua-Key";
char bootId[17] = {};
bool driveEnabled = false;
bool networkReady = false;
uint32_t sequence = 0;
uint32_t lastReadAt = 0;
float phMv = NAN, turbidityMv = NAN, waterTemp = NAN;
}

void watchdog(void *) {
    while (true) {
        portENTER_CRITICAL(&motorLock);
        lease.expire(millis());
        if (!lease.moving()) {
            gpio_set_level(STANDBY, 0);
        }
        portEXIT_CRITICAL(&motorLock);
        vTaskDelay(pdMS_TO_TICKS(10));
    }
}

bool isHex(char value) {
    return (value >= '0' && value <= '9') ||
           (value >= 'a' && value <= 'f') ||
           (value >= 'A' && value <= 'F');
}

bool isMotionId(const String &value) {
    if (value.length() != 36) {
        return false;
    }
    for (size_t i = 0; i < 36; ++i) {
        if ((i == 8 || i == 13 || i == 18 || i == 23) ? value[i] != '-' : !isHex(value[i])) {
            return false;
        }
    }
    return true;
}

bool parseUint32(const String &value, uint32_t &out) {
    if (value.isEmpty() || value.length() > 10) {
        return false;
    }
    uint64_t parsed = 0;
    for (size_t i = 0; i < value.length(); ++i) {
        if (value[i] < '0' || value[i] > '9') {
            return false;
        }
        parsed = parsed * 10 + (value[i] - '0');
    }
    if (parsed > UINT32_MAX) {
        return false;
    }
    out = static_cast<uint32_t>(parsed);
    return true;
}

bool credentialsConfigured() {
    if (strlen(AQUA_AP_PASSWORD) < 16 || strlen(AQUA_AP_PASSWORD) > 63 ||
        strlen(AQUA_DEVICE_KEY) != 64) {
        return false;
    }
    for (size_t i = 0; i < 64; ++i) {
        if (!isHex(AQUA_DEVICE_KEY[i])) {
            return false;
        }
    }
    return true;
}

bool authorize() {
    String supplied = server.header(AUTH_HEADER);
    unsigned difference = supplied.length() ^ 64;
    for (size_t i = 0; i < 64; ++i) {
        difference |= static_cast<unsigned char>(supplied.charAt(i) ^ AQUA_DEVICE_KEY[i]);
    }
    server.sendHeader("Cache-Control", "no-store");
    if (difference != 0) {
        server.send(403, "text/plain", "Forbidden");
        return false;
    }
    return true;
}

float averageVoltage(int pin) {
    uint32_t total = 0;
    for (int i = 0; i < 16; ++i) {
        total += analogReadMilliVolts(pin);
    }
    return static_cast<float>(total) / 16.0f;
}

float phValue() {
    if (PH7_MV < 0 || PH4_MV < 0 || fabsf(PH4_MV - PH7_MV) < 20 || !isfinite(phMv)) {
        return NAN;
    }
    float value = 7.0f - 3.0f * (phMv - PH7_MV) / (PH4_MV - PH7_MV);
    return value >= 0 && value <= 14 ? value : NAN;
}

float turbidityValue() {
    if (CLEAR_MV < 0 || CLOUDY_MV < 0 || fabsf(CLOUDY_MV - CLEAR_MV) < 20 || !isfinite(turbidityMv)) {
        return NAN;
    }
    return 100.0f * (turbidityMv - CLEAR_MV) / (CLOUDY_MV - CLEAR_MV);
}

void updateReadings() {
    uint32_t now = millis();
    if (now - lastReadAt < 1000) {
        return;
    }
    lastReadAt = now;
    phMv = READ_PH_ADC ? averageVoltage(PH_PIN) : NAN;
    turbidityMv = READ_TURBIDITY_ADC ? averageVoltage(TURBIDITY_PIN) : NAN;
    if (READ_TEMPERATURE) {
        float value = thermometer.getTempCByIndex(0);
        waterTemp = value >= -55 && value <= 125 ? value : NAN;
        thermometer.requestTemperatures();
    }
    if (++sequence == 0) {
        ++sequence;
    }
}

String number(float value) {
    return isfinite(value) ? String(value, 3) : String("null");
}

void sendState() {
    if (!authorize()) {
        return;
    }
    portENTER_CRITICAL(&motorLock);
    const bool moving = lease.moving();
    portEXIT_CRITICAL(&motorLock);
    String json;
    json.reserve(320);
    json = "{\"version\":1,\"boot\":\"";
    json += bootId;
    json += "\",\"sequence\":" + String(sequence) + ",\"uptime\":" + String(millis());
    json += moving ? ",\"moving\":true" : ",\"moving\":false";
    json += driveEnabled ? ",\"driveEnabled\":true" : ",\"driveEnabled\":false";
    json += ",\"ph\":" + number(phValue()) + ",\"turbidity\":" + number(turbidityValue());
    json += ",\"temperature\":" + number(waterTemp) + ",\"phMv\":" + number(phMv);
    json += ",\"turbidityMv\":" + number(turbidityMv) + "}";
    server.send(200, "application/json", json);
}

bool setMotor(int pwm, int input1, int input2, int duty, bool inverted) {
    int output = inverted ? -duty : duty;
    digitalWrite(input1, output > 0);
    digitalWrite(input2, output < 0);
    return ledcWrite(pwm, abs(output));
}

void startMotor() {
    if (!authorize()) {
        return;
    }
    const String id = server.arg("id");
    const String direction = server.arg("direction");
    uint32_t power, issued;
    if (!isMotionId(id) || !parseUint32(server.arg("power"), power) || power == 0 || power > 100 ||
        !parseUint32(server.arg("issued"), issued) || server.arg("boot") != bootId) {
        server.send(400, "text/plain", "Invalid command");
        return;
    }
    const int duty = max(1, static_cast<int>(power * MAX_PWM / 100));
    int left = duty, right = duty;
    if (direction == "REVERSE") {
        left = right = -duty;
    } else if (direction == "LEFT") {
        left = -duty;
    } else if (direction == "RIGHT") {
        right = -duty;
    } else if (direction != "FORWARD") {
        server.send(400, "text/plain", "Invalid direction");
        return;
    }

    portENTER_CRITICAL(&motorLock);
    const bool accepted = driveEnabled && lease.start(id.c_str(), millis(), issued);
    if (accepted || !lease.moving()) {
        gpio_set_level(STANDBY, 0);
    }
    portEXIT_CRITICAL(&motorLock);
    if (!accepted) {
        server.send(409, "text/plain", "Start rejected");
        return;
    }

    const bool leftSet = setMotor(PWMA, AIN1, AIN2, left, INVERT_LEFT);
    const bool rightSet = setMotor(PWMB, BIN1, BIN2, right, INVERT_RIGHT);
    portENTER_CRITICAL(&motorLock);
    lease.expire(millis());
    const bool enabled = leftSet && rightSet && lease.moving();
    if (enabled) {
        gpio_set_level(STANDBY, 1);
    } else {
        lease.stop(id.c_str(), millis());
        gpio_set_level(STANDBY, 0);
    }
    portEXIT_CRITICAL(&motorLock);
    server.send(enabled ? 204 : 409, "text/plain", "");
}

void renewMotor() {
    if (!authorize()) {
        return;
    }
    const String id = server.arg("id");
    if (!isMotionId(id) || server.arg("boot") != bootId) {
        server.send(400, "text/plain", "Invalid command");
        return;
    }
    portENTER_CRITICAL(&motorLock);
    const bool renewed = driveEnabled && lease.renew(id.c_str(), millis());
    if (!lease.moving()) {
        gpio_set_level(STANDBY, 0);
    }
    portEXIT_CRITICAL(&motorLock);
    server.send(renewed ? 204 : 409, "text/plain", "");
}

void stopMotor() {
    if (!authorize()) {
        return;
    }
    const String id = server.arg("id");
    if (id != "*" && !isMotionId(id)) {
        server.send(400, "text/plain", "Invalid command");
        return;
    }
    portENTER_CRITICAL(&motorLock);
    lease.stop(id == "*" ? nullptr : id.c_str(), millis());
    if (!lease.moving()) {
        gpio_set_level(STANDBY, 0);
    }
    portEXIT_CRITICAL(&motorLock);
    server.send(204, "text/plain", "");
}

void setup() {
    Serial.begin(115200);
    pinMode(STBY, OUTPUT);
    gpio_set_level(STANDBY, 0);
    const int directionPins[] = {AIN1, AIN2, BIN1, BIN2};
    for (int pin : directionPins) {
        pinMode(pin, OUTPUT);
        digitalWrite(pin, LOW);
    }
    const bool leftAttached = ledcAttach(PWMA, 10000, 8);
    const bool rightAttached = ledcAttach(PWMB, 10000, 8);
    const bool watchdogStarted = xTaskCreate(watchdog, "motor-watchdog", 2048, nullptr, 3, nullptr) == pdPASS;
    driveEnabled = ENABLE_MOTORS && leftAttached && rightAttached && watchdogStarted;

    analogReadResolution(12);
    analogSetPinAttenuation(PH_PIN, ADC_11db);
    analogSetPinAttenuation(TURBIDITY_PIN, ADC_11db);
    if (READ_TEMPERATURE) {
        thermometer.begin();
        thermometer.setResolution(10);
        thermometer.setWaitForConversion(false);
        thermometer.requestTemperatures();
    }
    if (!credentialsConfigured()) {
        Serial.println("Wi-Fi disabled. Configure secrets.h before uploading.");
        return;
    }

    WiFi.mode(WIFI_AP);
    const IPAddress address(192, 168, 4, 1);
    if (!WiFi.softAPConfig(address, address, IPAddress(255, 255, 255, 0)) ||
        !WiFi.softAP(AP_NAME, AQUA_AP_PASSWORD, 1, false, 1)) {
        Serial.println("Could not start the private AquaMapper access point.");
        return;
    }
    const uint32_t bootHigh = esp_random();
    const uint32_t bootLow = esp_random();
    snprintf(bootId, sizeof(bootId), "%08lx%08lx",
             static_cast<unsigned long>(bootHigh), static_cast<unsigned long>(bootLow));
    const char *headers[] = {AUTH_HEADER};
    server.collectHeaders(headers, 1);
    server.on("/v1/state", HTTP_GET, sendState);
    server.on("/v1/start", HTTP_POST, startMotor);
    server.on("/v1/heartbeat", HTTP_POST, renewMotor);
    server.on("/v1/stop", HTTP_POST, stopMotor);
    server.begin();
    networkReady = true;
    Serial.printf("AquaMapper AP: %s at %s. Motor output: %s.\n",
                  AP_NAME, WiFi.softAPIP().toString().c_str(), driveEnabled ? "enabled" : "locked");
}

void loop() {
    updateReadings();
    if (networkReady) {
        server.handleClient();
    }
    delay(2);
}
