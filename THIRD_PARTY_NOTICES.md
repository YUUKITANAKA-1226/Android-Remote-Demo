# Third-Party Notices

Pocket Fit Remote bundles or interacts with the following third-party software.

---

## 1. Libraries Bundled in Windows Builds (`PocketFitRemote.exe` / `PocketFitRemote-x64.msi`)

Third-party libraries bundled into the Windows binaries are licensed under the MIT License or 3-Clause BSD License (Concentus / Opus).

### Concentus (`Concentus` 2.2.2)
- **Author**: Logan Stromberg, Xiph.Org Foundation, Skype Limited, and Opus Contributors
- **Project**: https://github.com/lostromb/concentus
- **License**: 3-Clause BSD License (Opus License)

```text
Copyright (c) by various holding parties, including (but not limited to):
Skype Limited, Xiph.Org Foundation, CSIRO, Microsoft Corporation,
Jean-Marc Valin, Gregory Maxwell, Mark Borgerding, Timothy B. Terriberry,
Logan Stromberg. All rights are reserved by their respective holders.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice, this
  list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright notice,
  this list of conditions and the following disclaimer in the documentation
  and/or other materials provided with the distribution.

* Neither the name of Internet Society, IETF or IETF Trust, nor the
  names of specific contributors, may be used to endorse or promote
  products derived from this software without specific prior written
  permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

### NAudio (`NAudio.Wasapi` 3.0.1 / `NAudio.Core` 3.0.1)
- **Author**: Mark Heath & Contributors
- **Project**: https://naudio.github.io/NAudio/
- **License**: MIT License

### ViGEm.NET (`Nefarius.ViGEm.Client` 1.21.256)
- **Author**: Benjamin Höglinger-Stelzer / Nefarius Software Solutions e.U.
- **Project**: https://github.com/ViGEm/ViGEm.NET
- **License**: MIT License

### VIIPER C# Client (`Viiper.Client` 0.9.0)
- **Author**: Peter Repukat
- **Project**: https://github.com/Alia5/VIIPER
- **License**: MIT License

### .NET Runtime (10.0)
- **Author**: .NET Foundation and Contributors (included when published as self-contained EXE/MSI)
- **Project**: https://github.com/dotnet/runtime
- **License**: MIT License

```text
MIT License

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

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

---

## 2. Android Client (`android-client`)

The Android client uses only standard Android SDK APIs and bundles no third-party runtime libraries.

---

## 3. External Tools Not Bundled in This Repository or MSI

The following tools are **not** included in this repository or the MSI installer. They are optionally downloaded or installed separately by the user and executed as independent processes or OS drivers under their own licenses:

- **FFmpeg** (gyan.dev Windows Essentials Build — GPL v3): https://www.gyan.dev/ffmpeg/builds/
- **VIIPER Server** (`viiper-windows-amd64.exe` — GPL v3): https://github.com/Alia5/VIIPER
- **usbip-win2** (GPL v3): https://github.com/vadimgrn/usbip-win2
- **Android SDK Platform-Tools (`adb`)** (Apache 2.0 / Android SDK License): https://developer.android.com/tools/releases/platform-tools
