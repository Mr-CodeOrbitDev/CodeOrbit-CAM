package io.virtualapp.hook;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import java.util.Map;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import com.lody.virtual.client.core.VirtualCore;
import io.virtualapp.camera.CameraReplaceConfig;
import io.virtualapp.camera.CameraPreviewRenderer;
import io.virtualapp.camera.SurfaceTextureDrain;
import io.virtualapp.camera.VideoFrameFeeder;

/**
 * Camera1 preview replacement hooks for apps running inside this VirtualApp process.
 * Camera2 output routing and decoded-frame transforms are not implemented yet.
 */
public final class CameraHookManager {
    private static final String TAG = "CodeOrbitCamera";
    private static final Object HOOK_LOCK = new Object();
    private static final ConcurrentHashMap<Camera, CameraSession> CAMERA_SESSIONS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Camera, Boolean> CAMERA_FRONT_FACING =
            new ConcurrentHashMap<>();

    private static volatile CameraHookManager instance;
    private static volatile boolean camera1HookInstalled;

    private final String processPackage;
    private final boolean enabledForProcess;
    private final String videoPath;
    private final boolean mirrorFront;
    private final int rotationDegrees;
    private volatile String hookStatus = "not_started";

    private CameraHookManager(Context context, String currentPackage) {
        processPackage = currentPackage == null ? "" : currentPackage;
        boolean configuredEnabled = CameraReplaceConfig.isEnabled(context);
        String targetPackage = CameraReplaceConfig.getTargetPackage(context);
        String configuredVideo = CameraReplaceConfig.getVideoPath(context);
        boolean packageMatches = TextUtils.isEmpty(targetPackage)
                || targetPackage.equals(processPackage);
        boolean videoAvailable = !TextUtils.isEmpty(configuredVideo)
                && new File(configuredVideo).isFile()
                && new File(configuredVideo).canRead();

        enabledForProcess = configuredEnabled && packageMatches && videoAvailable;
        videoPath = videoAvailable ? configuredVideo : "";
        mirrorFront = CameraReplaceConfig.isMirrorFront(context);
        rotationDegrees = CameraReplaceConfig.getRotationDegrees(context);

        Log.i(TAG, "Configuration loaded: package=" + processPackage
                + ", enabled=" + enabledForProcess
                + ", targetMatches=" + packageMatches
                + ", videoAvailable=" + videoAvailable
                + ", rotation=" + rotationDegrees
                + ", api=" + Build.VERSION.SDK_INT);
    }

    public static synchronized void init(Context context, String currentPackage) {
        if (context == null) {
            Log.w(TAG, "Initialization skipped: context is null");
            instance = null;
            return;
        }
        Context appContext = context.getApplicationContext();
        if (appContext == null) appContext = context;
        CameraHookManager manager = new CameraHookManager(appContext, currentPackage);
        instance = manager;

        if (!manager.enabledForProcess) {
            manager.hookStatus = "disabled_or_not_configured";
            return;
        }
        manager.installCameraOpenHooks();
        manager.installCamera1Hooks();
    }

    private void installCameraOpenHooks() {
        try {
            Method openDefault = Camera.class.getDeclaredMethod("open");
            XposedBridge.hookMethod(openDefault, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    recordCameraFacing(param, 0);
                }
            });
            Method openById = Camera.class.getDeclaredMethod("open", int.class);
            XposedBridge.hookMethod(openById, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    int cameraId = param.args != null && param.args.length > 0
                            ? (Integer) param.args[0] : 0;
                    recordCameraFacing(param, cameraId);
                }
            });
        } catch (Throwable error) {
            Log.w(TAG, "Camera facing detection hook unavailable; front mirror will remain disabled", error);
        }
    }

    private static void recordCameraFacing(XC_MethodHook.MethodHookParam param, int cameraId) {
        Object result = param.getResult();
        if (!(result instanceof Camera)) return;
        try {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(cameraId, info);
            CAMERA_FRONT_FACING.put((Camera) result,
                    info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT);
        } catch (Throwable error) {
            CAMERA_FRONT_FACING.put((Camera) result, false);
            Log.w(TAG, "Unable to determine camera facing for id=" + cameraId, error);
        }
    }

    private void installCamera1Hooks() {
        boolean xposedEnabled;
        try {
            xposedEnabled = VirtualCore.get().isXposedEnabled();
        } catch (Throwable error) {
            hookStatus = "xposed_runtime_check_failed";
            Log.e(TAG, "Unable to inspect Exposed/Epic runtime state", error);
            return;
        }
        if (!xposedEnabled) {
            hookStatus = "xposed_runtime_disabled";
            Log.w(TAG, "Camera hooks skipped because the VirtualApp Xposed/Epic runtime is disabled");
            return;
        }
        if (Build.VERSION.SDK_INT >= 34) {
            Log.w(TAG, "API " + Build.VERSION.SDK_INT
                    + " detected: camera hook runtime is experimental and not validated on this ART version");
        }
        if (camera1HookInstalled) {
            hookStatus = Build.VERSION.SDK_INT >= 34
                    ? "camera1_hook_ready_api34_plus_unverified" : "camera1_hook_ready";
            return;
        }

        synchronized (HOOK_LOCK) {
            if (camera1HookInstalled) {
                hookStatus = Build.VERSION.SDK_INT >= 34
                        ? "camera1_hook_ready_api34_plus_unverified" : "camera1_hook_ready";
                return;
            }
            try {
                Method setPreviewTexture = Camera.class.getDeclaredMethod(
                        "setPreviewTexture", SurfaceTexture.class);
                XposedBridge.hookMethod(setPreviewTexture, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        CameraHookManager manager = instance;
                        if (manager == null || !manager.enabledForProcess
                                || !(param.thisObject instanceof Camera)
                                || param.args == null || param.args.length != 1
                                || !(param.args[0] instanceof SurfaceTexture)) return;

                        Camera camera = (Camera) param.thisObject;
                        SurfaceTexture guestTexture = (SurfaceTexture) param.args[0];
                        stopCameraSession(camera);
                        try {
                            CameraSession session = new CameraSession(guestTexture);
                            if (!session.prepareCameraSink()) {
                                session.stop();
                                Log.e(TAG, "Camera sink drain unavailable; preserving original preview");
                                return;
                            }
                            CAMERA_SESSIONS.put(camera, session);
                            param.args[0] = session.getCameraSink();
                        } catch (Throwable error) {
                            Log.e(TAG, "Unable to create Camera1 sink texture", error);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        startSessionAfterPreviewCall(param, "texture");
                    }
                });

                Method setPreviewDisplay = Camera.class.getDeclaredMethod(
                        "setPreviewDisplay", SurfaceHolder.class);
                XposedBridge.hookMethod(setPreviewDisplay, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        CameraHookManager manager = instance;
                        if (manager == null || !manager.enabledForProcess
                                || !(param.thisObject instanceof Camera)
                                || param.args == null || param.args.length != 1
                                || !(param.args[0] instanceof SurfaceHolder)) return;

                        Camera camera = (Camera) param.thisObject;
                        SurfaceHolder guestHolder = (SurfaceHolder) param.args[0];
                        Surface guestSurface;
                        try {
                            guestSurface = guestHolder.getSurface();
                        } catch (Throwable error) {
                            Log.e(TAG, "Unable to read guest SurfaceHolder surface", error);
                            return;
                        }
                        if (guestSurface == null || !guestSurface.isValid()) {
                            Log.w(TAG, "SurfaceHolder preview is not ready; preserving original preview");
                            return;
                        }

                        stopCameraSession(camera);
                        try {
                            CameraSession session = new CameraSession(guestSurface, false);
                            if (!session.prepareCameraSink()) {
                                session.stop();
                                return;
                            }
                            Surface sinkSurface = new Surface(session.getCameraSink());
                            if (!sinkSurface.isValid()) {
                                sinkSurface.release();
                                session.stop();
                                return;
                            }
                            session.setCameraSinkSurface(sinkSurface);
                            CAMERA_SESSIONS.put(camera, session);
                            param.args[0] = createSinkHolder(guestHolder, sinkSurface);
                        } catch (Throwable error) {
                            Log.e(TAG, "Unable to create Camera1 SurfaceHolder sink", error);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        startSessionAfterPreviewCall(param, "surface_holder");
                    }
                });

                Method release = Camera.class.getDeclaredMethod("release");
                XposedBridge.hookMethod(release, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject instanceof Camera) {
                            stopCameraSession((Camera) param.thisObject);
                            CAMERA_FRONT_FACING.remove((Camera) param.thisObject);
                        }
                    }
                });

                camera1HookInstalled = true;
                hookStatus = Build.VERSION.SDK_INT >= 34
                        ? "camera1_hook_ready_api34_plus_unverified" : "camera1_hook_ready";
                Log.i(TAG, "Camera1 hooks installed; API " + Build.VERSION.SDK_INT
                        + (Build.VERSION.SDK_INT >= 34 ? " is not runtime-validated" : ""));
            } catch (Throwable error) {
                hookStatus = "hook_install_failed: " + error.getClass().getSimpleName();
                Log.e(TAG, "Camera1 hook installation failed; replacement is inactive", error);
            }
        }
    }

    private static void startSessionAfterPreviewCall(XC_MethodHook.MethodHookParam param,
                                                      String outputType) {
        if (!(param.thisObject instanceof Camera)) return;
        Camera camera = (Camera) param.thisObject;
        CameraSession session = CAMERA_SESSIONS.get(camera);
        CameraHookManager manager = instance;
        if (session == null) return;
        if (param.hasThrowable() || manager == null || !manager.enabledForProcess) {
            stopCameraSession(camera);
            return;
        }
        try {
            boolean frontFacing = Boolean.TRUE.equals(CAMERA_FRONT_FACING.get(camera));
            session.start(manager.videoPath, manager.mirrorFront && frontFacing,
                    manager.rotationDegrees);
            Log.i(TAG, "Camera1 " + outputType + " preview redirected for "
                    + manager.processPackage);
        } catch (Throwable error) {
            stopCameraSession(camera);
            Log.e(TAG, "Camera1 " + outputType + " video feeder could not start", error);
        }
    }

    private static SurfaceHolder createSinkHolder(SurfaceHolder original, Surface sinkSurface) {
        return (SurfaceHolder) Proxy.newProxyInstance(
                SurfaceHolder.class.getClassLoader(),
                new Class<?>[]{SurfaceHolder.class},
                (proxy, method, args) -> {
                    if ("getSurface".equals(method.getName())) return sinkSurface;
                    try {
                        return method.invoke(original, args);
                    } catch (InvocationTargetException error) {
                        throw error.getCause();
                    }
                });
    }

    private static void stopCameraSession(Camera camera) {
        CameraSession old = CAMERA_SESSIONS.remove(camera);
        if (old != null) old.stop();
    }

    private static final class CameraSession {
        private final SurfaceTexture guestTexture;
        private final Surface guestSurface;
        private final boolean ownsGuestSurface;
        private SurfaceTexture cameraSink;
        private SurfaceTextureDrain cameraSinkDrain;
        private Surface decoderSurface;
        private Surface cameraSinkSurface;
        private VideoFrameFeeder feeder;
        private CameraPreviewRenderer renderer;

        CameraSession(SurfaceTexture guestTexture) {
            this.guestTexture = guestTexture;
            guestSurface = null;
            ownsGuestSurface = true;
        }

        CameraSession(Surface guestSurface, boolean ownsGuestSurface) {
            guestTexture = null;
            this.guestSurface = guestSurface;
            this.ownsGuestSurface = ownsGuestSurface;
        }

        void setCameraSinkSurface(Surface surface) {
            cameraSinkSurface = surface;
        }

        boolean prepareCameraSink() {
            cameraSinkDrain = new SurfaceTextureDrain();
            cameraSink = cameraSinkDrain.createAndStart();
            return cameraSink != null;
        }

        SurfaceTexture getCameraSink() {
            return cameraSink;
        }

        void start(String path, boolean mirrorFront, int rotationDegrees) {
            if (cameraSink == null || TextUtils.isEmpty(path)) {
                throw new IllegalStateException("Camera sink or video path is unavailable");
            }
            if (guestTexture != null && decoderSurface == null) {
                decoderSurface = new Surface(guestTexture);
            } else if (guestSurface != null) {
                decoderSurface = guestSurface;
            }
            if (decoderSurface == null || !decoderSurface.isValid()) {
                throw new IllegalStateException("Guest preview Surface is invalid");
            }
            // Decoder writes once into an EGL input; renderer applies transforms
            // and fans the same decoded frame out to the guest output Surface.
            renderer = new CameraPreviewRenderer(
                    java.util.Collections.singletonList(decoderSurface),
                    mirrorFront, rotationDegrees);
            feeder = new VideoFrameFeeder(path, renderer.getInputSurface());
            feeder.start();
        }

        void stop() {
            if (feeder != null) {
                feeder.stop();
                feeder = null;
            }
            if (renderer != null) {
                renderer.stop();
                renderer = null;
            }
            if (decoderSurface != null && ownsGuestSurface) decoderSurface.release();
            decoderSurface = null;
            if (cameraSinkSurface != null) {
                cameraSinkSurface.release();
                cameraSinkSurface = null;
            }
            if (cameraSinkDrain != null) {
                cameraSinkDrain.stop();
                cameraSinkDrain = null;
            }
            if (cameraSink != null) {
                cameraSink.release();
                cameraSink = null;
            }
        }
    }

    public static CameraHookManager getInstance() { return instance; }
    public boolean isEnabledForCurrentProcess() { return enabledForProcess; }
    public boolean isConfiguredForPackage(String packageName) {
        return enabledForProcess && processPackage.equals(packageName);
    }
    public String getVideoPath() { return videoPath; }
    public boolean isMirrorFront() { return mirrorFront; }
    public int getRotationDegrees() { return rotationDegrees; }
    public String getProcessPackage() { return processPackage; }
    public String getHookStatus() { return hookStatus; }
}
