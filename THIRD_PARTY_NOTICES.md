# Third-party notices

This project incorporates or links against the following third-party software. Their licenses apply to those components.

## libdnstt (dnstt) — CC0 1.0 Universal

- Source: https://www.bamsoftware.com/git/dnstt.git (client DNS/tunnel implementation: `dns`, `noise`, `turbotunnel`, `wire`).
- Vendored under `go-core/internal/dnstt/` with rewritten module import paths and local reliability patches (see file header comments; `LICENSE-CC0` retained).
- License: Creative Commons CC0 1.0 Universal (public domain dedication). See `go-core/internal/dnstt/LICENSE-CC0`.

## hev-socks5-tunnel 2.21.0 — MIT

- Source: https://github.com/heiher/hev-socks5-tunnel (pinned commit `74a76b9eca60f34b72f333f8664d353a0c9adf20`), including its bundled submodules (yaml, lwip, hev-task-system) built by `scripts/build-hev.sh` into `libhev-socks5-tunnel.so`.
- License: MIT. Copyright (c) 2022 hev.

```
Permission is hereby granted, free of charge, to any person obtaining a copy of
this software and associated documentation files (the "Software"), to deal in
the Software without restriction, including without limitation the rights to
use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
of the Software, and to permit persons to whom the Software is furnished to do
so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## badvpn (udpgw protocol) — BSD 3-Clause

- Source: https://github.com/ambrop72/badvpn (udpgw wire protocol reference: `udpgw/udpgw_proto.h`, `udpgw/udpgw.c`, `system/packetproto.h`).
- This project re-implements the udpgw client protocol in Go (`go-core/udpgw`) and in C for codec diagnostics (`app/src/main/cpp/udpgw_bridge.c`); no badvpn source files are vendored.
- License: BSD 3-Clause. Copyright (c) 2009, Ambroz Bizjak <ambrop7@gmail.com>.

```
Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:
    * Redistributions of source code must retain the above copyright
      notice, this list of conditions and the following disclaimer.
    * Redistributions in binary form must reproduce the above copyright
      notice, this list of conditions and the following disclaimer in the
      documentation and/or other materials provided with the distribution.
    * Neither the name of the author nor the
      names of its contributors may be used to endorse or promote products
      derived from this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY
DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

## Go libraries

Linked into the Go core (see `go-core/go.mod`), each under its own license:

- `github.com/flynn/noise` (BSD-2-Clause / public domain components) — Noise protocol framework.
- `github.com/xtaci/kcp-go/v5` (MIT) — KCP reliable UDP/stream transport.
- `github.com/xtaci/smux` (MIT) — stream multiplexing.
- `golang.org/x/crypto` (BSD-3-Clause) — SSH, Curve25519 and related primitives.
- `golang.org/x/net` (BSD-3-Clause).
- `golang.org/x/mobile` (BSD-3-Clause) — gomobile bind/build tooling only.

Transitive dependencies added by `go mod tidy` retain their respective licenses.

## Android libraries

Jetpack Compose, AndroidX Core/Activity/Lifecycle/Navigation and Kotlin coroutines are used under the Apache License 2.0 (see the generated dependency graph and AAR notices in the APK).
