/*
 * Copyright (C) 2015 The CyanogenMod Project
 *               2017-2020 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.lineageos.device.settings;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.util.Log;
import androidx.preference.PreferenceManager;

import org.lineageos.device.settings.esim.EsimController;
import org.lineageos.device.settings.kernel.KernelController;

public class BootCompletedReceiver extends BroadcastReceiver {
    private static final String TAG = "BootCompletedReceiver";

    @Override
    public void onReceive(final Context context, Intent intent) {
        // PenguinOS: AOSPA has no lineage-sdk LineageHardwareService, so
        // INITIALIZE_LINEAGE_HARDWARE (Startup) never fires. Seed the slider prefs and push them
        // to the KeyHandler here instead, once per boot (the app is directBootAware / DE storage).
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(intent.getAction())) {
            try {
                DeviceSettings.restoreSliderStates(context);
            } catch (Exception e) {
                Log.e(TAG, "Failed to restore slider states", e);
            }
            try {
                String hapticProfile = PreferenceManager.getDefaultSharedPreferences(context)
                        .getString("haptic_profile", Constants.HAPTIC_PROFILE_DEFAULT);
                SystemProperties.set(Constants.PROP_HAPTIC_PROFILE, hapticProfile);
            } catch (Exception e) {
                Log.e(TAG, "Failed to restore haptic profile", e);
            }
            try {
                boolean hasEuicc = context.getResources()
                        .getIntArray(com.android.internal.R.array.non_removable_euicc_slots)
                        .length > 0;
                if (!hasEuicc) {
                    PackageManager pm = context.getPackageManager();
                    String euiccPkg = "com.google.android.euicc";
                    if (pm.getApplicationEnabledSetting(euiccPkg)
                            != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                        pm.setApplicationEnabledSetting(
                                euiccPkg,
                                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                                0);
                        Log.i(TAG, "Disabled " + euiccPkg + " on non-eSIM variant");
                    }
                }
            } catch (IllegalArgumentException e) {
                // EuiccGoogle not installed on this build
            } catch (Exception e) {
                Log.e(TAG, "Failed to update EuiccGoogle state", e);
            }
            Thread esimBootThread = new Thread(() -> {
                try {
                    EsimController.getInstance(context).restoreOnBoot();
                } catch (Exception e) {
                    Log.e(TAG, "Failed to restore eSIM state on boot", e);
                }
            }, "EsimBootRestore");
            esimBootThread.setDaemon(true);
            esimBootThread.start();
        }

        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            if (Constants. DEBUG) Log.i(TAG, "Boot completed - starting DeviceSettingsService");

            try {
                Intent serviceIntent = new Intent(context, DeviceSettingsService.class);
                context.startServiceAsUser(serviceIntent, UserHandle.SYSTEM);
            } catch (Exception e) {
                Log.e(TAG, "Failed to start DeviceSettingsService", e);
            }

            // Kernel manager: re-apply saved CPU/GPU/ZRAM values once the
            // vendor post-boot tuning is done (no-op unless Apply at boot is on).
            KernelController.restoreOnBoot(context);
        }
    }
}