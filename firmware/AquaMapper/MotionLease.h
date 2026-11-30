#pragma once

#include <cstdint>
#include <cstring>

// The caller serializes access and holds STBY low whenever the lease is empty.
class MotionLease {
public:
    static constexpr uint32_t TIMEOUT_MS = 650;
    static constexpr uint32_t MAX_START_AGE_MS = 500;

    bool moving() const { return id[0] != '\0'; }

    bool start(const char *request, uint32_t now, uint32_t issued) {
        expire(now);
        if (moving() || std::strcmp(request, closed) == 0 || now - issued > MAX_START_AGE_MS) {
            return false;
        }
        // A stop also invalidates outstanding start requests, even when the boat was already idle.
        if (stopped && now - stopTime <= MAX_START_AGE_MS && now - issued >= now - stopTime) {
            return false;
        }
        std::strcpy(id, request);
        lastCommand = now;
        return true;
    }

    bool renew(const char *request, uint32_t now) {
        expire(now);
        if (!moving() || std::strcmp(id, request) != 0) {
            return false;
        }
        lastCommand = now;
        return true;
    }

    void stop(const char *request, uint32_t now) {
        if (request == nullptr || !moving() || std::strcmp(id, request) == 0) {
            if (moving()) {
                std::strcpy(closed, id);
                id[0] = '\0';
            } else if (request != nullptr) {
                std::strcpy(closed, request);
            }
            stopTime = now;
            stopped = true;
        }
    }

    void expire(uint32_t now) {
        if (moving() && now - lastCommand >= TIMEOUT_MS) {
            stop(nullptr, now);
        }
        if (stopped && now - stopTime > MAX_START_AGE_MS) {
            stopped = false;
        }
    }

private:
    char id[37] = {};
    char closed[37] = {};
    uint32_t lastCommand = 0;
    uint32_t stopTime = 0;
    bool stopped = false;
};
