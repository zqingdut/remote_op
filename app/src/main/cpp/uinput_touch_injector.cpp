#include "uinput_touch_injector.h"

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <fcntl.h>
#include <linux/uinput.h>
#include <sys/ioctl.h>
#include <sys/time.h>
#include <unistd.h>
#include <android/log.h>

#define LOG_TAG "UinputTouch"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace airgesture {

UinputTouchInjector::UinputTouchInjector() {
    auto now = std::chrono::steady_clock::now();
    lastUpdateTime_ = now;
    lastMoveLogTime_ = now;
}

UinputTouchInjector::~UinputTouchInjector() {
    destroy();
}

bool UinputTouchInjector::init() {
    if (fd_ >= 0) return true;

    fd_ = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd_ < 0) {
        lastErrno_.store(errno);
        LOGE("[INIT] open(/dev/uinput) FAILED: errno=%d (%s)", errno, strerror(errno));
        return false;
    }

    ioctl(fd_, UI_SET_EVBIT, EV_KEY);
    ioctl(fd_, UI_SET_KEYBIT, BTN_TOUCH);
    ioctl(fd_, UI_SET_KEYBIT, BTN_TOOL_FINGER);
    ioctl(fd_, UI_SET_EVBIT, EV_ABS);
    ioctl(fd_, UI_SET_PROPBIT, INPUT_PROP_DIRECT);

    setupAbs(ABS_MT_SLOT, 0, kMaxSlots - 1);
    setupAbs(ABS_MT_TRACKING_ID, 0, 65535);
    setupAbs(ABS_MT_POSITION_X, 0, kAxisMax);
    setupAbs(ABS_MT_POSITION_Y, 0, kAxisMax);
    setupAbs(ABS_MT_TOUCH_MAJOR, 0, 255);
    setupAbs(ABS_MT_PRESSURE, 0, 255);

    struct uinput_setup usetup{};
    usetup.id.bustype = BUS_VIRTUAL;
    usetup.id.vendor = 0x18D1;
    usetup.id.product = 0xA16E;
    strncpy(usetup.name, "Virtual_AirGesture_Touch", UINPUT_MAX_NAME_SIZE - 1);

    if (ioctl(fd_, UI_DEV_SETUP, &usetup) < 0) {
        lastErrno_.store(errno);
        LOGE("[INIT] UI_DEV_SETUP failed: errno=%d (%s)", errno, strerror(errno));
        close(fd_);
        fd_ = -1;
        return false;
    }

    if (ioctl(fd_, UI_DEV_CREATE) < 0) {
        lastErrno_.store(errno);
        LOGE("[INIT] UI_DEV_CREATE failed: errno=%d (%s)", errno, strerror(errno));
        close(fd_);
        fd_ = -1;
        return false;
    }

    lastErrno_.store(0);
    usleep(180 * 1000);
    running_.store(true);
    workerThread_ = std::thread(&UinputTouchInjector::workerLoop, this);
    LOGI("[INIT] Virtual_AirGesture_Touch created successfully (fd=%d)", fd_);
    return true;
}

void UinputTouchInjector::destroy() {
    running_.store(false);
    if (workerThread_.joinable()) {
        workerThread_.join();
    }
    if (fd_ >= 0) {
        releaseAll();
        ioctl(fd_, UI_DEV_DESTROY);
        close(fd_);
        fd_ = -1;
        LOGI("[DESTROY] Virtual_AirGesture_Touch destroyed (txFrames=%lld)",
             static_cast<long long>(txFrameCount_.load()));
    }
}

void UinputTouchInjector::triggerSwipe(float startX, float startY, float endX, float endY, int durationMs) {
    std::lock_guard<std::mutex> lock(mutex_);
    swipe_.active = true;
    swipe_.startedDown = false;
    swipe_.startX = std::clamp(startX, 0.02f, 0.98f);
    swipe_.startY = std::clamp(startY, 0.02f, 0.98f);
    swipe_.endX = std::clamp(endX, 0.02f, 0.98f);
    swipe_.endY = std::clamp(endY, 0.02f, 0.98f);
    swipe_.durationMs = std::clamp(durationMs, 60, 500);
    swipe_.startTime = std::chrono::steady_clock::now();
    LOGI("[TOUCH_SEQ] SWIPE_QUEUED (%.2f,%.2f) -> (%.2f,%.2f) in %dms",
         swipe_.startX, swipe_.startY, swipe_.endX, swipe_.endY, swipe_.durationMs);
}

void UinputTouchInjector::updateSingleTouch(bool down, float normX, float normY) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (swipe_.active) return;
    lastUpdateTime_ = std::chrono::steady_clock::now();

    if (slots_[1].active && down) {
        for (int i = kMaxSlots - 1; i >= 0; --i) {
            if (slots_[i].active) {
                sendFingerUp(i);
                slots_[i].active = false;
                slots_[i].targetActive = false;
                sync();
                usleep(16 * 1000);
            }
        }
    }

    slots_[0].targetActive = down;
    slots_[0].targetX = std::clamp(normX, 0.0f, 1.0f);
    slots_[0].targetY = std::clamp(normY, 0.0f, 1.0f);
    if (!slots_[0].active && down) {
        slots_[0].currentX = slots_[0].targetX;
        slots_[0].currentY = slots_[0].targetY;
    }
    slots_[1].targetActive = false;
}

void UinputTouchInjector::updateTwoFingerTouch(bool down, float x0, float y0, float x1, float y1) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (swipe_.active) return;
    lastUpdateTime_ = std::chrono::steady_clock::now();

    if (slots_[0].active && !slots_[1].active && down) {
        sendFingerUp(0);
        slots_[0].active = false;
        slots_[0].targetActive = false;
        sync();
        usleep(16 * 1000);
    }

    float coords[2][2] = {
        {std::clamp(x0, 0.0f, 1.0f), std::clamp(y0, 0.0f, 1.0f)},
        {std::clamp(x1, 0.0f, 1.0f), std::clamp(y1, 0.0f, 1.0f)}
    };

    for (int i = 0; i < 2; ++i) {
        slots_[i].targetActive = down;
        slots_[i].targetX = coords[i][0];
        slots_[i].targetY = coords[i][1];
        if (!slots_[i].active && down) {
            slots_[i].currentX = coords[i][0];
            slots_[i].currentY = coords[i][1];
        }
    }
}

void UinputTouchInjector::releaseAll() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (swipe_.active) return;
    for (int i = kMaxSlots - 1; i >= 0; --i) {
        slots_[i].targetActive = false;
        if (slots_[i].active) {
            sendFingerUp(i);
            slots_[i].active = false;
            sync();
            if (i > 0) usleep(16 * 1000);
        }
    }
}

void UinputTouchInjector::workerLoop() {
    constexpr auto kTick = std::chrono::microseconds(8333); // 120Hz
    constexpr float kLerpAlpha = 0.42f;

    while (running_.load()) {
        auto frameStart = std::chrono::steady_clock::now();
        {
            std::lock_guard<std::mutex> lock(mutex_);

            // Priority 1: execute smooth 120Hz fling swipe animation if queued
            if (swipe_.active) {
                if (!swipe_.startedDown) {
                    // Clean up any active slots first
                    for (int i = kMaxSlots - 1; i >= 0; --i) {
                        if (slots_[i].active) {
                            sendFingerUp(i);
                            slots_[i].active = false;
                            slots_[i].targetActive = false;
                            sync();
                        }
                    }
                    sendFingerDown(0, toAxis(swipe_.startX), toAxis(swipe_.startY));
                    sync();
                    swipe_.startedDown = true;
                    swipe_.startTime = frameStart;
                    LOGI("[TOUCH_SEQ] SWIPE_DOWN (%.2f,%.2f)", swipe_.startX, swipe_.startY);
                } else {
                    float elapsed = std::chrono::duration<float, std::milli>(
                        frameStart - swipe_.startTime).count();
                    float t = std::clamp(elapsed / static_cast<float>(swipe_.durationMs), 0.0f, 1.0f);
                    float cx = swipe_.startX + (swipe_.endX - swipe_.startX) * t;
                    float cy = swipe_.startY + (swipe_.endY - swipe_.startY) * t;
                    sendFingerMove(0, toAxis(cx), toAxis(cy));
                    sync();

                    if (t >= 1.0f) {
                        sendFingerUp(0);
                        sync();
                        swipe_.active = false;
                        swipe_.startedDown = false;
                        LOGI("[TOUCH_SEQ] SWIPE_UP (%.2f,%.2f) tx=%lld",
                             swipe_.endX, swipe_.endY, static_cast<long long>(txFrameCount_.load()));
                    }
                }
            } else {
                auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                    frameStart - lastUpdateTime_).count();

                if (elapsedMs > kWatchdogMs) {
                    bool hadActive = false;
                    for (int i = 0; i < kMaxSlots; ++i) {
                        if (slots_[i].active || slots_[i].targetActive) {
                            hadActive = true;
                            slots_[i].targetActive = false;
                        }
                    }
                    if (hadActive) {
                        LOGW("[WATCHDOG] No hand update for %lldms -> forcing UP",
                             static_cast<long long>(elapsedMs));
                    }
                }

                bool didDown = false;
                for (int i = 0; i < kMaxSlots; ++i) {
                    auto& s = slots_[i];
                    if (s.targetActive && !s.active) {
                        if (didDown) usleep(16 * 1000);
                        s.currentX = s.targetX;
                        s.currentY = s.targetY;
                        int32_t ax = toAxis(s.currentX);
                        int32_t ay = toAxis(s.currentY);
                        sendFingerDown(i, ax, ay);
                        s.active = true;
                        sync();
                        didDown = true;
                        LOGI("[TOUCH_SEQ] %s (slot=%d, norm=(%.3f,%.3f))",
                             (i == 0 ? "ACTION_DOWN" : "ACTION_POINTER_DOWN"),
                             i, s.currentX, s.currentY);
                    }
                }

                bool dirtyMove = false;
                for (int i = 0; i < kMaxSlots; ++i) {
                    auto& s = slots_[i];
                    if (s.targetActive && s.active) {
                        float nx = s.currentX + (s.targetX - s.currentX) * kLerpAlpha;
                        float ny = s.currentY + (s.targetY - s.currentY) * kLerpAlpha;
                        if (std::fabs(nx - s.currentX) > 1e-5f || std::fabs(ny - s.currentY) > 1e-5f) {
                            s.currentX = nx;
                            s.currentY = ny;
                            sendFingerMove(i, toAxis(s.currentX), toAxis(s.currentY));
                            dirtyMove = true;
                        }
                    }
                }
                if (dirtyMove) {
                    sync();
                    auto moveLogElapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                        frameStart - lastMoveLogTime_).count();
                    if (moveLogElapsed >= 120) {
                        lastMoveLogTime_ = frameStart;
                        if (activeCount_ >= 2) {
                            LOGI("[TOUCH_SEQ] ACTION_MOVE (2-finger) s0=(%.3f,%.3f) s1=(%.3f,%.3f) tx=%lld",
                                 slots_[0].currentX, slots_[0].currentY,
                                 slots_[1].currentX, slots_[1].currentY,
                                 static_cast<long long>(txFrameCount_.load()));
                        } else {
                            LOGI("[TOUCH_SEQ] ACTION_MOVE (1-finger) s0=(%.3f,%.3f) tx=%lld",
                                 slots_[0].currentX, slots_[0].currentY,
                                 static_cast<long long>(txFrameCount_.load()));
                        }
                    }
                }

                bool didUp = false;
                for (int i = kMaxSlots - 1; i >= 0; --i) {
                    auto& s = slots_[i];
                    if (!s.targetActive && s.active) {
                        if (didUp) usleep(16 * 1000);
                        sendFingerUp(i);
                        s.active = false;
                        sync();
                        didUp = true;
                        LOGI("[TOUCH_SEQ] %s (slot=%d, remaining=%d)",
                             (activeCount_ == 0 ? "ACTION_UP" : "ACTION_POINTER_UP"),
                             i, activeCount_);
                    }
                }
            }
        }

        std::this_thread::sleep_until(frameStart + kTick);
    }
}

void UinputTouchInjector::setupAbs(uint16_t code, int32_t minVal, int32_t maxVal) {
    ioctl(fd_, UI_SET_ABSBIT, code);
    struct uinput_abs_setup absSetup{};
    absSetup.code = code;
    absSetup.absinfo.minimum = minVal;
    absSetup.absinfo.maximum = maxVal;
    ioctl(fd_, UI_ABS_SETUP, &absSetup);
}

bool UinputTouchInjector::emit(uint16_t type, uint16_t code, int32_t value) {
    struct input_event ie{};
    gettimeofday(&ie.time, nullptr);
    ie.type = type;
    ie.code = code;
    ie.value = value;
    ssize_t written = write(fd_, &ie, sizeof(ie));
    if (written != sizeof(ie)) {
        lastErrno_.store(errno);
        LOGE("[EMIT] write(/dev/uinput) failed: type=%u code=%u errno=%d (%s)",
             type, code, errno, strerror(errno));
        return false;
    }
    return true;
}

void UinputTouchInjector::sync() {
    if (emit(EV_SYN, SYN_REPORT, 0)) {
        txFrameCount_.fetch_add(1);
    }
}

void UinputTouchInjector::sendFingerDown(int slot, int32_t x, int32_t y) {
    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, nextTrackingId_++);
    if (nextTrackingId_ > 65000) nextTrackingId_ = 1;
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 3);
    emit(EV_ABS, ABS_MT_PRESSURE, 40);
    if (activeCount_ == 0) {
        emit(EV_KEY, BTN_TOUCH, 1);
        emit(EV_KEY, BTN_TOOL_FINGER, 1);
    }
    activeCount_++;
}

void UinputTouchInjector::sendFingerMove(int slot, int32_t x, int32_t y) {
    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
}

void UinputTouchInjector::sendFingerUp(int slot) {
    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, -1);
    if (activeCount_ > 0) activeCount_--;
    if (activeCount_ == 0) {
        emit(EV_KEY, BTN_TOUCH, 0);
        emit(EV_KEY, BTN_TOOL_FINGER, 0);
    }
}

int32_t UinputTouchInjector::toAxis(float norm) {
    return static_cast<int32_t>(std::lround(std::clamp(norm, 0.0f, 1.0f) * kAxisMax));
}

} // namespace airgesture
