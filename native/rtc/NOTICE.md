# 出处与许可

`native/rtc/` 下的 C/C++ 源码来自 [wheelplay](https://github.com/fython/wheelplay)，
该项目以 **GNU GPLv3** 发布；本项目同样以 GPLv3 发布，许可兼容。

改动只有一处：JNI 函数名里的包名从 `com_shilapi_xcertplay_web` 改成
`com_taksss_carlinkmonitor`（对应本项目的 `RtcNative` 类）。

依赖在构建时拉取，不随仓库分发：

- [libdatachannel](https://github.com/paullouisageneau/libdatachannel)（MPL 2.0）
- [MbedTLS](https://github.com/Mbed-TLS/mbedtls)（Apache 2.0）
- libSRTP（BSD-3-Clause，随 libdatachannel 分发）

用法见仓库根目录的 `build-rtc.sh`。
