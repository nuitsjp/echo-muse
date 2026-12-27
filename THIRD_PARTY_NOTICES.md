# Third-Party Notices

`echo-muse` is licensed under the [MIT License](LICENSE).
`echo-muse` links third-party open-source components via Gradle (including [`nuitsjp/muse-gadget-android`](https://github.com/nuitsjp/muse-gadget-android) AARs that bundle `arm64-v8a` and `armeabi-v7a` native binaries `libmuse_opus.so` and `libmuse_wakeword.so`) governed by the licenses below.

---

## 1. `nuitsjp/muse-gadget-android`

- **Repository**: <https://github.com/nuitsjp/muse-gadget-android> (`com.github.nuitsjp.muse-gadget-android:media-rtc`, `wakeword`, and transitive `core`)
- **Used for**: Muse Gadget BLE pairing, Noise XX / Device API / Link protocol, Realtime voice & RTC video call, `sound.play` playback, `libmuse_opus.so`, and `libmuse_wakeword.so` (`arm64-v8a` and `armeabi-v7a`)
- **License**: MIT License

---

## 2. Meta `muse-gadget-sdk`

- **Repository**: <https://github.com/meta/muse-gadget-sdk>
- **Used in** (via `com.github.nuitsjp.muse-gadget-android`):
  - `libmuse_wakeword.so` (`muse_wakeword` C/C++ runner, resampler, and embedded `hey_muse.pte` wake-word model)
  - Protocol interoperability implementation in `muse-gadget-android` (`core` and `media-rtc`)
- **License**: Apache License 2.0

```text
Copyright (c) Meta Platforms, Inc. and affiliates.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

---

## 3. Xiph.Org `libopus` (1.5.2)

- **Repository**: <https://opus-codec.org/> (`https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz`)
- **Used in**: `libmuse_opus.so` (bundled in `com.github.nuitsjp.muse-gadget-android:media-rtc`)
- **License**: BSD 3-Clause License

```text
Copyright 2001-2023 Xiph.Org, Skype Limited, Octasic,
                    Jean-Marc Valin, Timothy B. Terriberry,
                    CSIRO, Gregory Maxwell, Mark Borgerding,
                    Erik de Castro Lopo, Mozilla, Amazon

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:

- Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.

- Redistributions in binary form must reproduce the above copyright
notice, this list of conditions and the following disclaimer in the
documentation and/or other materials provided with the distribution.

- Neither the name of Internet Society, IETF or IETF Trust, nor the
names of specific contributors, may be used to endorse or promote
products derived from this software without specific prior written
permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
``AS IS'' AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER
OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL,
EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO,
PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR
PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING
NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

Opus is subject to the royalty-free patent licenses which are
specified at:

Xiph.Org Foundation:
https://datatracker.ietf.org/ipr/1524/

Microsoft Corporation:
https://datatracker.ietf.org/ipr/1914/

Broadcom Corporation:
https://datatracker.ietf.org/ipr/1526/
```

---

## 4. PyTorch `ExecuTorch`

- **Repository**: <https://github.com/pytorch/executorch> (via ESP Component Registry `pytorch/executorch`)
- **Used in**: `libmuse_wakeword.so` (bundled in `com.github.nuitsjp.muse-gadget-android:wakeword`, including FlatBuffers headers under Apache License 2.0)
- **License**: BSD 3-Clause License

```text
BSD License

For "ExecuTorch" software

Copyright (c) Meta Platforms, Inc. and affiliates.
Copyright 2023 Arm Limited and/or its affiliates.
Copyright (c) Qualcomm Innovation Center, Inc.
Copyright (c) 2023 Apple Inc.
Copyright (c) 2024 MediaTek Inc.
Copyright (c) 2023 NXP
Copyright (c) 2025 Samsung Electronics Co. LTD
Copyright (c) Intel Corporation

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

 * Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.

 * Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.

 * Neither the name Meta nor the names of its contributors may be used to
   endorse or promote products derived from this software without specific
   prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

---

## 5. Espressif `esp-nn` (1.5.0) & ESPHome `esp-micro-speech-features` (1.2.3)

- **Repositories**:
  - <https://github.com/espressif/esp-nn> (Copyright 2020-2024 Espressif Systems (Shanghai) CO LTD)
  - <https://github.com/esphome/esp-micro-speech-features> (Copyright The TensorFlow Authors / ESPHome)
- **Used in**: `libmuse_wakeword.so` (bundled in `com.github.nuitsjp.muse-gadget-android:wakeword`)
- **License**: Apache License 2.0 (<http://www.apache.org/licenses/LICENSE-2.0>)

---

## 6. Voice match: 3D-Speaker CAM++ and ONNX Runtime

- **Speaker model**: `speech_campplus_sv_zh_en_16k-common_advanced` from [3D-Speaker](https://github.com/modelscope/3D-Speaker), in the ONNX form published by [`sherpa-onnx`](https://github.com/k2-fsa/sherpa-onnx/releases/tag/speaker-recongition-models). Downloaded at build time and bundled in the APK as `assets/speaker.onnx` — Apache License 2.0
- **ONNX Runtime** (`com.microsoft.onnxruntime:onnxruntime-android`) — MIT License, Copyright (c) Microsoft Corporation

---

## 7. Runtime Maven Dependencies (Fetched via Gradle)

- **Kotlin Coroutines** (`org.jetbrains.kotlinx:kotlinx-coroutines-*`) — Apache License 2.0
- **Gson** (`com.google.code.gson:gson`, transitive via `muse-gadget-android:core`) — Apache License 2.0
- **OkHttp** (`com.squareup.okhttp3:okhttp`, transitive via `muse-gadget-android:core`) — Apache License 2.0
- **Bouncy Castle Provider** (`org.bouncycastle:bcprov-jdk18on`, transitive via `muse-gadget-android:core`) — MIT License
