# vc332：用户态 lwIP NCM 数据面（与现有 opus .so 同 ABI / 同最低 API）。
# APP_PLATFORM 必须与 minSdk 16 对齐；NDK r23b 仍支持 android-16（r25 起最低 19）。
APP_ABI := armeabi-v7a arm64-v8a
APP_PLATFORM := android-16
APP_STL := none
APP_OPTIM := release
