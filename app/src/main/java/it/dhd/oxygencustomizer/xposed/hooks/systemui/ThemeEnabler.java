package it.dhd.oxygencustomizer.xposed.hooks.systemui;

import static de.robv.android.xposed.XposedBridge.hookAllMethods;
import static de.robv.android.xposed.XposedHelpers.findClass;
import static it.dhd.oxygencustomizer.utils.Constants.Packages.SYSTEM_UI;
import static it.dhd.oxygencustomizer.xposed.XPrefs.Xprefs;

import android.annotation.SuppressLint;
import android.content.Context;

import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.callbacks.XC_LoadPackage;
import it.dhd.oxygencustomizer.xposed.XPLauncher;
import it.dhd.oxygencustomizer.xposed.XposedMods;
import it.dhd.oxygencustomizer.xposed.utils.toolkit.ReflectedClass;

public class ThemeEnabler extends XposedMods {

    private static final String listenPackage = SYSTEM_UI;
    @SuppressLint("StaticFieldLeak")
    private static ThemeEnabler instance = null;
    private final ArrayList<OnThemeChangedListener> mThemeChangedListeners = new ArrayList<>();
    private int themeNum = -1;
    private String mLastAppliedTheme = null;

    public ThemeEnabler(Context context) {
        super(context);
        instance = this;
    }

    public static void registerThemeChangedListener(ThemeEnabler.OnThemeChangedListener listener) {
        if (instance == null || listener == null) return;
        synchronized (instance.mThemeChangedListeners) {
            if (!instance.mThemeChangedListeners.contains(listener)) {
                instance.mThemeChangedListeners.add(listener);
            }
        }
    }

    /**
     * @noinspection unused
     */
    public static void unRegisterThemeChangedListener(OnThemeChangedListener listener) {
        if (instance == null || listener == null) return;
        synchronized (instance.mThemeChangedListeners) {
            instance.mThemeChangedListeners.remove(listener);
        }
    }

    @Override
    public void updatePrefs(String... Key) {
        if (Xprefs == null) return;
        int newThemeNum = -1;
        for (int i = 0; i < Xprefs.getInt("UiStylesThemes", 0); i++) {
            if (Xprefs.getBoolean("OxygenCustomizerComponentTH" + (i + 1) + ".overlay", false)) {
                newThemeNum = (i + 1);
            } else {
                newThemeNum = -1;
            }
        }
        if (newThemeNum != themeNum) {
            themeNum = newThemeNum;
            mLastAppliedTheme = null;
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        // System UI Got Restarted, Re-Apply Theme
        enableTheme();

        // Get monet change so we can apply theme
        try {
            ReflectedClass ScrimController = ReflectedClass.of("com.android.systemui.statusbar.phone.ScrimController");
            ScrimController
                    .after("updateThemeColors")
                    .run(param -> {
                        enableTheme();
                        notifyThemeChanged();
                    });
        } catch (Throwable ignored) {
        }

        try {
            ReflectedClass NotificationPanelViewController = ReflectedClass.of("com.android.systemui.shade.NotificationPanelViewController");
            NotificationPanelViewController
                    .after("onThemeChanged")
                    .run(param -> {
                        enableTheme();
                        notifyThemeChanged();
                    });
        } catch (Throwable ignored) {
        }

    }

    private void enableTheme() {
        if (themeNum == -1) return;
        String overlay = "OxygenCustomizerComponentTH" + themeNum + ".overlay";
        if (XPLauncher.isRootProxyConnected() && overlay.equals(mLastAppliedTheme)) return;
        mLastAppliedTheme = overlay;
        XPLauncher.enqueueProxyCommand(proxy -> proxy.applyTheme(overlay));
    }

    private void notifyThemeChanged() {
        List<OnThemeChangedListener> snapshot;
        synchronized (mThemeChangedListeners) {
            if (mThemeChangedListeners.isEmpty()) return;
            snapshot = new ArrayList<>(mThemeChangedListeners);
        }
        for (ThemeEnabler.OnThemeChangedListener listener : snapshot) {
            try {
                listener.onThemeChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public boolean listensTo(String packageName) {
        return listenPackage.equals(packageName);
    }

    public interface OnThemeChangedListener {
        void onThemeChanged();
    }
}
