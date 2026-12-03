#include "uinput_touch_injector.h"

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <fcntl.h>
#include <linux/uinput.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <android/log.h>

#define LOG_TAG "UinputTouch"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace airgesture {

UinputTouchInjector::UinputTouchInjector() {
    lastUpdateTime_ = std::chrono::steady_clock::now();
}

UinputTouchInjector::~UinputTouchInjector() {
    destroy();
}

bool UinputTouchInjector::init() {
    if (fd_ >= 0) return true;

    fd_ = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd_ < 0) {
        LOGE("Failed to open /dev/uinput (errno=%d: %s)", errno, strerror(errno));
        return false;
    }

    ioctl(fd_, UI_SET_EVBIT, EV_KEY);
    ioctl(fd_, UI_SET_KEYBIT, BTN_TOUCH);
    ioctl(fd_, UI_SET_EVBIT, EV_ABS);
    ioctl(fd_, UI_SET_PROPBIT, INPUT_PROP_DIRECT);

    setupAbs(ABS_MT_SLOT, 0, kMaxSlots - 1);
    setupAbs(ABS_MT_TRACKING_ID, 0, 65535);
    setupAbs(ABS_MT_POSITION_X, 0, kAxisMax);
    setupAbs(ABS_MT_POSITION_Y, 0, kAxisMax);
    setupAbs(ABS_MT_TOUCH_MAJOR, 0, 255);

    struct uinput_setup usetup{};
    usetup.id.bustype = BUS_VIRTUAL;
    usetup.id.vendor = 0x18D1;
    usetup.id.product = 0xA16E;
    strncpy(usetup.name, "Virtual_AirGesture_Touch", UINPUT_MAX_NAME_SIZE - 1);

    if (ioctl(fd_, UI_DEV_SETUP, &usetup) < 0) {
        LOGE("UI_DEV_SETUP failed: %s", strerror(errno));
        close(fd_);
        fd_ = -1;
        return false;
    }

    if (ioctl(fd_, UI_DEV_CREATE) < 0) {
        LOGE("UI_DEV_CREATE failed: %s", strerror(errno));
        close(fd_);
        fd_ = -1;
        return false;
    }

    usleep(180 * 1000);
    running_.store(true);
    workerThread_ = std::thread(&UinputTouchInjector::workerLoop, this);
    LOGI("Virtual_AirGesture_Touch created successfully");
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
        LOGI("Virtual_AirGesture_Touch destroyed");
    }
}

void UinputTouchInjector::updateSingleTouch(bool down, float normX, float normY) {
    std::lock_guard<std::mutex> lock(mutex_);
    lastUpdateTime_ = std::chrono::steady_clock::now();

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
    lastUpdateTime_ = std::chrono::steady_clock::now();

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
    bool dirty = false;
    for (int i = kMaxSlots - 1; i >= 0; --i) {
        slots_[i].targetActive = false;
        if (slots_[i].active) {
            sendFingerUp(i);
            slots_[i].active = false;
            dirty = true;
        }
    }
    if (dirty) sync();
}

void UinputTouchInjector::workerLoop() {
    constexpr auto kTick = std::chrono::microseconds(8333);
    constexpr float kLerpAlpha = 0.42f;

    while (running_.load()) {
        auto frameStart = std::chrono::steady_clock::now();
        {
            std::lock_guard<std::mutex> lock(mutex_);
            auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                frameStart - lastUpdateTime_).count();

            if (elapsedMs > kWatchdogMs) {
                for (int i = 0; i < kMaxSlots; ++i) {
                    slots_[i].targetActive = false;
                }
            }

            bool dirty = false;
            for (int i = 0; i < kMaxSlots; ++i) {
                auto& s = slots_[i];
                if (s.targetActive && !s.active) {
                    s.currentX = s.targetX;
                    s.currentY = s.targetY;
                    sendFingerDown(i, toAxis(s.currentX), toAxis(s.currentY));
                    s.active = true;
                    sync();
                }
            }

            for (int i = 0; i < kMaxSlots; ++i) {
                auto& s = slots_[i];
                if (s.targetActive && s.active) {
                    float nx = s.currentX + (s.targetX - s.currentX) * kLerpAlpha;
                    float ny = s.currentY + (s.targetY - s.currentY) * kLerpAlpha;
                    if (std::fabs(nx - s.currentX) > 1e-5f || std::fabs(ny - s.currentY) > 1e-5f) {
                        s.currentX = nx;
                        s.currentY = ny;
                        sendFingerMove(i, toAxis(s.currentX), toAxis(s.currentY));
                        dirty = true;
                    }
                }
            }

            for (int i = kMaxSlots - 1; i >= 0; --i) {
                auto& s = slots_[i];
                if (!s.targetActive && s.active) {
                    sendFingerUp(i);
                    s.active = false;
                    sync();
                    dirty = false;
                }
            }

            if (dirty) {
                sync();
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

void UinputTouchInjector::emit(uint16_t type, uint16_t code, int32_t value) {
    struct input_event ie{};
    ie.type = type;
    ie.code = code;
    ie.value = value;
    write(fd_, &ie, sizeof(ie));
}

void UinputTouchInjector::sync() {
    emit(EV_SYN, SYN_REPORT, 0);
}

void UinputTouchInjector::sendFingerDown(int slot, int32_t x, int32_t y) {
    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, nextTrackingId_++);
    if (nextTrackingId_ > 65000) nextTrackingId_ = 1;
    emit(EV_ABS, ABS_MT_POSITION_X, x);
    emit(EV_ABS, ABS_MT_POSITION_Y, y);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 24);
    if (activeCount_ == 0) {
        emit(EV_KEY, BTN_TOUCH, 1);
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
    }
}

int32_t UinputTouchInjector::toAxis(float norm) {
    return static_cast<int32_t>(std::lround(std::clamp(norm, 0.0f, 1.0f) * kAxisMax));
}

} // namespace airgesture
