#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <thread>

namespace airgesture {

struct SlotState {
    bool active = false;
    bool targetActive = false;
    float currentX = 0.5f;
    float currentY = 0.5f;
    float targetX = 0.5f;
    float targetY = 0.5f;
};

class UinputTouchInjector {
public:
    UinputTouchInjector();
    ~UinputTouchInjector();

    bool init();
    void destroy();

    void updateSingleTouch(bool down, float normX, float normY);
    void updateTwoFingerTouch(bool down, float x0, float y0, float x1, float y1);
    void releaseAll();

private:
    static constexpr int kMaxSlots = 2;
    static constexpr int kAxisMax = 32767;
    static constexpr int kWatchdogMs = 150;

    int fd_ = -1;
    std::atomic<bool> running_{false};
    std::thread workerThread_;
    std::mutex mutex_;

    SlotState slots_[kMaxSlots];
    int activeCount_ = 0;
    int32_t nextTrackingId_ = 1;
    std::chrono::steady_clock::time_point lastUpdateTime_;

    void workerLoop();
    void setupAbs(uint16_t code, int32_t minVal, int32_t maxVal);
    void emit(uint16_t type, uint16_t code, int32_t value);
    void sync();
    void sendFingerDown(int slot, int32_t x, int32_t y);
    void sendFingerMove(int slot, int32_t x, int32_t y);
    void sendFingerUp(int slot);
    static int32_t toAxis(float norm);
};

} // namespace airgesture
