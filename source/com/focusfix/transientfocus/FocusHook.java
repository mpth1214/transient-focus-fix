package com.focusfix.transientfocus;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

public final class FocusHook implements IXposedHookLoadPackage {

    private static final String ACTION_FOCUS_RELEASED = "com.focusfix.transientfocus.FOCUS_RELEASED";
    private static final long BACKGROUND_RELEASE_DELAY_MS = 100L;
    private static final long BROADCAST_DELAY_MS = 0L;
    private static final int MAX_RELEASE_RETRIES = 4;
    private static final String MUSIC_PACKAGE = "com.salt.music";
    private static final long RECHECK_DELAY_MS = 250L;
    private static final String TAG = "TransientFocusFix";
    private static final String[] TARGET_PACKAGES = {
            "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.lite",
            "com.smile.gifmaker",
            "com.kuaishou.nebula",
            "tv.danmaku.bili",
            "com.example.piliplus",
            "com.tencent.mm",
            "com.tencent.qqlive",
            "com.qiyi.video",
            "com.youku.phone"
    };
    private static final long USER_LEAVE_RELEASE_DELAY_MS = 120L;
    // A PAUSED/STOPPED transition this soon after AUDIOFOCUS_LOSS is treated as caused by the focus loss.
    private static final long LOSS_PAUSE_WINDOW_MS = 2000L;

    private static Context sAppContext;
    private static boolean sLifecycleRegistered;

    private static Handler sMainHandler;

    // Music process state.
    private static AudioManager sMusicAudioManager;
    private static AudioManager.OnAudioFocusChangeListener sMusicListener;
    private static Handler sMusicListenerHandler;
    private static MediaSession sMusicMediaSession;
    private static boolean sMusicReceiverRegistered;
    private static Object[] sMusicRequestArgs;
    private static Method sMusicRequestMethod;
    private static long sLastResumeMs;
    private static int sResumeRetryCount;

    // True only when the latest AUDIOFOCUS_LOSS arrived while the player was actually playing.
    // If the user paused/stopped music first, this stays false and focus release will not resume it.
    private static boolean sResumeEligible;
    private static long sLastLossAtMs;
    private static boolean sLossHookInstalled;
    private static final Set<Class<?>> sHookedListenerClasses = new HashSet<Class<?>>();

    // Video process state.
    private static int sStartedActivities;
    private static int sPausedActivities;
    private static int sReleaseRetries;
    private static AudioManager sVideoAudioManager;
    private static boolean sVideoFocusGranted;
    private static Object sVideoFocusHandle;

    private static final Runnable sVerifyResumeTask = new Runnable() {
        @Override
        public void run() {
            try {
                MediaSession session = sMusicMediaSession;
                if (session != null) {
                    MediaController controller = session.getController();
                    PlaybackState state = controller == null ? null : controller.getPlaybackState();
                    if (state != null && state.getState() == PlaybackState.STATE_PLAYING) {
                        sResumeRetryCount = 0;
                        return;
                    }
                }
                if (sResumeRetryCount < 4) {
                    sResumeRetryCount++;
                    XposedBridge.log("[TransientFocusFix] verify: still paused, retry " + sResumeRetryCount);
                    doResumeMusicFocus();
                    if (sMainHandler != null) {
                        sMainHandler.removeCallbacks(sVerifyResumeTask);
                        sMainHandler.postDelayed(sVerifyResumeTask, 600L);
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "verify resume failed", t);
            }
        }
    };

    private static final Runnable sReleaseTask = new Runnable() {
        @Override
        public void run() {
            if (sStartedActivities > 0 && sPausedActivities < sStartedActivities) {
                return;
            }
            releaseVideoFocusOnBackground();
        }
    };

    private static final Runnable sRecheckTask = new Runnable() {
        @Override
        public void run() {
            if (sStartedActivities > 0) {
                return;
            }
            if (sVideoFocusGranted && sReleaseRetries < MAX_RELEASE_RETRIES) {
                sReleaseRetries++;
                Log.i(TAG, "focus re-acquired in background, releasing again (retry=" + sReleaseRetries + ")");
                releaseVideoFocusOnBackground();
            } else {
                sReleaseRetries = 0;
            }
        }
    };

    private static final Runnable sBroadcastTask = new Runnable() {
        @Override
        public void run() {
            notifyFocusReleased();
        }
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null) {
            return;
        }
        String packageName = lpparam.packageName;
        boolean isMusic = MUSIC_PACKAGE.equals(packageName);
        boolean isTarget = isTarget(packageName);
        if (!isMusic && !isTarget) {
            return;
        }
        try {
            sMainHandler = new Handler(Looper.getMainLooper());
            if (isMusic) {
                hookMusicFocusRequests();
                hookApplicationLifecycle(true);
            } else {
                hookVideoFocusTracking();
                hookApplicationLifecycle(false);
            }
            Log.i(TAG, "installed for " + packageName + " (pid=" + android.os.Process.myPid()
                    + ", role=" + (isMusic ? "music" : "video") + ")");
            XposedBridge.log("[TransientFocusFix] installed for " + packageName);
        } catch (Throwable t) {
            Log.e(TAG, "hook failed for " + packageName, t);
            XposedBridge.log("[TransientFocusFix] hook failed for " + packageName + ": " + t);
        }
    }

    private static boolean isTarget(String packageName) {
        if (packageName == null) {
            return false;
        }
        for (String target : TARGET_PACKAGES) {
            if (target.equals(packageName)) {
                return true;
            }
        }
        return false;
    }

    private static void hookApplicationLifecycle(final boolean isMusic) {
        if (!isMusic) {
            XposedHelpers.findAndHookMethod(Activity.class, "onUserLeaveHint", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (sMainHandler != null) {
                            sMainHandler.removeCallbacks(sReleaseTask);
                            sMainHandler.postDelayed(sReleaseTask, USER_LEAVE_RELEASE_DELAY_MS);
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "onUserLeaveHint release scheduling failed", t);
                    }
                }
            });
        }
        XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Application app = (Application) param.thisObject;
                    sAppContext = app.getApplicationContext();
                    if (sLifecycleRegistered) {
                        return;
                    }
                    app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                        @Override
                        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                        }

                        @Override
                        public void onActivityStarted(Activity activity) {
                            sStartedActivities++;
                            sPausedActivities = 0;
                            sReleaseRetries = 0;
                            if (sMainHandler != null) {
                                sMainHandler.removeCallbacks(sReleaseTask);
                                sMainHandler.removeCallbacks(sRecheckTask);
                            }
                        }

                        @Override
                        public void onActivityResumed(Activity activity) {
                            if (sPausedActivities > 0) {
                                sPausedActivities--;
                            }
                        }

                        @Override
                        public void onActivityPaused(Activity activity) {
                            sPausedActivities++;
                        }

                        @Override
                        public void onActivityStopped(Activity activity) {
                            sStartedActivities--;
                            if (sPausedActivities > 0) {
                                sPausedActivities--;
                            }
                            if (sStartedActivities <= 0) {
                                sStartedActivities = 0;
                                sPausedActivities = 0;
                                if (!isMusic && sMainHandler != null) {
                                    sMainHandler.removeCallbacks(sReleaseTask);
                                    sMainHandler.removeCallbacks(sRecheckTask);
                                    sMainHandler.removeCallbacks(sBroadcastTask);
                                    sMainHandler.postDelayed(sReleaseTask, BACKGROUND_RELEASE_DELAY_MS);
                                }
                                Log.d(TAG, "all activities stopped (music=" + isMusic + ")");
                            }
                        }

                        @Override
                        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
                        }

                        @Override
                        public void onActivityDestroyed(Activity activity) {
                        }
                    });
                    sLifecycleRegistered = true;
                    if (isMusic) {
                        registerMusicReceiver();
                    }
                    Log.i(TAG, "lifecycle registered (music=" + isMusic + ")");
                } catch (Throwable t) {
                    Log.e(TAG, "register lifecycle failed", t);
                }
            }
        });
    }

    private static void hookVideoFocusTracking() {
        final XC_MethodHook requestHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (param.thisObject instanceof AudioManager) {
                        sVideoAudioManager = (AudioManager) param.thisObject;
                    }
                    Object[] args = param.args;
                    if (args == null) {
                        return;
                    }
                    for (Object arg : args) {
                        if (arg instanceof AudioFocusRequest) {
                            sVideoFocusHandle = arg;
                            return;
                        }
                    }
                    for (Object arg : args) {
                        if (arg instanceof AudioManager.OnAudioFocusChangeListener) {
                            sVideoFocusHandle = arg;
                            return;
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "video focus before hook failed", t);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object result = param.getResult();
                    if (result instanceof Integer) {
                        sVideoFocusGranted = ((Integer) result).intValue() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
                    }
                    if (sVideoFocusGranted) {
                        Log.i(TAG, "video focus granted handle=" + sVideoFocusHandle);
                        if (sMainHandler != null) {
                            sMainHandler.removeCallbacks(sReleaseTask);
                            if (sStartedActivities == 0) {
                                sMainHandler.postDelayed(sReleaseTask, BACKGROUND_RELEASE_DELAY_MS);
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "video focus after hook failed", t);
                }
            }
        };

        final XC_MethodHook abandonHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sVideoFocusGranted = false;
                sVideoFocusHandle = null;
                scheduleBroadcast();
                if (sStartedActivities == 0 && sMainHandler != null) {
                    sMainHandler.removeCallbacks(sRecheckTask);
                    sMainHandler.postDelayed(sRecheckTask, RECHECK_DELAY_MS);
                }
            }
        };

        for (Method method : AudioManager.class.getDeclaredMethods()) {
            try {
                String name = method.getName();
                if ("requestAudioFocus".equals(name)) {
                    XposedBridge.hookMethod(method, requestHook);
                } else if ("abandonAudioFocus".equals(name) || "abandonAudioFocusRequest".equals(name)) {
                    XposedBridge.hookMethod(method, abandonHook);
                }
            } catch (Throwable t) {
                Log.e(TAG, "hook failed: " + method, t);
            }
        }
    }

    private static void releaseVideoFocusOnBackground() {
        if (!sVideoFocusGranted || sVideoAudioManager == null) {
            return;
        }
        try {
            AudioManager.OnAudioFocusChangeListener listener = null;
            if (sVideoFocusHandle instanceof AudioFocusRequest) {
                listener = findListener(sVideoFocusHandle);
            } else if (sVideoFocusHandle instanceof AudioManager.OnAudioFocusChangeListener) {
                listener = (AudioManager.OnAudioFocusChangeListener) sVideoFocusHandle;
            }
            if (listener != null) {
                try {
                    listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
                    XposedBridge.log("[TransientFocusFix] dispatched AUDIOFOCUS_LOSS to video listener");
                } catch (Throwable t) {
                    Log.e(TAG, "video LOSS dispatch failed", t);
                }
            }

            if (sVideoFocusHandle instanceof AudioFocusRequest) {
                int result = sVideoAudioManager.abandonAudioFocusRequest((AudioFocusRequest) sVideoFocusHandle);
                Log.i(TAG, "background: abandonAudioFocusRequest -> " + result);
            } else if (sVideoFocusHandle instanceof AudioManager.OnAudioFocusChangeListener) {
                int result = sVideoAudioManager.abandonAudioFocus((AudioManager.OnAudioFocusChangeListener) sVideoFocusHandle);
                Log.i(TAG, "background: abandonAudioFocus -> " + result);
            } else {
                Log.i(TAG, "background: no focus handle");
                return;
            }

            sVideoFocusGranted = false;
            sVideoFocusHandle = null;
            scheduleBroadcast();
            if (sMainHandler != null) {
                sMainHandler.removeCallbacks(sRecheckTask);
                sMainHandler.postDelayed(sRecheckTask, RECHECK_DELAY_MS);
            }
            XposedBridge.log("[TransientFocusFix] released video focus on background");
        } catch (Throwable t) {
            Log.e(TAG, "background abandon failed", t);
        }
    }

    private static void scheduleBroadcast() {
        if (BROADCAST_DELAY_MS <= 0L) {
            notifyFocusReleased();
        } else if (sMainHandler != null) {
            sMainHandler.removeCallbacks(sBroadcastTask);
            sMainHandler.postDelayed(sBroadcastTask, BROADCAST_DELAY_MS);
        }
    }

    private static void notifyFocusReleased() {
        if (sAppContext == null) {
            return;
        }
        try {
            Intent intent = new Intent(ACTION_FOCUS_RELEASED);
            intent.setPackage(MUSIC_PACKAGE);
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            sAppContext.sendBroadcast(intent);
            Log.i(TAG, "broadcast FOCUS_RELEASED");
        } catch (Throwable t) {
            Log.e(TAG, "broadcast failed", t);
        }
    }

    private static void hookMusicFocusRequests() {
        final XC_MethodHook requestHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    captureMusicFocusRequest(param);
                } catch (Throwable t) {
                    Log.e(TAG, "music focus capture failed", t);
                }
            }
        };

        final XC_MethodHook sessionCallbackHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.thisObject instanceof MediaSession) {
                    sMusicMediaSession = (MediaSession) param.thisObject;
                }
            }
        };

        final XC_MethodHook playbackStateHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (param.thisObject instanceof MediaSession
                            && param.args != null && param.args.length > 0
                            && param.args[0] instanceof PlaybackState) {
                        onMusicPlaybackStateChanged(((PlaybackState) param.args[0]).getState());
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "music playback state hook failed", t);
                }
            }
        };

        final XC_MethodHook sessionReleaseHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.thisObject instanceof MediaSession) {
                    sResumeEligible = false;
                    sLastLossAtMs = 0L;
                    Log.i(TAG, "music MediaSession released, auto-resume disarmed");
                }
            }
        };

        for (Method method : AudioManager.class.getDeclaredMethods()) {
            try {
                if ("requestAudioFocus".equals(method.getName())) {
                    XposedBridge.hookMethod(method, requestHook);
                }
            } catch (Throwable t) {
                Log.e(TAG, "music hook failed: " + method, t);
            }
        }

        for (Method method : MediaSession.class.getDeclaredMethods()) {
            try {
                String name = method.getName();
                if ("setCallback".equals(name)) {
                    XposedBridge.hookMethod(method, sessionCallbackHook);
                } else if ("setPlaybackState".equals(name)) {
                    XposedBridge.hookMethod(method, playbackStateHook);
                } else if ("release".equals(name)) {
                    XposedBridge.hookMethod(method, sessionReleaseHook);
                }
            } catch (Throwable t) {
                Log.e(TAG, "music session hook failed: " + method, t);
            }
        }
    }

    private static void captureMusicFocusRequest(XC_MethodHook.MethodHookParam param) {
        if (param.thisObject instanceof AudioManager) {
            sMusicAudioManager = (AudioManager) param.thisObject;
        }
        sMusicListener = null;
        sMusicListenerHandler = null;
        Object[] args = param.args;
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof AudioManager.OnAudioFocusChangeListener) {
                    sMusicListener = (AudioManager.OnAudioFocusChangeListener) arg;
                } else if (arg != null) {
                    AudioManager.OnAudioFocusChangeListener listener = findListener(arg);
                    if (listener != null) {
                        sMusicListener = listener;
                    }
                    Handler handler = findHandler(arg);
                    if (handler != null) {
                        sMusicListenerHandler = handler;
                    }
                }
            }
        }
        if (param.method instanceof Method && args != null) {
            sMusicRequestMethod = (Method) param.method;
            sMusicRequestArgs = args.clone();
        }
        if (sMusicListener != null) {
            hookMusicListenerLoss(sMusicListener);
        }
        Log.i(TAG, "captured music focus request: " + param.method
                + ", listener=" + (sMusicListener != null)
                + ", lossHook=" + sLossHookInstalled);
        XposedBridge.log("[TransientFocusFix] captured music focus request: " + param.method
                + ", listener=" + (sMusicListener != null) + ", lossHook=" + sLossHookInstalled);
    }

    private static void hookMusicListenerLoss(Object listenerObj) {
        if (listenerObj == null) {
            return;
        }
        try {
            final Class<?> cls = listenerObj.getClass();
            if (sHookedListenerClasses.contains(cls)) {
                sLossHookInstalled = true;
                return;
            }
            Method method = findMethodInHierarchy(cls, "onAudioFocusChange", int.class);
            if (method == null) {
                Log.i(TAG, "listener onAudioFocusChange not found: " + cls.getName());
                return;
            }
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Object[] args = param.args;
                        if (args == null || args.length == 0 || !(args[0] instanceof Integer)) {
                            return;
                        }
                        if (((Integer) args[0]).intValue() == AudioManager.AUDIOFOCUS_LOSS) {
                            onMusicFocusLoss();
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "music LOSS hook failed", t);
                    }
                }
            });
            sHookedListenerClasses.add(cls);
            sLossHookInstalled = true;
            Log.i(TAG, "hooked music focus listener: " + cls.getName());
        } catch (Throwable t) {
            Log.e(TAG, "hook music listener failed: " + t);
        }
    }

    private static void onMusicFocusLoss() {
        int state = getMusicPlaybackState();
        boolean wasPlaying;
        if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
            wasPlaying = true;
        } else if (state < 0) {
            boolean active = false;
            try {
                if (sMusicAudioManager != null) {
                    active = sMusicAudioManager.isMusicActive();
                }
            } catch (Throwable ignored) {
            }
            wasPlaying = active;
        } else {
            wasPlaying = false;
        }
        sLastLossAtMs = SystemClock.uptimeMillis();
        sResumeEligible = wasPlaying;
        Log.i(TAG, "music AUDIOFOCUS_LOSS: state=" + state + ", autoResume=" + wasPlaying);
        XposedBridge.log("[TransientFocusFix] music AUDIOFOCUS_LOSS: state=" + state
                + ", autoResume=" + wasPlaying);
    }

    private static void onMusicPlaybackStateChanged(int state) {
        long now = SystemClock.uptimeMillis();
        if (state == PlaybackState.STATE_PLAYING) {
            if (sResumeEligible) {
                Log.i(TAG, "music playing again, auto-resume disarmed");
            }
            sResumeEligible = false;
            sLastLossAtMs = 0L;
        } else if (state == PlaybackState.STATE_PAUSED
                || state == PlaybackState.STATE_STOPPED
                || state == PlaybackState.STATE_NONE
                || state == PlaybackState.STATE_ERROR) {
            if (now - sLastLossAtMs > LOSS_PAUSE_WINDOW_MS) {
                if (sResumeEligible) {
                    Log.i(TAG, "music paused outside focus loss, auto-resume cancelled");
                }
                sResumeEligible = false;
                sLastLossAtMs = 0L;
            }
        }
    }

    private static int getMusicPlaybackState() {
        try {
            MediaSession session = sMusicMediaSession;
            if (session == null) {
                return -1;
            }
            MediaController controller = session.getController();
            if (controller == null) {
                return -1;
            }
            PlaybackState state = controller.getPlaybackState();
            return state == null ? -1 : state.getState();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void registerMusicReceiver() {
        if (sMusicReceiverRegistered || sAppContext == null) {
            return;
        }
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent != null && ACTION_FOCUS_RELEASED.equals(intent.getAction())) {
                        resumeMusicFocus();
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ACTION_FOCUS_RELEASED);
            if (Build.VERSION.SDK_INT >= 33) {
                sAppContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                sAppContext.registerReceiver(receiver, filter);
            }
            sMusicReceiverRegistered = true;
            Log.i(TAG, "music receiver registered");
        } catch (Throwable t) {
            Log.e(TAG, "register music receiver failed", t);
        }
    }

    private static void resumeMusicFocus() {
        if (sLossHookInstalled && !sResumeEligible) {
            Log.i(TAG, "skip auto-resume: music was paused/stopped before focus loss");
            XposedBridge.log("[TransientFocusFix] skip auto-resume: music was paused/stopped before focus loss");
            return;
        }
        sResumeEligible = false;
        sLastLossAtMs = 0L;
        sResumeRetryCount = 0;
        doResumeMusicFocus();
        if (sMainHandler != null) {
            sMainHandler.removeCallbacks(sVerifyResumeTask);
            sMainHandler.postDelayed(sVerifyResumeTask, 450L);
        }
    }

    private static void doResumeMusicFocus() {
        try {
            PlaybackState state = null;
            if (sMusicMediaSession != null) {
                MediaController controller = sMusicMediaSession.getController();
                if (controller != null) {
                    state = controller.getPlaybackState();
                }
            }
            if (state != null && state.getState() == PlaybackState.STATE_PLAYING) {
                return;
            }
        } catch (Throwable ignored) {
        }

        long now = System.currentTimeMillis();
        if (now - sLastResumeMs < 150L) {
            return;
        }
        if (sMusicAudioManager == null || sMusicRequestMethod == null || sMusicRequestArgs == null) {
            Log.i(TAG, "resume skipped: no captured music focus request");
            return;
        }
        sLastResumeMs = now;
        try {
            Object result = sMusicRequestMethod.invoke(sMusicAudioManager, sMusicRequestArgs);
            Log.i(TAG, "music focus re-requested -> " + result);
            XposedBridge.log("[TransientFocusFix] music focus re-requested -> " + result
                    + ", listener=" + (sMusicListener != null));
            if (result instanceof Integer && ((Integer) result).intValue() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                if (sMusicListener != null) {
                    try {
                        sMusicListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN);
                        XposedBridge.log("[TransientFocusFix] delivered AUDIOFOCUS_GAIN to music listener");
                    } catch (Throwable t) {
                        XposedBridge.log("[TransientFocusFix] deliver GAIN failed: " + t);
                    }
                }
            }
            dispatchPlayKey();
        } catch (Throwable t) {
            Log.e(TAG, "music focus re-request failed", t);
        }
    }

    private static void dispatchPlayKey() {
        try {
            KeyEvent down = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY);
            KeyEvent up = new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY);
            MediaSession session = sMusicMediaSession;
            if (session != null) {
                MediaController controller = session.getController();
                if (controller != null) {
                    controller.dispatchMediaButtonEvent(down);
                    controller.dispatchMediaButtonEvent(up);
                    XposedBridge.log("[TransientFocusFix] dispatched PLAY via MediaSession controller");
                    return;
                }
            }
            if (sMusicAudioManager != null) {
                sMusicAudioManager.dispatchMediaKeyEvent(down);
                sMusicAudioManager.dispatchMediaKeyEvent(up);
                XposedBridge.log("[TransientFocusFix] dispatched PLAY via AudioManager");
            }
        } catch (Throwable t) {
            XposedBridge.log("[TransientFocusFix] dispatch PLAY failed: " + t);
        }
    }

    private static Method findMethodInHierarchy(Class<?> clazz, String name, Class<?>... parameterTypes) {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, parameterTypes);
            } catch (NoSuchMethodException e) {
                current = current.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static AudioManager.OnAudioFocusChangeListener findListener(Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof AudioManager.OnAudioFocusChangeListener) {
            return (AudioManager.OnAudioFocusChangeListener) obj;
        }
        try {
            Class<?> clazz = obj.getClass();
            while (clazz != null) {
                for (Field field : clazz.getDeclaredFields()) {
                    if (AudioManager.OnAudioFocusChangeListener.class.isAssignableFrom(field.getType())) {
                        field.setAccessible(true);
                        Object value = field.get(obj);
                        if (value instanceof AudioManager.OnAudioFocusChangeListener) {
                            return (AudioManager.OnAudioFocusChangeListener) value;
                        }
                    }
                }
                clazz = clazz.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Handler findHandler(Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof Handler) {
            return (Handler) obj;
        }
        try {
            Class<?> clazz = obj.getClass();
            while (clazz != null) {
                for (Field field : clazz.getDeclaredFields()) {
                    if (Handler.class.isAssignableFrom(field.getType())) {
                        field.setAccessible(true);
                        Object value = field.get(obj);
                        if (value instanceof Handler) {
                            return (Handler) value;
                        }
                    }
                }
                clazz = clazz.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

}
