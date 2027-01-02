/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 *
 * Automatic sunlight brightness boost, mirroring stock OOS behavior: the stock
 * hbm_lux_table for this panel enters its HBM brightness bands at 40000 lux and
 * exits at 20000 lux. The backlight path tops out at ~798 nits (level 4094), so
 * the boost drives the oplus hbm_max interface (DSI_CMD_HBM_MAX = DBV 4333,
 * ~1118 nits full-white on AA569) through HbmController, which also pins the
 * refresh rate and parks auto-brightness while the panel is latched.
 */

package org.lineageos.device.settings.display;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;

import androidx.preference.PreferenceManager;

import org.lineageos.device.settings.Constants;
import org.lineageos.device.settings.utils.FileUtils;

public class SunlightBoostController {

    private static final String TAG = "SunlightBoostController";

    /** Stock hbm_lux_table id 31 first band: enter 40000 lux, exit 20000 lux */
    private static final float ENTER_LUX = 40000f;
    private static final float EXIT_LUX = 20000f;
    /** Sustained-condition debounce so a camera flash or a shadow doesn't flap the panel */
    private static final long ENTER_DEBOUNCE_MS = 2000;
    private static final long EXIT_DEBOUNCE_MS = 5000;
    private static final long WAKE_RELEASE_DELAY_MS = 250;

    private static final String KEY_AUTO_ENGAGED = "sunlight_boost_auto_engaged";

    private static SunlightBoostController sInstance;

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final SensorManager mSensorManager;
    private final Sensor mLightSensor;
    private final PowerManager mPowerManager;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private boolean mListening = false;
    private boolean mAutoEngaged = false;
    private boolean mReleaseOnWake;
    private boolean mReceiverRegistered = false;
    private boolean mObserverRegistered = false;
    private float mLastLux;

    private final ContentObserver mBrightnessModeObserver = new ContentObserver(mHandler) {
        @Override
        public void onChange(boolean selfChange) {
            updateState();
        }
    };

    private final Runnable mEnterBoost = () -> tryEngage(mLastLux);
    private final Runnable mExitBoost = () ->
            disengage("lux " + mLastLux + " below exit threshold");
    private final Runnable mWakeRelease = () -> {
        if (mAutoEngaged && mReleaseOnWake) {
            disengage("screen resumed");
        }
    };

    public static synchronized SunlightBoostController getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new SunlightBoostController(context.getApplicationContext());
        }
        return sInstance;
    }

    private SunlightBoostController(Context context) {
        mContext = context;
        mPrefs = PreferenceManager.getDefaultSharedPreferences(context);
        mSensorManager = context.getSystemService(SensorManager.class);
        mLightSensor = mSensorManager != null
                ? mSensorManager.getDefaultSensor(Sensor.TYPE_LIGHT) : null;
        mPowerManager = context.getSystemService(PowerManager.class);
    }

    private final SensorEventListener mLightListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            evaluate(event.values[0]);
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }
    };

    private final BroadcastReceiver mScreenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                mHandler.removeCallbacks(mWakeRelease);
                // Try not to leave a latched boost behind; if the panel already
                // refuses the release, retry after the panel wakes.
                if (mAutoEngaged) {
                    mReleaseOnWake = true;
                    disengage("screen off");
                }
                stopListening();
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                if (mAutoEngaged && !isHbmNodeOn()) {
                    mAutoEngaged = false;
                    mReleaseOnWake = false;
                    mHandler.removeCallbacks(mWakeRelease);
                    mPrefs.edit().putBoolean(KEY_AUTO_ENGAGED, false).apply();
                }
                updateState();
                if (mReleaseOnWake) {
                    mHandler.postDelayed(mWakeRelease, WAKE_RELEASE_DELAY_MS);
                }
            }
        }
    };

    /** Called once from DeviceSettingsService at boot / service start */
    public void init() {
        if (!mReceiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            mContext.registerReceiver(mScreenReceiver, filter);
            mReceiverRegistered = true;
        }

        if (!mObserverRegistered) {
            mContext.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE),
                    false,
                    mBrightnessModeObserver,
                    UserHandle.USER_ALL);
            mObserverRegistered = true;
        }

        // Reconcile a boost left latched by a crash or service restart: if the
        // node no longer reads enabled the user (or a reboot) already cleared it
        mAutoEngaged = mPrefs.getBoolean(KEY_AUTO_ENGAGED, false);
        if (mAutoEngaged && !isHbmNodeOn()) {
            mAutoEngaged = false;
            mPrefs.edit().putBoolean(KEY_AUTO_ENGAGED, false).apply();
        }

        updateState();
        if (Constants.DEBUG) Log.i(TAG, "Initialized, autoEngaged=" + mAutoEngaged);
    }

    /** Unregister listeners when DeviceSettingsService is destroyed */
    public void destroy() {
        mHandler.removeCallbacks(mWakeRelease);
        stopListening();
        if (mReceiverRegistered) {
            try {
                mContext.unregisterReceiver(mScreenReceiver);
            } catch (Exception ignored) {
            }
            mReceiverRegistered = false;
        }
        if (mObserverRegistered) {
            try {
                mContext.getContentResolver().unregisterContentObserver(mBrightnessModeObserver);
            } catch (Exception ignored) {
            }
            mObserverRegistered = false;
        }
    }

    /** Re-evaluate after the preference toggles or the screen comes on */
    public void updateState() {
        boolean featureEnabled = mPrefs.getBoolean(Constants.KEY_SUNLIGHT_BOOST, true);

        if (!featureEnabled) {
            if (mAutoEngaged) {
                disengage("feature disabled");
            }
            stopListening();
            return;
        }

        boolean screenOn = mPowerManager == null || mPowerManager.isInteractive();
        boolean autoBrightness = isAutoBrightnessEnabled();
        // While auto-engaged, HbmController parks auto-brightness to MANUAL intentionally;
        // keep ALS running so we exit cleanly when lux drops, and let evaluate() honor
        // a manual HBM disable via !isHbmNodeOn().
        if (screenOn && (autoBrightness || mAutoEngaged) && FileUtils.isFileWritable(Constants.NODE_HBM)) {
            startListening();
        } else {
            stopListening();
        }
    }

    private void startListening() {
        if (mListening || mLightSensor == null) {
            return;
        }
        // The ALS is already powered for auto-brightness; batching keeps this a
        // passenger on the existing sensor traffic
        mListening = mSensorManager.registerListener(mLightListener, mLightSensor,
                SensorManager.SENSOR_DELAY_NORMAL, 2_000_000 /* maxReportLatencyUs */);
        if (Constants.DEBUG) Log.i(TAG, "Light sensor listening");
    }

    private void stopListening() {
        mHandler.removeCallbacks(mEnterBoost);
        mHandler.removeCallbacks(mExitBoost);
        if (!mListening) {
            return;
        }
        mSensorManager.unregisterListener(mLightListener);
        mListening = false;
        if (Constants.DEBUG) Log.i(TAG, "Light sensor stopped");
    }

    private void evaluate(float lux) {
        if (!mListening) {
            return;
        }
        mLastLux = lux;

        if (mAutoEngaged) {
            if (!isHbmNodeOn()) {
                // The user turned HBM off underneath us (tile/settings): they win
                mAutoEngaged = false;
                mReleaseOnWake = false;
                mPrefs.edit().putBoolean(KEY_AUTO_ENGAGED, false).apply();
                mHandler.removeCallbacks(mExitBoost);
                return;
            }
            if (lux <= EXIT_LUX) {
                if (!mHandler.hasCallbacks(mExitBoost)) {
                    mHandler.postDelayed(mExitBoost, EXIT_DEBOUNCE_MS);
                }
            } else {
                mHandler.removeCallbacks(mExitBoost);
            }
            return;
        }

        if (lux >= ENTER_LUX) {
            if (!mHandler.hasCallbacks(mEnterBoost)) {
                mHandler.postDelayed(mEnterBoost, ENTER_DEBOUNCE_MS);
            }
        } else {
            mHandler.removeCallbacks(mEnterBoost);
        }
    }

    private void tryEngage(float lux) {
        // Only take over from auto brightness; a manual slider user chose their level
        if (!isAutoBrightnessEnabled()) {
            if (Constants.DEBUG) Log.i(TAG, "Not engaging: auto brightness off");
            return;
        }
        // Never stack on top of a manually enabled HBM (we would restore over
        // the user's own backups on exit)
        if (isHbmNodeOn()) {
            if (Constants.DEBUG) Log.i(TAG, "Not engaging: HBM already on");
            return;
        }

        // Mark engaged before enableHbm() parks auto-brightness so mBrightnessModeObserver
        // never unregisters ALS if dispatched eagerly; roll back if enableHbm() refuses.
        mAutoEngaged = true;
        if (DisplayModeController.getInstance(mContext).enableHbm()) {
            mPrefs.edit().putBoolean(KEY_AUTO_ENGAGED, true).apply();
            DisplayModeController.getInstance(mContext).broadcastStateChange();
            Log.i(TAG, "Sunlight boost engaged at " + lux + " lux");
        } else {
            mAutoEngaged = false;
        }
    }

    private void disengage(String reason) {
        mHandler.removeCallbacks(mExitBoost);
        if (!DisplayModeController.getInstance(mContext).disableHbm()) {
            // The kernel rejects hbm_max writes unless the panel is fully on, and
            // ACTION_SCREEN_OFF arrives with it already off or dozing. Keep owning
            // the boost so the screen-on receiver can retry the release.
            Log.w(TAG, "Sunlight boost release failed (" + reason + "), keeping it engaged");
            return;
        }
        mAutoEngaged = false;
        mReleaseOnWake = false;
        mHandler.removeCallbacks(mWakeRelease);
        mPrefs.edit().putBoolean(KEY_AUTO_ENGAGED, false).apply();
        DisplayModeController.getInstance(mContext).broadcastStateChange();
        Log.i(TAG, "Sunlight boost disengaged: " + reason);
    }

    private boolean isHbmNodeOn() {
        String value = FileUtils.readLineTrimmed(Constants.NODE_HBM);
        return "1".equals(value);
    }

    private boolean isAutoBrightnessEnabled() {
        try {
            int mode = Settings.System.getIntForUser(
                    mContext.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
                    UserHandle.USER_CURRENT);
            return mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
        } catch (Exception e) {
            return false;
        }
    }
}
