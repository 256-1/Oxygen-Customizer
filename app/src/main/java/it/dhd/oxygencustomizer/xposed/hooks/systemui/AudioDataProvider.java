package it.dhd.oxygencustomizer.xposed.hooks.systemui;

import static de.robv.android.xposed.XposedHelpers.callMethod;
import static de.robv.android.xposed.XposedHelpers.callStaticMethod;

import android.annotation.SuppressLint;
import android.app.WallpaperColors;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.view.KeyEvent;

import androidx.palette.graphics.Palette;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import it.dhd.oxygencustomizer.utils.Constants;
import it.dhd.oxygencustomizer.xposed.XposedMods;
import it.dhd.oxygencustomizer.xposed.utils.DrawableConverter;
import it.dhd.oxygencustomizer.xposed.utils.SystemUtils;
import it.dhd.oxygencustomizer.xposed.utils.toolkit.ReflectedClass;

public class AudioDataProvider extends XposedMods {

    private static final String listenPackage = Constants.Packages.SYSTEM_UI;
    private static final int MAX_COLOR_SAMPLE_SIZE = 128;
    private static final int MAX_COLOR_CACHE_SIZE = 8;
    private static final long ERROR_LOG_INTERVAL_MS = 60_000L;

    @SuppressLint("StaticFieldLeak")
    public static AudioDataProvider instance = null;

    private final CopyOnWriteArrayList<AudioInfoCallbacks> mInfoCallbacks = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<MediaMetadataListener> mMediaMetaDataListeners = new CopyOnWriteArrayList<>();

    public MediaMetadata mMediaMetadata;
    public int mPlaybackState;
    public Bitmap mArt;
    private String lastSavedPackageName = "";
    private volatile MediaSessionManager mMediaSessionManager;
    private MediaController mActiveController;
    private int mCurrentMediaArtColor = 0;
    private WallpaperColors mWallpaperColors = null;
    private Class<?> mColorSchemeClass = null;
    private Object mCurrentColorScheme = null;
    private Class<?> mOplusMediaControllerImpl = null, mOp;
    public Object mMediaData = null;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "OxygenCustomizer-AudioData");
        thread.setDaemon(true);
        return thread;
    });

    private final AtomicBoolean mUpdateInFlight = new AtomicBoolean(false);
    private final AtomicInteger mArtGeneration = new AtomicInteger(0);
    private final LruCache<String, MediaColorResult> mColorCache = new LruCache<>(MAX_COLOR_CACHE_SIZE);

    private volatile boolean mPeriodicRunning = false;
    private volatile long mLastErrorLogTime = 0L;

    private final Runnable periodicTask = new Runnable() {
        @Override
        public void run() {
            if (!mPeriodicRunning) return;
            updateMediaController();
            if (!mMediaMetaDataListeners.isEmpty()) {
                mainHandler.postDelayed(this, 1000);
            } else {
                mPeriodicRunning = false;
            }
        }
    };

    private final MediaController.Callback mediaControllerCallback = new MediaController.Callback() {
        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            try {
                AudioDataProvider self = instance != null ? instance : AudioDataProvider.this;
                self.mMediaData = self.selectPlayingOnes();
                self.setArtWork();
                if (self.mMediaMetadata != metadata) {
                    self.mMediaMetadata = metadata;
                    self.onMediaMetadataChanged();
                }
            } catch (Throwable t) {
                logError("MediaController.onMetadataChanged", t);
            }
        }

        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            try {
                AudioDataProvider self = instance != null ? instance : AudioDataProvider.this;
                self.mMediaData = self.selectPlayingOnes();
                if (state != null) {
                    self.mPlaybackState = state.getState();
                }
                self.onPlaybackStateChanged();
                if (self.mPlaybackState == PlaybackState.STATE_NONE) {
                    self.mArt = null;
                }
            } catch (Throwable t) {
                logError("MediaController.onPlaybackStateChanged", t);
            }
        }
    };

    public AudioDataProvider(Context context) {
        super(context);
        instance = this;
    }

    public static void registerInfoCallback(AudioInfoCallbacks callback) {
        if (instance == null || callback == null) return;
        if (!instance.mInfoCallbacks.contains(callback)) {
            instance.mInfoCallbacks.add(callback);
        }
    }

    public static void unregisterInfoCallback(AudioInfoCallbacks callback) {
        if (instance == null || callback == null) return;
        instance.mInfoCallbacks.remove(callback);
    }

    public void onPlaybackStateChanged() {
        for (MediaMetadataListener callback : mMediaMetaDataListeners) {
            try {
                callback.onPlaybackStateChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    public void onMediaMetadataChanged() {
        for (MediaMetadataListener callback : mMediaMetaDataListeners) {
            try {
                callback.onMediaMetadataChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    public void onMediaColorsChanged(int mediaColor, WallpaperColors wallpaperColors) {
        mCurrentMediaArtColor = mediaColor;
        mWallpaperColors = wallpaperColors;
        for (MediaMetadataListener callback : mMediaMetaDataListeners) {
            try {
                callback.onMediaColorsChanged(mCurrentMediaArtColor, mWallpaperColors, mCurrentColorScheme);
            } catch (Throwable ignored) {
            }
        }
    }

    private void startPeriodicUpdate() {
        if (mPeriodicRunning || mMediaMetaDataListeners.isEmpty()) return;
        mPeriodicRunning = true;
        mainHandler.removeCallbacks(periodicTask);
        mainHandler.post(periodicTask);
    }

    private void stopPeriodicUpdate() {
        mPeriodicRunning = false;
        mainHandler.removeCallbacks(periodicTask);
    }

    public static void registerMediaMetadataListener(MediaMetadataListener listener) {
        if (instance == null || listener == null) return;
        boolean wasEmpty = instance.mMediaMetaDataListeners.isEmpty();
        if (!instance.mMediaMetaDataListeners.contains(listener)) {
            instance.mMediaMetaDataListeners.add(listener);
        }
        if (wasEmpty) {
            instance.startPeriodicUpdate();
        }
    }

    public static void unregisterMediaMetadataListener(MediaMetadataListener listener) {
        if (instance == null || listener == null) return;
        instance.mMediaMetaDataListeners.remove(listener);
        if (instance.mMediaMetaDataListeners.isEmpty()) {
            instance.stopPeriodicUpdate();
            instance.safeUnregisterControllerCallback(instance.mActiveController);
            instance.mActiveController = null;
        }
    }

    public static int getPlaybackState() {
        return instance != null ? instance.mPlaybackState : PlaybackState.STATE_NONE;
    }

    public static MediaMetadata getStoredMediaMetadata() {
        return instance != null ? instance.mMediaMetadata : null;
    }

    public static Bitmap getArt() {
        return instance != null ? instance.mArt : null;
    }

    @Override
    public void updatePrefs(String... Key) {}

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {

        mMediaSessionManager = mContext.getSystemService(MediaSessionManager.class);
        ReflectedClass colorScheme = ReflectedClass.of("com.android.systemui.monet.ColorScheme");
        mColorSchemeClass = colorScheme.getClazz();

        // Stole method from KeyguardSliceProvider
        ReflectedClass KeyguardSliceProvider = ReflectedClass.of("com.android.systemui.keyguard.KeyguardSliceProvider");
        KeyguardSliceProvider
                .before("onPrimaryMetadataOrStateChanged")
                        .run(param -> {
                            try {
                                MediaMetadata metaData = (MediaMetadata) param.args[0];
                                if (mMediaMetadata != metaData) {
                                    mMediaMetadata = metaData;
                                    setArtWork();
                                }
                                mPlaybackState = (int) param.args[1];
                                onPrimaryMetadataOrStateChanged((int) param.args[1]);
                            } catch (Throwable t) {
                                logError("KeyguardSliceProvider.onPrimaryMetadataOrStateChanged", t);
                            }
                        });

        // OplusQsMediaUtil
        try {
            ReflectedClass OplusQsMediaUtil = ReflectedClass.of("com.oplus.systemui.qs.media.OplusQsMediaUtil", lpparam.classLoader);
            mOplusMediaControllerImpl = OplusQsMediaUtil.getClazz();
        } catch (Throwable ignored) {}

        ReflectedClass OplusMediaControllerImpl = ReflectedClass.of(
                "com.oplus.systemui.media.controls.pipeline.OplusMediaDataManagerExImpl", // OOS 16.0.7+
                "com.oplus.systemui.media.OplusMediaControllerImpl");
        OplusMediaControllerImpl
                .after("onMediaDataLoaded")
                .run(param -> {
                    try {
                        mMediaData = param.args[2];
                        onMediaMetadataChanged();
                        setArtWork();
                    } catch (Throwable t) {
                        logError("OplusMediaControllerImpl.onMediaDataLoaded", t);
                    }
                });

        ReflectedClass.ReflectionConsumer mediaDataRemove = param -> {
            try {
                mMediaData = instance.selectPlayingOnes();
            } catch (Throwable ignored) {
            }
            try {
                onMediaMetadataChanged();
            } catch (Throwable ignored) {
            }
            mArt = null;
        };

        OplusMediaControllerImpl
                .after("dispatchMediaDataOnRemove")
                .run(mediaDataRemove);

        ReflectedClass OplusMediaDataFilterExImpl = ReflectedClass.ofIfPossible("com.oplus.systemui.media.OplusMediaDataFilterExImpl"); //OOS16.0.7+
        OplusMediaDataFilterExImpl
                .after("dispatchMediaDataOnRemove")
                .run(mediaDataRemove);

    }

    @Override
    public boolean listensTo(String packageName) {
        return listenPackage.equals(packageName);
    }

    private void onPrimaryMetadataOrStateChanged(int state) {
        for (AudioInfoCallbacks callback : mInfoCallbacks) {
            try {
                callback.onPrimaryMetadataOrStateChanged(state);
            } catch (Throwable ignored) {
            }
        }
    }

    private void setArtWork() {
        final MediaMetadata mediaMetadata = mMediaMetadata;
        final Object mediaData;
        try {
            mediaData = selectPlayingOnes();
        } catch (Throwable t) {
            logError("setArtWork.selectPlayingOnes", t);
            return;
        }
        final int generation = mArtGeneration.incrementAndGet();

        mExecutor.execute(() -> {
            Bitmap art = extractArtwork(mediaMetadata, mediaData);
            MediaColorResult colorResult = null;
            if (art != null) {
                try {
                    String key = buildArtKey(mediaMetadata, art);
                    colorResult = computeMediaColors(art, key);
                } catch (Throwable t) {
                    logError("setArtWork.computeMediaColors", t);
                }
            }
            final Bitmap finalArt = art;
            final MediaColorResult finalColors = colorResult;
            mainHandler.post(() -> {
                if (generation != mArtGeneration.get()) return;
                mArt = finalArt;
                if (finalArt != null && finalColors != null) {
                    if (finalColors.wallpaperColors.equals(mWallpaperColors) && mCurrentColorScheme != null) {
                        return;
                    }
                    mCurrentColorScheme = finalColors.colorScheme;
                    onMediaColorsChanged(finalColors.mediaColor, finalColors.wallpaperColors);
                }
            });
        });
    }

    private Bitmap extractArtwork(MediaMetadata mediaMetadata, Object mediaData) {
        Bitmap art = null;
        try {
            if (mediaMetadata != null) {
                art = mediaMetadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (art == null) {
                    art = mediaMetadata.getBitmap(MediaMetadata.METADATA_KEY_ART);
                }
                if (art == null) {
                    art = mediaMetadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                }
            }
            if (art == null && mediaData != null) {
                Icon artIcon = (Icon) callMethod(mediaData, "getArtwork");
                if (artIcon != null) {
                    art = DrawableConverter.drawableToBitmap(artIcon.loadDrawable(mContext));
                }
            }
        } catch (Throwable t) {
            logError("extractArtwork", t);
        }
        return art;
    }

    private String buildArtKey(MediaMetadata metadata, Bitmap art) {
        if (metadata == null || art == null) {
            return "art:" + System.identityHashCode(art) + ":" + (art != null ? art.getWidth() + "x" + art.getHeight() : "0");
        }
        return "meta:" + Objects.toString(metadata.getText(MediaMetadata.METADATA_KEY_MEDIA_ID), "")
                + "|" + Objects.toString(metadata.getText(MediaMetadata.METADATA_KEY_TITLE), "")
                + "|" + Objects.toString(metadata.getText(MediaMetadata.METADATA_KEY_ARTIST), "")
                + "|" + Objects.toString(metadata.getText(MediaMetadata.METADATA_KEY_ALBUM), "")
                + "|" + MetadataNumberKey(metadata, MediaMetadata.METADATA_KEY_TRACK_NUMBER)
                + "|" + MetadataNumberKey(metadata, MediaMetadata.METADATA_KEY_DISC_NUMBER)
                + "|" + art.getWidth() + "x" + art.getHeight();
    }

    private static String MetadataNumberKey(MediaMetadata metadata, String key) {
        try {
            return String.valueOf(metadata.getLong(key));
        } catch (Throwable ignored) {
            return "0";
        }
    }

    private MediaColorResult computeMediaColors(Bitmap art, String key) {
        MediaColorResult cached = mColorCache.get(key);
        if (cached != null) return cached;

        Bitmap sample = null;
        try {
            sample = createSampleBitmap(art);
            WallpaperColors wallpaperColors = WallpaperColors.fromBitmap(sample);
            if (wallpaperColors == null) return null;

            Configuration config = mContext.getResources().getConfiguration();
            int currentNightMode = config.uiMode & Configuration.UI_MODE_NIGHT_MASK;
            boolean isDarkThemeOn = (currentNightMode == Configuration.UI_MODE_NIGHT_YES);

            Object colorScheme = null;
            try {
                if (mColorSchemeClass != null) {
                    if (Build.VERSION.SDK_INT >= 36) {
                        colorScheme = XposedHelpers.newInstance(mColorSchemeClass, wallpaperColors, isDarkThemeOn, 1);
                    } else {
                        colorScheme = XposedHelpers.newInstance(mColorSchemeClass, wallpaperColors, isDarkThemeOn);
                    }
                }
            } catch (Throwable t) {
                logError("computeMediaColors.ColorScheme", t);
            }
            if (colorScheme == null) return null;

            int mediaColor;
            if (Build.VERSION.SDK_INT == 33) {
                Palette palette = new Palette.Builder(sample).generate();
                mediaColor = palette != null ? palette.getDominantColor(Color.WHITE) : Color.WHITE;
            } else {
                Object accent = callMethod(colorScheme, "getAccent1");
                mediaColor = (int) callMethod(accent, isDarkThemeOn ? "getS100" : "getS800");
            }

            MediaColorResult result = new MediaColorResult(wallpaperColors, mediaColor, colorScheme);
            mColorCache.put(key, result);
            return result;
        } catch (Throwable t) {
            logError("computeMediaColors", t);
            return null;
        } finally {
            if (sample != null && sample != art && !sample.isRecycled()) {
                sample.recycle();
            }
        }
    }

    private Bitmap createSampleBitmap(Bitmap art) {
        int width = art.getWidth();
        int height = art.getHeight();
        int max = Math.max(width, height);
        if (max <= MAX_COLOR_SAMPLE_SIZE || max <= 0) {
            return art;
        }
        float scale = (float) MAX_COLOR_SAMPLE_SIZE / max;
        int newWidth = Math.max(1, Math.round(width * scale));
        int newHeight = Math.max(1, Math.round(height * scale));
        return Bitmap.createScaledBitmap(art, newWidth, newHeight, true);
    }

    public void updateMediaColors() {
        Bitmap art = instance != null ? instance.mArt : null;
        if (art == null) return;
        int generation = mArtGeneration.get();
        String key = buildArtKey(mMediaMetadata, art);
        mExecutor.execute(() -> {
            MediaColorResult result = computeMediaColors(art, key);
            mainHandler.post(() -> {
                if (generation != mArtGeneration.get()) return;
                if (result == null) return;
                if (result.wallpaperColors.equals(mWallpaperColors) && mCurrentColorScheme != null) return;
                mCurrentColorScheme = result.colorScheme;
                onMediaColorsChanged(result.mediaColor, result.wallpaperColors);
            });
        });
    }

    public static Object getColorScheme() {
        return instance != null ? instance.mCurrentColorScheme : null;
    }

    public static Object getMediaData() {
        return instance != null ? instance.mMediaData : null;
    }

    public static void refreshMediaData() {
        if (instance == null) return;
        try {
            instance.mMediaData = instance.selectPlayingOnes();
        } catch (Throwable ignored) {}
    }

    public static String getLastNonNullPackageName() {
        return instance != null ? instance.lastSavedPackageName : "";
    }

    private void notifyListeners() {
        // Store the last used media package name
        saveLastNonNullPackageName();
        for (MediaMetadataListener listener : mMediaMetaDataListeners) {
            try {
                listener.onMediaMetadataChanged();
            } catch (Throwable ignored) {
            }
            try {
                listener.onPlaybackStateChanged();
            } catch (Throwable ignored) {
            }
            try {
                listener.onMediaColorsChanged(mCurrentMediaArtColor, mWallpaperColors, mCurrentColorScheme);
            } catch (Throwable ignored) {
            }
        }
    }

    public void seekTo(long time) {
        try {
            MediaController controller = getActiveLocalMediaController();
            if (controller != null) {
                controller.getTransportControls().seekTo(time);
            }
        } catch (Throwable t) {
            logError("seekTo", t);
        }
    }

    public long getCurrentTime() {
        try {
            MediaController controller = getActiveLocalMediaController();
            if (controller != null) {
                PlaybackState state = safeGetPlaybackState(controller);
                if (state != null) {
                    return state.getPosition();
                }
            }
        } catch (Throwable t) {
            logError("getCurrentTime", t);
        }
        return 1L;
    }

    public static long getTotalDuration() {
        MediaMetadata metadata = getMediaMetadata();
        return (metadata != null) ? metadata.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L;
    }

    private void saveLastNonNullPackageName() {
        try {
            MediaController controller = getActiveLocalMediaController();
            String packageName = controller != null ? controller.getPackageName() : null;
            if (!TextUtils.isEmpty(packageName) && !packageName.equals(lastSavedPackageName)) {
                lastSavedPackageName = packageName;
            }
        } catch (Throwable ignored) {} // rare case when the controller is null while saving the package name
    }

    public void updateMediaController() {
        if (!mUpdateInFlight.compareAndSet(false, true)) return;
        mExecutor.execute(() -> {
            MediaController localController = null;
            try {
                localController = getActiveLocalMediaController();
            } catch (Throwable t) {
                logError("updateMediaController.discover", t);
            }
            final MediaController controller = localController;
            mainHandler.post(() -> {
                try {
                    applyActiveController(controller);
                } catch (Throwable t) {
                    logError("updateMediaController.apply", t);
                } finally {
                    mUpdateInFlight.set(false);
                }
            });
        });
    }

    private void applyActiveController(MediaController localController) {
        if (localController != null && !isControllerAlive(localController)) {
            localController = null;
        }
        if (localController != null && !sameSessions(mActiveController, localController)) {
            safeUnregisterControllerCallback(mActiveController);
            mActiveController = localController;
            if (!safeRegisterControllerCallback(mActiveController)) {
                mActiveController = null;
                return;
            }
            notifyListeners();
        } else if (localController == null && mActiveController != null) {
            safeUnregisterControllerCallback(mActiveController);
            mActiveController = null;
            notifyListeners();
        }
    }

    private boolean safeRegisterControllerCallback(MediaController controller) {
        if (controller == null) return false;
        try {
            controller.registerCallback(mediaControllerCallback, mainHandler);
            return true;
        } catch (Throwable t) {
            logError("registerCallback", t);
            return false;
        }
    }

    private void safeUnregisterControllerCallback(MediaController controller) {
        if (controller == null) return;
        try {
            controller.unregisterCallback(mediaControllerCallback);
        } catch (Throwable t) {
            logError("unregisterCallback", t);
        }
    }

    private boolean sameSessions(MediaController a, MediaController b) {
        if (a == b) {
            return true;
        }
        if (a == null) {
            return false;
        }
        if (b == null) {
            return false;
        }
        return a.equals(b);
    }

    private boolean isControllerAlive(MediaController controller) {
        if (controller == null) return false;
        MediaSession.Token token;
        try {
            token = controller.getSessionToken();
        } catch (Throwable t) {
            return false;
        }
        if (token == null) return false;
        try {
            Object binderObj = callMethod(token, "getBinder");
            if (!(binderObj instanceof IBinder)) return true;
            IBinder binder = (IBinder) binderObj;
            return binder.isBinderAlive() && binder.pingBinder();
        } catch (Throwable t) {
            // Hidden API unavailable: let the following controller calls handle failures safely.
            return true;
        }
    }

    private MediaController.PlaybackInfo safeGetPlaybackInfo(MediaController controller) {
        if (controller == null) return null;
        try {
            return controller.getPlaybackInfo();
        } catch (Throwable t) {
            logError("getPlaybackInfo", t);
            return null;
        }
    }

    private PlaybackState safeGetPlaybackState(MediaController controller) {
        if (controller == null) return null;
        try {
            return controller.getPlaybackState();
        } catch (Throwable t) {
            logError("getPlaybackState", t);
            return null;
        }
    }

    private String safeGetPackageName(MediaController controller) {
        if (controller == null) return null;
        try {
            return controller.getPackageName();
        } catch (Throwable t) {
            logError("getPackageName", t);
            return null;
        }
    }

    private MediaMetadata safeGetMetadata(MediaController controller) {
        if (controller == null) return null;
        try {
            return controller.getMetadata();
        } catch (Throwable t) {
            logError("getMetadata", t);
            return null;
        }
    }

    private MediaController getActiveLocalMediaController() {
        MediaController localController = null;
        try {
            MediaSessionManager manager = mMediaSessionManager;
            if (manager == null) return null;
            List<MediaController> activeSessions = manager.getActiveSessions(null);
            if (activeSessions == null) return null;
            List<String> remoteMediaSessionLists = new java.util.ArrayList<>();
            for (MediaController controller : activeSessions) {
                if (controller == null || !isControllerAlive(controller)) {
                    continue;
                }
                MediaController.PlaybackInfo playbackInfo = safeGetPlaybackInfo(controller);
                if (playbackInfo == null) {
                    continue;
                }
                PlaybackState playbackState = safeGetPlaybackState(controller);
                if (playbackState == null) {
                    continue;
                }
                if (playbackState.getState() != PlaybackState.STATE_PLAYING) {
                    continue;
                }
                String packageName = safeGetPackageName(controller);
                if (TextUtils.isEmpty(packageName)) {
                    continue;
                }
                if (playbackInfo.getPlaybackType() == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE) {
                    if (localController != null && packageName.equals(safeGetPackageName(localController))) {
                        localController = null;
                    }
                    if (!remoteMediaSessionLists.contains(packageName)) {
                        remoteMediaSessionLists.add(packageName);
                    }
                    continue;
                }
                if (playbackInfo.getPlaybackType() == MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL) {
                    if (localController == null && !remoteMediaSessionLists.contains(packageName)) {
                        localController = controller;
                    }
                }
            }
        } catch (Throwable t) {
            logError("getActiveLocalMediaController", t);
            return null;
        }
        return localController;
    }

    public static Bitmap getMediaBitmap() {
        MediaMetadata metadata = getMediaMetadata();
        if (metadata != null) {
            Bitmap bitmap = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (bitmap != null) {
                return bitmap;
            }
            bitmap = metadata.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (bitmap != null) {
                return bitmap;
            }
            return metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        }
        return null;
    }

    public static MediaMetadata getMediaMetadata() {
        if (instance == null) return null;
        MediaController controller = instance.getActiveLocalMediaController();
        return instance.safeGetMetadata(controller);
    }

    public int getMediaColor() {
        return mCurrentMediaArtColor;
    }

    public boolean isMediaControllerAvailable() {
        MediaController controller = getActiveLocalMediaController();
        return controller != null && !TextUtils.isEmpty(safeGetPackageName(controller));
    }

    public static boolean isMediaPlaying() {
        if (instance == null) return false;
        try {
            return instance.isMediaControllerAvailable()
                    && instance.getMediaControllerPlaybackState(instance.getActiveLocalMediaController()) == PlaybackState.STATE_PLAYING;
        } catch (Throwable t) {
            instance.logError("isMediaPlaying", t);
            return false;
        }
    }

    public int getMediaControllerPlaybackState(MediaController controller) {
        if (controller == null) return PlaybackState.STATE_NONE;
        try {
            PlaybackState state = safeGetPlaybackState(controller);
            return state != null ? state.getState() : PlaybackState.STATE_NONE;
        } catch (Throwable ignored) {
            // PlaybackState changed state while checking
            return PlaybackState.STATE_NONE;
        }
    }

    public PlaybackState getMediaControllerPlaybackState() {
        try {
            MediaController controller = getActiveLocalMediaController();
            return safeGetPlaybackState(controller);
        } catch (Throwable t) {
            logError("getMediaControllerPlaybackState", t);
            return null;
        }
    }

    private Object selectPlayingOnes() {
        try {
            if (mOplusMediaControllerImpl != null)
                return callStaticMethod(mOplusMediaControllerImpl, "selectPlayingOnes");
        } catch (Throwable t) {
            logError("selectPlayingOnes", t);
        }
        return null;
    }

    private synchronized void logError(String where, Throwable t) {
        long now = SystemClock.elapsedRealtime();
        if (now - mLastErrorLogTime < ERROR_LOG_INTERVAL_MS) return;
        mLastErrorLogTime = now;
        XposedBridge.log("AudioDataProvider Error (" + where + "): " + Log.getStackTraceString(t));
    }

    private void dispatchMediaKeyWithWakeLockToMediaSession(final int keycode) {
        Intent keyIntent = new Intent(Intent.ACTION_MEDIA_BUTTON, null);
        KeyEvent keyEvent = new KeyEvent(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, keycode, 0);
        keyIntent.putExtra(Intent.EXTRA_KEY_EVENT, keyEvent);
        KeyEvent mediaEvent = new KeyEvent(KeyEvent.ACTION_DOWN, keycode);
        SystemUtils.AudioManager().dispatchMediaKeyEvent(mediaEvent);

        mediaEvent = KeyEvent.changeAction(mediaEvent, KeyEvent.ACTION_UP);
        keyIntent.putExtra(Intent.EXTRA_KEY_EVENT, keyEvent);
        SystemUtils.AudioManager().dispatchMediaKeyEvent(mediaEvent);

    }

    public void prevSong() {
        dispatchMediaKeyWithWakeLockToMediaSession(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
    }

    public void nextSong() {
        dispatchMediaKeyWithWakeLockToMediaSession(KeyEvent.KEYCODE_MEDIA_NEXT);
    }

    public void toggleMediaPlaybackState() {
        if (isMediaPlaying()) {
            dispatchMediaKeyWithWakeLockToMediaSession(KeyEvent.KEYCODE_MEDIA_PAUSE);
        } else {
            dispatchMediaKeyWithWakeLockToMediaSession(KeyEvent.KEYCODE_MEDIA_PLAY);
        }
        onPlaybackStateChanged();
    }

    private static final class MediaColorResult {
        final WallpaperColors wallpaperColors;
        final int mediaColor;
        final Object colorScheme;

        MediaColorResult(WallpaperColors wallpaperColors, int mediaColor, Object colorScheme) {
            this.wallpaperColors = wallpaperColors;
            this.mediaColor = mediaColor;
            this.colorScheme = colorScheme;
        }
    }

    public interface AudioInfoCallbacks {
        void onPrimaryMetadataOrStateChanged(int state);
    }

    public interface MediaMetadataListener {
        void onMediaMetadataChanged();
        void onPlaybackStateChanged();
        void onMediaColorsChanged(int mediaColor, WallpaperColors wallpaperColors, Object colorScheme);
    }
}
