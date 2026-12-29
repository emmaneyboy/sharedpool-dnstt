cmake_minimum_required(VERSION 3.22.1)
project(sharedpool_dnstt_native C)

# badvpn udpgw wire-format codec (diagnostics + test oracle) for Android.
# The production UDP data plane lives in go-core/udpgw; this library mirrors the
# badvpn framing byte-for-byte so the Settings self-test can detect drift
# between the Go implementation and the badvpn reference semantics.
add_library(badvpn-udpgw-jni SHARED udpgw_bridge.c)

target_compile_options(badvpn-udpgw-jni PRIVATE -O2 -Wall -Wextra -Werror=implicit-function-declaration)
target_link_libraries(badvpn-udpgw-jni log)
