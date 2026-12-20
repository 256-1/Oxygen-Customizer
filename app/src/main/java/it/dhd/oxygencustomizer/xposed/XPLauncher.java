package it.dhd.oxygencustomizer.xposed;

import static de.robv.android.xposed.XposedBridge.hookAllMethods;
import static de.robv.android.xposed.XposedBridge.log;
import static de.robv.android.xposed.XposedHelpers.findAndHookMethod;
import static de.robv.android.xposed.XposedHelpers.findClass;
import static it.dhd.oxygencustomizer.BuildConfig.APPLICATION_ID;
import static it.dhd.oxygencustomizer.xposed.XPrefs.Xprefs;
import static it.dhd.oxygencustomizer.xposed.utils.BootLoopProtector.isBootLooped;
import static it.dhd.oxygencustomizer.xposed.utils.SystemUtils.sleep;

import android.annotation.SuppressLint;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import it.dhd.oxygencustomizer.BuildConfig;
import it.dhd.oxygencustomizer.IRootProviderProxy;
import it.dhd.oxygencustomizer.R;
import it.dhd.oxygencustomizer.utils.Constants;
import it.dhd.oxygencustomizer.xposed.utils.SystemUtils;

public class XPLauncher implements ServiceConnection {

    public static boolean isChildProcess = false;
    public static String processName = "";

    public static ArrayList<XposedMods> runningMods = new ArrayList<>();
    public Context mContext = null;

    private static IRootProviderProxy rootProxyIPC;
    private static final int MAX_PROXY_QUEUE_SIZE = 64;
    private static final Queue<ProxyRunnable> proxyQueue = new LinkedList<>();
    private static final AtomicBoolean prefsRetryScheduled = new AtomicBoolean(false);
    private static final AtomicBoolean prefsLoaded = new AtomicBoolean(false);
    private static final AtomicBoolean rootConnectScheduled = new AtomicBoolean(false);
    private static final ScheduledExecutorService PREF_RETRY_EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "OxygenCustomizer-PrefsRetry");
        thread.setDaemon(true);
        return thread;
    });
    private static final long MAX_PREFS_RETRY_DELAY_SECONDS = 60L;
    @SuppressLint("StaticFieldLeak")
    static XPLauncher instance;

    /**
     * @noinspection FieldCanBeLocal
     */
    public XPLauncher() {
        instance = this;
    }

    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        try {
            isChildProcess = lpparam.processName.contains(":");
            processName = lpparam.processName;
        } catch (Throwable ignored) {
            isChildProcess = false;
        }


        if (lpparam.packageName.equals(Constants.Packages.FRAMEWORK)) {
            log("[ Oxygen Customizer - XPLauncher ] packageName Framework: " + lpparam.packageName);
            Class<?> PhoneWindowManager = findClass("com.android.server.policy.PhoneWindowManager", lpparam.classLoader);
            hookAllMethods(PhoneWindowManager, "init", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    log("[ Oxygen Customizer - XPLauncher ] packageName Framework: PhoneWindowManager init ");
                    try {
                        log("[ Oxygen Customizer - XPLauncher ] mContext null? " + (mContext == null));
                        if (param.args[0] instanceof Context && mContext == null) {
                            log("[ Oxygen Customizer - XPLauncher ] PhoneWindowManager param.args[0] instanceof Context");
                            mContext = (Context) param.args[0];
                            log("[ Oxygen Customizer - XPLauncher ] PhoneWindowManager Context null? " + (mContext == null));

                            ResourceManager.modRes = mContext.createPackageContext(APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
                                    .getResources();

                            XPrefs.init(mContext);
                        }
                        CompletableFuture.runAsync(() -> loadWhenPrefsReady(lpparam));
                    } catch (Throwable t) {
                        log("[ Oxygen Customizer - XPLauncher ] fault in PhoneWindowManager: " + t);
                    }
                }
            });
        } else {
            findAndHookMethod(Instrumentation.class, "newApplication", ClassLoader.class, String.class, Context.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        if (mContext == null || lpparam.packageName.equals(Constants.Packages.TELECOM_SERVER_PACKAGE)) { //telecom service launches as a secondary process in framework, but has its own package name. context is not null when it loads
                            if (Build.VERSION.SDK_INT >= 35 && lpparam.packageName.equals(Constants.Packages.TELECOM_SERVER_PACKAGE)) return;
                            if (param.args[2] == null) return;
                            if (!(param.args[2] instanceof Context)) return;
                            mContext = (Context) param.args[2];

                            ResourceManager.modRes = mContext.createPackageContext(APPLICATION_ID, Context.CONTEXT_IGNORE_SECURITY)
                                    .getResources();

                            XPrefs.init(mContext);

                            loadWhenPrefsReady(lpparam);
                        }
                    } catch (Throwable t) {
                        // Context is null
                        log("[ Oxygen Customizer - XPLauncher ] Instrumentation error in newApplication: " + t);
                    }
                }
            });
        }
    }

    private void onXPrefsReady(XC_LoadPackage.LoadPackageParam lpparam) {
        if (isBootLooped(lpparam.packageName)) {
            log(String.format("Oxygen Customizer: Possible bootloop in %s. Will not load for now", lpparam.packageName));
            return;
        }

        new SystemUtils(mContext);

        loadModpacks(lpparam);
    }

    private void loadModpacks(XC_LoadPackage.LoadPackageParam lpparam) {
        if (Arrays.asList(ResourceManager.modRes.getStringArray(R.array.root_requirement)).contains(lpparam.packageName)) {
            log("Root required package: " + lpparam.packageName);
            forceConnectRootService();
        }
        for (Class<? extends XposedMods> mod : ModPacks.getMods(lpparam.packageName)) {
            try {
                XposedMods instance = mod.getConstructor(Context.class).newInstance(mContext);
                if (!instance.listensTo(lpparam.packageName)) continue;
                try {
                    instance.updatePrefs();
                } catch (Throwable ignored) {
                }
                instance.initResources();
                instance.handleLoadPackageInternal(lpparam);
                runningMods.add(instance);
            } catch (Throwable T) {
                log("Start Error Dump - Occurred in " + mod.getName());
                log(T);
            }
        }
    }

    private static boolean arePrefsReady() {
        if (XPrefs.Xprefs == null) return false;
        try {
            Xprefs.getBoolean("LoadTestBooleanValue", false);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void loadWhenPrefsReady(XC_LoadPackage.LoadPackageParam lpparam) {
        if (arePrefsReady()) {
            finishLoading(lpparam);
            return;
        }
        log("Oxygen Customizer: preferences provider unavailable for " + lpparam.packageName
                + ", retrying in background with backoff");
        schedulePrefsRetry(lpparam, 1);
    }

    private void schedulePrefsRetry(XC_LoadPackage.LoadPackageParam lpparam, int attempt) {
        if (!prefsRetryScheduled.compareAndSet(false, true)) return;
        int exponent = Math.min(Math.max(attempt - 1, 0), 6);
        long delaySeconds = Math.min(MAX_PREFS_RETRY_DELAY_SECONDS, 1L << exponent);
        PREF_RETRY_EXECUTOR.schedule(() -> {
            prefsRetryScheduled.set(false);
            if (arePrefsReady()) {
                log("Oxygen Customizer: preferences provider available again after attempt " + attempt);
                finishLoading(lpparam);
                return;
            }
            int nextAttempt = attempt + 1;
            if (attempt < 4 || attempt % 10 == 0) {
                log("Oxygen Customizer: preferences provider still unavailable (attempt " + attempt
                        + "), next retry in background");
            }
            schedulePrefsRetry(lpparam, nextAttempt);
        }, delaySeconds, TimeUnit.SECONDS);
    }

    private void finishLoading(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!prefsLoaded.compareAndSet(false, true)) return;
        Runnable load = () -> {
            try {
                log("Oxygen Customizer Version: " + BuildConfig.VERSION_NAME + " package: " + lpparam.packageName + " loaded");
                onXPrefsReady(lpparam);
            } catch (Throwable t) {
                log("Oxygen Customizer: failed to finish loading for " + lpparam.packageName);
                log(t);
            }
        };
        boolean isFramework = Constants.Packages.FRAMEWORK.equals(lpparam.packageName);
        if (!isFramework && Looper.myLooper() != Looper.getMainLooper()) {
            new Handler(Looper.getMainLooper()).post(load);
        } else {
            load.run();
        }
    }

    private void forceConnectRootService() {
        if (instance == null || instance.mContext == null) return;
        if (!rootConnectScheduled.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                while (SystemUtils.UserManager() == null
                        || !SystemUtils.UserManager().isUserUnlocked()) //device is still CE encrypted
                {
                    if (rootProxyIPC != null) return;
                    sleep(2000);
                }
                sleep(5000); //wait for the unlocked account to settle down a bit

                while (rootProxyIPC == null && instance != null && instance.mContext != null) {
                    connectRootService();
                    sleep(5000);
                }
            } catch (Throwable t) {
                log(t);
            } finally {
                rootConnectScheduled.set(false);
                if (rootProxyIPC == null && instance != null && instance.mContext != null) {
                    PREF_RETRY_EXECUTOR.schedule(() -> {
                        if (instance != null && rootProxyIPC == null) {
                            instance.forceConnectRootService();
                        }
                    }, 5, TimeUnit.SECONDS);
                }
            }
        }, "OxygenCustomizer-RootConnect").start();
    }

    private void connectRootService() {
        try {
            if (mContext == null) return;
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(APPLICATION_ID, APPLICATION_ID + ".services.RootProviderProxy"));
            mContext.bindService(intent, instance, Context.BIND_AUTO_CREATE | Context.BIND_ADJUST_WITH_ACTIVITY);
        } catch (Throwable t) {
            log(t);
        }
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        rootProxyIPC = IRootProviderProxy.Stub.asInterface(service);
        synchronized (proxyQueue) {
            while (!proxyQueue.isEmpty()) {
                try {
                    Objects.requireNonNull(proxyQueue.poll()).run(rootProxyIPC);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        rootProxyIPC = null;

        forceConnectRootService();
    }

    public static boolean isRootProxyConnected() {
        return rootProxyIPC != null;
    }

    public static void enqueueProxyCommand(ProxyRunnable runnable) {
        if (runnable == null) return;
        if (rootProxyIPC != null) {
            try {
                runnable.run(rootProxyIPC);
                return;
            } catch (RemoteException e) {
                rootProxyIPC = null;
            } catch (Throwable ignored) {
                return;
            }
        }
        synchronized (proxyQueue) {
            if (proxyQueue.size() >= MAX_PROXY_QUEUE_SIZE) {
                proxyQueue.poll();
            }
            proxyQueue.add(runnable);
        }
        if (instance != null) {
            instance.forceConnectRootService();
        }
    }

    public interface ProxyRunnable {
        void run(IRootProviderProxy proxy) throws RemoteException;
    }

}
