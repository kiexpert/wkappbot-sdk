# Third-Party Notices

WKAppBot SDK (launcher source) depends on the following open-source packages:

## .NET Runtime

**Microsoft .NET 8**  
License: MIT  
https://github.com/dotnet/runtime

## NuGet packages (launcher)

| Package | Version | License |
|---------|---------|---------|
| Microsoft.DotNet.ILCompiler | 8.0.x | MIT |
| Microsoft.NET.ILLink.Tasks | 8.0.x | MIT |
| Microsoft.NET.Test.Sdk | 17.x | MIT |
| xunit | 2.x | Apache 2.0 |
| xunit.runner.visualstudio | 2.x | Apache 2.0 |

Run `dotnet list package --include-transitive` in `csharp/` for the full dependency list.

## Android app runtimes

The Android APK ships CPython (PSF) and Node.js (MIT) with their libraries. Full list and texts:
`android-appbot/runtimes/licenses/`.

## Android live dictation words (direct release APK, arm64)

- sherpa-onnx 2.0.4 (`libsherpa-onnx-c-api.so`), Apache-2.0, https://github.com/k2-fsa/sherpa-onnx
- ONNX Runtime (`libonnxruntime.so`, as shipped with sherpa-onnx), MIT, https://github.com/microsoft/onnxruntime
- Model, downloaded on the phone and digest-checked: `k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16`
  (model card: Apache-2.0; converted from an icefall model trained on KsponSpeech)

## Core binary

`wkappbot-core.exe` is closed-source and distributed as a pre-built binary.
It includes additional third-party components not listed here.

---

All trademarks are the property of their respective owners.
