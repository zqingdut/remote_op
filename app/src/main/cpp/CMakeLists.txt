cmake_minimum_required(VERSION 3.22.1)
project("uinput_touch")

add_library(uinput_touch SHARED
    uinput_touch_injector.cpp
    uinput_touch_jni.cpp
)

find_library(log-lib log)

target_link_libraries(uinput_touch
    ${log-lib}
)
