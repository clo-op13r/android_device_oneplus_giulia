/*
 * SPDX-FileCopyrightText: 2025-2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.device.settings.display;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.preference.PreferenceManager;

import org.lineageos.device.settings.Constants;
import org.lineageos.device.settings.utils.FileUtils;

/**
 * Controls AA577 panel self-refresh through the driver's ADFR floor. This is
 * independent of Android's render-rate setting and survives timing switches.
 */
public class LtpoController {
    private static final String TAG = "LtpoController";

    private static final String MIN_FPS_ADAPTIVE = "1";
    private static final String MIN_FPS_FIXED = "120";

    private static final long SCREEN_ON_BACKUP_DELAY_MS = 250L;

    private static LtpoController sInstance;

    private final Context mContext;
    private final SharedPreferences mSharedPrefs;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mApplyRunnable = this::apply;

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
        if (HbmController.getInstance(mContext).isHbmEnabled() || !applyFloor(enabled)) {
            return false;
        }
        mHandler.removeCallbacks(mApplyRunnable);
        mSharedPrefs.edit().putBoolean(Constants.KEY_LTPO_ENABLED, enabled).apply();
        DisplayModeController.getInstance(mContext).requestTileListening(LtpoTile.class);
        return true;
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
        return applyFloor(isLtpoEnabled());
    }

    private boolean applyFloor(boolean enabled) {
        String target = enabled ? MIN_FPS_ADAPTIVE : MIN_FPS_FIXED;
        boolean ok = FileUtils.writeLine(Constants.NODE_ADFR_MIN_FPS, target);
        if (!ok) {
            Log.w(TAG, "Failed to write " + target + " to " + Constants.NODE_ADFR_MIN_FPS);
        } else if (Constants.DEBUG) {
            Log.i(TAG, "Applied min_fps=" + target + " (ltpo=" + enabled + ")");
        }
        return ok;
    }

    public synchronized void onScreenOff() {
        mHandler.removeCallbacks(mApplyRunnable);
    }

    public synchronized void onScreenOn() {
        mHandler.removeCallbacks(mApplyRunnable);
        if (!apply()) {
            mHandler.postDelayed(mApplyRunnable, SCREEN_ON_BACKUP_DELAY_MS);
        }
    }

    public synchronized void onHbmReleased() {
        apply();
    }
}
