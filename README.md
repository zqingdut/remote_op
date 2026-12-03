# AirGesture Whiteboard (Android 悬浮窗隔空手势虚拟触控应用)

通过大屏电子白板摄像头捕捉远距离（2–5 米）手势，经由 **MediaPipe Hands + 1€ Filter 防抖 + 离合状态机** 处理后，直接通过 **Linux `/dev/uinput` (Multi-Touch Protocol B)** 向系统驱动层注入真实多点触控事件，实现跨应用的画布拖动（Pan）与双指缩放（Pinch-to-Zoom）。

## 核心架构

1. **悬浮窗启动 (`FloatingGestureService`)**：应用授权后自动退居后台，以可拖拽悬浮窗启动，内嵌摄像头预览、状态指示、暂停/恢复开关；同时开启全屏穿透 HUD（`FLAG_NOT_TOUCHABLE`）绘制远距视觉光标与缩放提示线。
2. **远距手势引擎 (`HandTracker` + `GestureStateMachine` + `OneEuroFilter`)**：
   - 使用掌宽归一化（手腕 `#0` 到中指根 `#9`）计算拇指-食指捏合比，消除 2–5 米不同站位距离带来的尺度变化。
   - 内置 **200ms 离合防误触（Clutching）**：正常挥手仅悬停不注入触摸；单手捏合保持 200ms 进入拖动，双手同时捏合进入双指缩放。
   - 采用 **1€ Filter** 兼顾静止防抖与高速跟手。
3. **驱动层虚拟多点触控注入 (`uinput_touch_injector.cpp`)**：
   - 声明 `INPUT_PROP_DIRECT` + `EV_ABS` (`ABS_MT_SLOT` / `ABS_MT_TRACKING_ID` / `ABS_MT_POSITION_X/Y`) + `BTN_TOUCH`。
   - 独立 **120Hz 线性插值线程** 将 30fps 视觉坐标平滑插值为 120Hz 驱动事件帧。
   - 内置 **150ms 超时看门狗（Watchdog）**，手部突然离开画面时自动释放所有 Slot，杜绝“幽灵按住”。

## 方式一：推送到 GitHub 自动云端编译 APK（推荐）

本项目已内置 `.github/workflows/build.yml`。解压后在项目根目录执行：
```bash
git remote add origin https://github.com/zqingdut/remote_op.git
git branch -M main
git push -u origin main
```
推送完成后，进入 GitHub 仓库的 **Actions** 标签页，等待 `Build Android APK` 运行完成（约 2–3 分钟），它会自动下载 `hand_landmarker.task` 并打包生成 **`AirGestureWhiteboard-debug-apk`**，直接下载解压即可安装到电子白板。

## 方式二：本地 Android Studio 构建

1. 下载 MediaPipe 手部模型 `hand_landmarker.task` 并放入 `app/src/main/assets/hand_landmarker.task`：
   `https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task`
2. 使用 Android Studio（JDK 17、Android SDK 34、NDK 26、CMake 3.22.1）打开并运行。

## `/dev/uinput` 驱动权限配置

- **调试 / Root 大屏**：启动 App 时会自动尝试通过 `su` 赋予 `/dev/uinput` 读写权限。
- **量产定制 ROM**：将 `system_rom/Virtual_AirGesture_Touch.idc` 预置到 `/system/usr/idc/`，并参考 `system_rom/airgesture_uinput.rc` 配置系统权限与 SELinux 规则。
