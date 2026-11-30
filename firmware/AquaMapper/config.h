#pragma once

// Classic ESP32 DevKit (ESP32-WROOM-32), with TB6612FNG.
constexpr char AP_NAME[] = "AquaMapper";
constexpr bool ENABLE_MOTORS = false;
constexpr bool READ_PH_ADC = false;
constexpr bool READ_TURBIDITY_ADC = false;
constexpr bool READ_TEMPERATURE = false;
constexpr bool INVERT_LEFT = false;
constexpr bool INVERT_RIGHT = false;
constexpr int MAX_PWM = 180; // 8-bit PWM ceiling for this firmware

// Enter reference readings in millivolts measured at the ESP32's ADC pins.
constexpr float PH7_MV = -1;
constexpr float PH4_MV = -1;
constexpr float CLEAR_MV = -1;
constexpr float CLOUDY_MV = -1;

constexpr int PH_PIN = 34, TURBIDITY_PIN = 35, TEMP_PIN = 23;
constexpr int PWMA = 25, AIN1 = 26, AIN2 = 27;
constexpr int PWMB = 14, BIN1 = 32, BIN2 = 33, STBY = 13;
