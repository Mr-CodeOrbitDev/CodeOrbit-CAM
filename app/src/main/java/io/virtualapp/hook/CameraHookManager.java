package io.virtualapp.hook;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.graphics.Rect;
import android.hardware.Camera;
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
import io.virtualapp.camera.SurfaceTextureDrain;
import io.virtualapp.camera.VideoFrameFeeder;

/**
 * Camera replacement hooks for apps running inside this VirtualApp process.
 *
 * Camera1 preview replacement uses two separate BufferQueues:
 * - the real Camera writes into a private sink SurfaceTexture;
 * - the video decoder writes into the guest app's original SurfaceTexture.
 *
 * This avoids making the camera and decoder producers compete for the same
 * SurfaceTexture. Camera2 and SurfaceHolder preview paths are not handled yet.
 */
public final class CameraHookManager {

    private static final String TAG = "CodeOrbitCamera";
    private static final Object HOOK_LOCK = new Object();
    private static final ConcurrentHashMap<Camera, CameraSession> CAMERA_SESSIONS =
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
                + ", rotation=" + rotationDegrees);
    }

    /** Called from MyVirtualInitializer.onVirtualProcess(). */
    public static synchronized void init(Context context, String currentPackage) {
        if (context == null) {
            Log.w(TAG, "Initialization skipped: context is null");
            instance = null;
            return;
        }

        Context appContext = context.getApplicationContext();
        if (appContext == null) {
            appContext = context;
        }
        CameraHookManager manager = new CameraHookManager(appContext, currentPackage);
        instance = manager;

        if (!manager.enabledForProcess) {
            manager.hookStatus = "disabled_or_not_configured";
            return;
        }
        manager.installCamera1Hooks();
    }

    private void installCamera1Hooks() {
        if (!VirtualCore.get().isXposedEnabled()) {
            hookStatus = "xposed_runtime_disabled";
            Log.w(TAG, "Camera hooks skipped because the VirtualApp Xposed/Epic runtime is disabled");
            return;
        }
        if (camera1HookInstalled) {
            hookStatus = "camera1_hook_ready";
            return;
        }

        synchronized (HOOK_LOCK) {
            if (camera1HookInstalled) {
                hookStatus = "camera1_hook_ready";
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
                                || !(param.args[0] instanceof SurfaceTexture)) {
                            return;
                        }

                        Camera camera = (Camera) param.thisObject;
                        SurfaceTexture guestTexture = (SurfaceTexture) param.args[0];
                        stopCameraSession(camera);

                        try {
                            CameraSession session = new CameraSession(guestTexture);
                            if (!session.prepareCameraSink()) {
                                session.stop();
                                Log.e(TAG, "Camera sink could not be created and drained; leaving original preview unchanged");
                                return;
                            }
                            CAMERA_SESSIONS.put(camera, session);
                            // The camera must not own the guest app's texture queue.
                            param.args[0] = session.getCameraSink();
                        } catch (Throwable error) {
                            Log.e(TAG, "Unable to create Camera1 sink texture", error);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!(param.thisObject instanceof Camera)) {
                            return;
                        }
                        Camera camera = (Camera) param.thisObject;
                        CameraSession session = CAMERA_SESSIONS.get(camera);
                        CameraHookManager manager = instance;
                        if (session == null) {
                            return;
                        }
                        if (param.hasThrowable() || manager == null
                                || !manager.enabledForProcess) {
                            stopCameraSession(camera);
                            return;
                        }

                        try {
                            session.start(manager.videoPath);
                            Log.i(TAG, "Camera1 preview redirected for " + manager.processPackage);
                        } catch (Throwable error) {
                            stopCameraSession(camera);
                            Log.e(TAG, "Camera1 video feeder could not start", error);
                        }
                    }
                });


                // Camera1 apps using SurfaceView call setPreviewDisplay instead
                // of setPreviewTexture. Give the camera a private sink holder,
                // while the decoder renders into the app's original Surface.
                Method setPreviewDisplay = Camera.class.getDeclaredMethod(
                        "setPreviewDisplay", SurfaceHolder.class);
                XposedBridge.hookMethod(setPreviewDisplay, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        CameraHookManager manager = instance;
                        if (manager == null || !manager.enabledForProcess
                                || !(param.thisObject instanceof Camera)
                                || param.args == null || param.args.length != 1
                                || !(param.args[0] instanceof SurfaceHolder)) {
                            return;
                        }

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
                            Log.w(TAG, "SurfaceHolder preview is not ready; keeping original preview");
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
                            SurfaceHolder sinkHolder = createSinkHolder(guestHolder, sinkSurface);
                            CAMERA_SESSIONS.put(camera, session);
                            param.args[0] = sinkHolder;
                        } catch (Throwable error) {
                            Log.e(TAG, "Unable to create Camera1 SurfaceHolder sink", error);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!(param.thisObject instanceof Camera)) {
                            return;
                        }
                        Camera camera = (Camera) param.thisObject;
                        CameraSession session = CAMERA_SESSIONS.get(camera);
                        CameraHookManager manager = instance;
                        if (session == null) {
                            return;
                        }
                        if (param.hasThrowable() || manager == null
                                || !manager.enabledForProcess) {
                            stopCameraSession(camera);
                            return;
                        }
                        try {
                            session.start(manager.videoPath);
                            Log.i(TAG, "Camera1 SurfaceHolder preview redirected for "
                                    + manager.processPackage);
                        } catch (Throwable error) {
                            stopCameraSession(camera);
                            Log.e(TAG, "Camera1 SurfaceHolder video feeder could not start", error);
                        }
                    }
                });

                Method release = Camera.class.getDeclaredMethod("release");
                XposedBridge.hookMethod(release, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject instanceof Camera) {
                            stopCameraSession((Camera) param.thisObject);
                        }
                    }
                });

                camera1HookInstalled = true;
                hookStatus = "camera1_hook_ready";
                Log.i(TAG, "Camera1 hooks installed");
            } catch (Throwable error) {
                hookStatus = "hook_install_failed: " + error.getClass().getSimpleName();
                Log.e(TAG, "Camera1 hook installation failed; replacement is inactive", error);
            }
        }
    }


    private static SurfaceHolder createSinkHolder(
            SurfaceHolder original, Surface sinkSurface) {
        return (SurfaceHolder) Proxy.newProxyInstance(
                SurfaceHolder.class.getClassLoader(),
                new Class<?>[]{SurfaceHolder.class},
                (proxy, method, args) -> {
                    if ("getSurface".equals(method.getName())) {
                        return sinkSurface;
                    }
                    try {
                        return method.invoke(original, args);
                    } catch (InvocationTargetException error) {
                        throw error.getCause();
                    }
                });
    }

    private static void stopCameraSession(Camera camera) {
        CameraSession old = CAMERA_SESSIONS.remove(camera);
        if (old != null) {
            old.stop();
        }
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

        CameraSession(SurfaceTexture guestTexture) {
            this.guestTexture = guestTexture;
            this.guestSurface = null;
            this.ownsGuestSurface = true;
        }

        CameraSession(Surface guestSurface, boolean ownsGuestSurface) {
            this.guestTexture = null;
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

        void start(String path) {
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
            feeder = new VideoFrameFeeder(path, decoderSurface);
            feeder.start();
        }

        void stop() {
            if (feeder != null) {
                feeder.stop();
                feeder = null;
            }
            if (decoderSurface != null && ownsGuestSurface) {
                decoderSurface.release();
            }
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
            }
        }
    }

    public static CameraHookManager getInstance() {
        return instance;
    }

    public boolean isEnabledForCurrentProcess() {
        return enabledForProcess;
    }

    public boolean isConfiguredForPackage(String packageName) {
        return enabledForProcess && processPackage.equals(packageName);
    }

    public String getVideoPath() {
        return videoPath;
    }

    public boolean isMirrorFront() {
        return mirrorFront;
    }

    public int getRotationDegrees() {
        return rotationDegrees;
    }

    public String getProcessPackage() {
        return processPackage;
    }

    public String getHookStatus() {
        return hookStatus;
    }
}
