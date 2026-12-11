/*
 * SPDX-FileCopyrightText: 2025-2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.device.settings.display;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.DisplayAddress;
import android.view.SurfaceControl;

import androidx.preference.PreferenceManager;

import org.lineageos.device.settings.Constants;
import org.lineageos.device.settings.utils.FileUtils;

/**
 * Controls ADFR / LTPO panel self-refresh floor via /sys/kernel/oplus_display/min_fps.
 *
 * On AA577, the kernel clamps 0 up to 120 in STANDARD_ADFR/MFR mode, so "1" is written
 * to allow dynamic self-refresh (20Hz active floor, 1Hz idle) and "120" to pin fixed.
 * Because oplus_adfr_status_reset() resets sa_min_fps to the mode rate on panel enable
 * and timing switches (often 10-30ms after DisplayManager fires onDisplayChanged),
 * scheduleApply() debounces re-application slightly past the kernel reset.
 *
 * SurfaceFlinger also downgrades 120/90 -> 60Hz silently on idle (emitEvent = false),
 * which triggers a kernel HWC timing switch without notifying DisplayListener and leaves
 * DisplayManager at 120Hz (so the subsequent 60 -> 120Hz return is also suppressed).
 * We watch SurfaceControl.getDynamicDisplayInfo() (no sysfs read / no dmesg spam) while
 * the panel is ON above its minimum refresh rate or while SF and DisplayManager disagree,
 * and stop all timers as soon as both agree at the base rate or the screen turns off.
 */
public class LtpoController {
    private static final String TAG = "LtpoController";

    public static final String MIN_FPS_ADAPTIVE = "1";
    public static final String MIN_FPS_FIXED = "120";

    private static final long MODE_SWITCH_SETTLE_MS = 150L;
    private static final long IDLE_DROP_CHECK_MS = 1350L;
    private static final long DESYNC_WATCH_MS = 1000L;
    private static final long SCREEN_ON_BACKUP_DELAY_MS = 250L;

    private static LtpoController sInstance;

    private final Context mContext;
    private final SharedPreferences mSharedPrefs;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mApplyRunnable = this::apply;
    private final Runnable mIdleDropCheckRunnable = this::checkSilentIdleDrop;

    private DisplayManager.DisplayListener mDisplayListener;
    private ContentObserver mMinRefreshRateObserver;
    private long mPhysicalDisplayId = DisplayAddress.INVALID_DISPLAY_ID;
    private int mLastSfModeId = -1;
    private int mLastDisplayState = Display.STATE_UNKNOWN;
    private float mMinSupportedRefreshRate = 60f;
    private float mLastModeRefreshRate = -1f;
    private float mLastRefreshRate = -1f;

    private LtpoController(Context context) {
        mContext = context.getApplicationContext();
        mSharedPrefs = PreferenceManager.getDefaultSharedPreferences(mContext);
    }

    public static synchronized LtpoController getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new LtpoController(context);
        }
        return sInstance;
    }

    public boolean isSupported() {
        return FileUtils.isFileWritable(Constants.NODE_ADFR_MIN_FPS);
    }

    public boolean isLtpoEnabled() {
        return mSharedPrefs.getBoolean(Constants.KEY_LTPO_ENABLED, true);
    }

    public synchronized boolean setLtpoEnabled(boolean enabled) {
        if (!isSupported()) {
            Log.w(TAG, "LTPO min_fps node is not writable");
            return false;
        }
        mHandler.removeCallbacks(mApplyRunnable);
        mSharedPrefs.edit().putBoolean(Constants.KEY_LTPO_ENABLED, enabled).commit();
        boolean ok = apply();
        DisplayModeController.getInstance(mContext).requestTileListening(LtpoTile.class);
        if (enabled && mDisplayListener != null) {
            syncModeWatcherFromDisplay();
        } else {
            cancelIdleDropCheck();
        }
        return ok;
    }

    public void scheduleApply(long delayMs) {
        mHandler.removeCallbacks(mApplyRunnable);
        mHandler.postDelayed(mApplyRunnable, delayMs);
    }

    public synchronized boolean apply() {
        if (!isSupported()) {
            return false;
        }
        if (HbmController.getInstance(mContext).isHbmEnabled()) {
            if (Constants.DEBUG) {
                Log.d(TAG, "HBM is active; keeping min_fps pinned until HBM release");
            }
            return true;
        }
        String target = isLtpoEnabled() ? MIN_FPS_ADAPTIVE : MIN_FPS_FIXED;
        boolean ok = FileUtils.writeLine(Constants.NODE_ADFR_MIN_FPS, target);
        if (!ok) {
            Log.w(TAG, "Failed to write " + target + " to " + Constants.NODE_ADFR_MIN_FPS);
        } else if (Constants.DEBUG) {
            Log.i(TAG, "Applied min_fps=" + target + " (ltpo=" + isLtpoEnabled() + ")");
        }
        return ok;
    }

    public synchronized void onScreenOff() {
        mLastDisplayState = Display.STATE_OFF;
        mHandler.removeCallbacks(mApplyRunnable);
        cancelIdleDropCheck();
    }

    public synchronized void onScreenOn() {
        mLastDisplayState = Display.STATE_ON;
        apply();
        scheduleApply(SCREEN_ON_BACKUP_DELAY_MS);
        syncModeWatcherFromDisplay();
    }

    public synchronized void onHbmReleased() {
        apply();
        if (mDisplayListener == null) {
            return;
        }
        syncModeWatcherFromDisplay();
    }

    private long resolvePhysicalDisplayId(Display display) {
        if (mPhysicalDisplayId != DisplayAddress.INVALID_DISPLAY_ID) {
            return mPhysicalDisplayId;
        }
        if (display != null) {
            DisplayAddress addr = display.getAddress();
            if (addr != null) {
                long id = addr.getPhysicalDisplayId();
                if (id != DisplayAddress.INVALID_DISPLAY_ID) {
                    mPhysicalDisplayId = id;
                }
            }
        }
        return mPhysicalDisplayId;
    }

    private SurfaceControl.DynamicDisplayInfo queryDynamicDisplayInfo(Display display) {
        long id = resolvePhysicalDisplayId(display);
        if (id == DisplayAddress.INVALID_DISPLAY_ID) {
            return null;
        }
        SurfaceControl.DynamicDisplayInfo info;
        try {
            info = SurfaceControl.getDynamicDisplayInfo(id);
        } catch (Exception e) {
            return null;
        }
        if (info != null && info.supportedDisplayModes != null
                && info.supportedDisplayModes.length > 0) {
            float minRate = Float.MAX_VALUE;
            for (SurfaceControl.DisplayMode mode : info.supportedDisplayModes) {
                if (mode != null && mode.vsyncRate > 0f && mode.vsyncRate < minRate) {
                    minRate = mode.vsyncRate;
                }
            }
            if (minRate != Float.MAX_VALUE) {
                mMinSupportedRefreshRate = minRate;
            }
        }
        return info;
    }

    private static float resolveModeRefreshRate(SurfaceControl.DynamicDisplayInfo info, int modeId) {
        if (info == null || info.supportedDisplayModes == null) {
            return -1f;
        }
        for (SurfaceControl.DisplayMode mode : info.supportedDisplayModes) {
            if (mode != null && mode.id == modeId) {
                return mode.vsyncRate;
            }
        }
        return -1f;
    }

    private static float getDisplayModeRate(Display display) {
        return (display != null && display.getMode() != null)
                ? display.getMode().getRefreshRate()
                : -1f;
    }

    private float snapshotDisplayState(Display display) {
        if (display == null) {
            return -1f;
        }
        mLastDisplayState = display.getState();
        mLastRefreshRate = display.getRefreshRate();
        mLastModeRefreshRate = getDisplayModeRate(display);
        SurfaceControl.DynamicDisplayInfo info = queryDynamicDisplayInfo(display);
        if (info != null) {
            mLastSfModeId = info.activeDisplayModeId;
            float sfRate = resolveModeRefreshRate(info, mLastSfModeId);
            if (sfRate > 0f) {
                return sfRate;
            }
        }
        return mLastModeRefreshRate;
    }

    private boolean canSilentlyDropToIdle(float activeRate) {
        if (!isLtpoEnabled() || HbmController.getInstance(mContext).isHbmEnabled()) {
            return false;
        }
        if (mLastDisplayState != Display.STATE_ON) {
            return false;
        }
        if (activeRate <= mMinSupportedRefreshRate + 0.5f) {
            return false;
        }
        float minSetting = Settings.System.getFloatForUser(
                mContext.getContentResolver(), Settings.System.MIN_REFRESH_RATE, 0f,
                UserHandle.USER_CURRENT);
        if (minSetting > 0f && activeRate <= minSetting + 0.5f) {
            return false;
        }
        return true;
    }

    private boolean shouldWatchSfMode(float sfRate, float dmModeRate) {
        if (!isLtpoEnabled() || HbmController.getInstance(mContext).isHbmEnabled()) {
            return false;
        }
        if (mLastDisplayState != Display.STATE_ON) {
            return false;
        }
        if (canSilentlyDropToIdle(sfRate)) {
            return true;
        }
        return sfRate > 0f && dmModeRate > 0f && Math.abs(sfRate - dmModeRate) > 0.5f;
    }

    private void syncModeWatcherFromDisplay() {
        DisplayManager dm = mContext.getSystemService(DisplayManager.class);
        Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        float sfRate = snapshotDisplayState(d);
        updateModeWatcher(sfRate, getDisplayModeRate(d));
    }

    private void updateModeWatcher(float sfRate, float dmModeRate) {
        if (mDisplayListener == null) {
            cancelIdleDropCheck();
            return;
        }
        if (canSilentlyDropToIdle(sfRate)) {
            scheduleIdleDropCheck(IDLE_DROP_CHECK_MS);
        } else if (shouldWatchSfMode(sfRate, dmModeRate)) {
            scheduleIdleDropCheck(DESYNC_WATCH_MS);
        } else {
            cancelIdleDropCheck();
        }
    }

    private void scheduleIdleDropCheck(long delayMs) {
        mHandler.removeCallbacks(mIdleDropCheckRunnable);
        mHandler.postDelayed(mIdleDropCheckRunnable, delayMs);
    }

    private void cancelIdleDropCheck() {
        mHandler.removeCallbacks(mIdleDropCheckRunnable);
    }

    private synchronized void checkSilentIdleDrop() {
        if (mDisplayListener == null || !isSupported() || !isLtpoEnabled()
                || HbmController.getInstance(mContext).isHbmEnabled()) {
            return;
        }
        DisplayManager dm = mContext.getSystemService(DisplayManager.class);
        Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (d == null || d.getState() != Display.STATE_ON) {
            mLastDisplayState = d != null ? d.getState() : Display.STATE_OFF;
            return;
        }
        float dmModeRate = getDisplayModeRate(d);
        SurfaceControl.DynamicDisplayInfo info = queryDynamicDisplayInfo(d);
        if (info == null) {
            return;
        }
        int sfModeId = info.activeDisplayModeId;
        float sfRate = resolveModeRefreshRate(info, sfModeId);
        if (sfModeId != mLastSfModeId) {
            mLastSfModeId = sfModeId;
            if (dmModeRate > 0f) {
                mLastModeRefreshRate = dmModeRate;
            }
            mLastRefreshRate = d.getRefreshRate();
            scheduleApply(MODE_SWITCH_SETTLE_MS);
        }
        updateModeWatcher(sfRate, dmModeRate);
    }

    public synchronized void registerDisplayListener() {
        if (mDisplayListener != null || !isSupported()) {
            return;
        }
        DisplayManager dm = mContext.getSystemService(DisplayManager.class);
        if (dm == null) {
            return;
        }
        Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
        float initialRate = snapshotDisplayState(display);
        mDisplayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {}

            @Override
            public void onDisplayRemoved(int displayId) {}

            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId != Display.DEFAULT_DISPLAY) {
                    return;
                }
                Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (d == null) {
                    return;
                }
                synchronized (LtpoController.this) {
                    int state = d.getState();
                    if (state != Display.STATE_ON) {
                        mLastDisplayState = state;
                        mHandler.removeCallbacks(mApplyRunnable);
                        cancelIdleDropCheck();
                        return;
                    }
                    boolean stateChanged = (state != mLastDisplayState);
                    mLastDisplayState = state;

                    SurfaceControl.DynamicDisplayInfo info = queryDynamicDisplayInfo(d);
                    int sfModeId = info != null ? info.activeDisplayModeId : -1;
                    float sfRate = resolveModeRefreshRate(info, sfModeId);
                    float refreshRate = d.getRefreshRate();
                    float modeRate = getDisplayModeRate(d);

                    if (stateChanged
                            || (info != null && sfModeId != mLastSfModeId)
                            || Float.compare(refreshRate, mLastRefreshRate) != 0
                            || Float.compare(modeRate, mLastModeRefreshRate) != 0) {
                        if (info != null) {
                            mLastSfModeId = sfModeId;
                        }
                        mLastRefreshRate = refreshRate;
                        mLastModeRefreshRate = modeRate;
                        scheduleApply(MODE_SWITCH_SETTLE_MS);
                    }

                    float effectiveRate = sfRate > 0f ? sfRate : modeRate;
                    updateModeWatcher(effectiveRate, modeRate);
                }
            }
        };
        dm.registerDisplayListener(mDisplayListener, mHandler,
                DisplayManager.EVENT_TYPE_DISPLAY_CHANGED
                        | DisplayManager.EVENT_TYPE_DISPLAY_REFRESH_RATE
                        | DisplayManager.EVENT_TYPE_DISPLAY_STATE);
        Uri minRrUri = Settings.System.getUriFor(Settings.System.MIN_REFRESH_RATE);
        if (minRrUri != null) {
            mMinRefreshRateObserver = new ContentObserver(mHandler) {
                @Override
                public void onChange(boolean selfChange) {
                    synchronized (LtpoController.this) {
                        if (mDisplayListener == null) {
                            return;
                        }
                        syncModeWatcherFromDisplay();
                    }
                }
            };
            try {
                mContext.getContentResolver().registerContentObserver(
                        minRrUri, false, mMinRefreshRateObserver, UserHandle.USER_ALL);
            } catch (SecurityException e) {
                mContext.getContentResolver().registerContentObserver(
                        minRrUri, false, mMinRefreshRateObserver);
            }
        }
        updateModeWatcher(initialRate, getDisplayModeRate(display));
    }

    public synchronized void unregisterDisplayListener() {
        mHandler.removeCallbacks(mApplyRunnable);
        cancelIdleDropCheck();
        if (mMinRefreshRateObserver != null) {
            mContext.getContentResolver().unregisterContentObserver(mMinRefreshRateObserver);
            mMinRefreshRateObserver = null;
        }
        if (mDisplayListener == null) {
            return;
        }
        DisplayManager dm = mContext.getSystemService(DisplayManager.class);
        if (dm != null) {
            dm.unregisterDisplayListener(mDisplayListener);
        }
        mDisplayListener = null;
    }
}
