# CodeOrbit-CAM

An Android virtualization engine with in-host camera preview replacement experiments. This project is under active development and is not production-ready.

## Camera replacement scope

Camera replacement applies only to guest applications running inside this VirtualApp host. It does not replace the Android system camera globally.

### Implemented code paths

- Camera1 `setPreviewTexture(SurfaceTexture)` interception.
- Camera1 `setPreviewDisplay(SurfaceHolder)` interception.
- Physical Camera1 output is redirected to a private sink; the selected video is decoded to the guest app's original preview output.
- Camera1 `release()` tears down the associated decoder and sink resources.
- Camera settings include target package and selected local video.
- Runtime diagnostics report device/API/ABI information, Xposed runtime state, camera IDs, Camera2 hardware levels, and supported SurfaceTexture output sizes when camera permission allows inspection.

### Not implemented / not verified

- Camera2 output routing is **not implemented**. The diagnostics panel only enumerates Camera2 devices and stream capabilities; it does not intercept Camera2 sessions.
- Front-camera mirroring and rotation are **not applied to decoded frames** yet. The existing preference values are configuration only.
- Multiple preview-surface fan-out is **not implemented**.
- Android 16 and Realme 12 Pro (RMX3842) compatibility has not been confirmed on physical hardware.
- SurfaceHolder proxy behavior and all Camera1 routing still require real-device validation.

### Android runtime caveat

The camera hooks require the VirtualApp Exposed/Epic runtime. This project currently auto-disables that runtime on Android 14+ by default due to ART compatibility risk. Re-enabling it may cause instability and does not guarantee successful hooks on Android 16. Check the in-app Runtime Diagnostics panel before testing.

## Build

Requirements: JDK 17, Android SDK API 34, Android NDK 21.4.7075529.

```bash
git clone https://github.com/Mr-CodeOrbitDev/CodeOrbit-CAM.git
cd CodeOrbit-CAM
./gradlew assembleDebug
```

Artifacts are generated under `app/build/outputs/apk/debug/`.

## Device validation checklist

1. Confirm the host app has the required camera permission.
2. Confirm Runtime Diagnostics reports the expected model, API level, ABI, and enabled hook runtime.
3. Test a Camera1 texture-preview app.
4. Test a Camera1 SurfaceView/SurfaceHolder-preview app.
5. Verify normal camera behavior when replacement is disabled.
6. Verify stop/release and repeated open/close cycles do not leak or stall surfaces.
7. Capture `CodeOrbitCamera`, `CodeOrbitCameraDrain`, and `CodeOrbitVideoFeeder` logcat output for failures.

A successful CI build is not evidence of physical-camera compatibility.
