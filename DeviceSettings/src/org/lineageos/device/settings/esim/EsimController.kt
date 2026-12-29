/*
 * SPDX-FileCopyrightText: 2025-2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.settings.esim

import android.content.Context
import android.content.pm.PackageManager
import android.os.ServiceManager
import android.os.SystemProperties
import android.se.omapi.SEService
import android.util.Log
import androidx.preference.PreferenceManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.lineageos.device.settings.Constants
import vendor.oplus.hardware.esim.IOplusEsim
import vendor.oplus.hardware.radio.IOplusRadio
import vendor.oplus.hardware.radio.IOplusRadioIndication
import vendor.oplus.hardware.radio.IOplusRadioResponse
import vendor.oplus.hardware.radio.Oem_key_log_err_msg_type
import vendor.oplus.hardware.radio.Oem_log_packet_type
import vendor.oplus.hardware.radio.OplusRadioResponseInfo

/**
 * Manages the hardware eSIM / physical SIM 2 GPIO mux, modem eSIM status, and
 * EuiccGoogle availability on variants that expose a non-removable eUICC slot
 * (OnePlus 13R EU/NA/ROW), while keeping eSIM disabled on pSIM-only variants
 * (Ace 5 / 13R IN).
 */
class EsimController private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
    private val hasSN220Chipset =
        SystemProperties.get(NFC_CONFIG_FILE_NAME_PROP, "").contains("SN220")

    fun hasEuiccVariant(): Boolean =
        appContext.resources
            .getIntArray(com.android.internal.R.array.non_removable_euicc_slots)
            .isNotEmpty()

    fun isSupported(): Boolean =
        hasEuiccVariant() && ServiceManager.isDeclared(ESIM_SERVICE)

    fun isEsimEnabled(): Boolean =
        hasEuiccVariant() && prefs.getBoolean(Constants.KEY_ESIM_ENABLED, true)

    fun currentGpioState(): Int {
        val esim = getEsimService(wait = false) ?: return 0
        return runCatching { esim.getEsimGpio() }
            .onFailure { Log.w(TAG, "getEsimGpio failed", it) }
            .getOrDefault(0)
    }

    /** Blocking; must be invoked off the main thread. */
    @Synchronized
    fun setEsimEnabled(enable: Boolean): Boolean = setEsimEnabledInternal(enable)

    /** Blocking; must be invoked off the main thread at boot. */
    @Synchronized
    fun restoreOnBoot() {
        val target = if (hasEuiccVariant()) {
            prefs.getBoolean(Constants.KEY_ESIM_ENABLED, true)
        } else {
            false
        }
        Log.i(TAG, "Restoring eSIM state on boot: target=$target (euicc=${hasEuiccVariant()})")
        setEsimEnabledInternal(target)
    }

    private fun setEsimEnabledInternal(enable: Boolean): Boolean {
        updateEuiccPackageState(enable)

        if (!ServiceManager.isDeclared(ESIM_SERVICE)) {
            Log.d(TAG, "IOplusEsim service not declared")
            return false
        }
        val esim = getEsimService(wait = true) ?: run {
            Log.e(TAG, "Failed to obtain IOplusEsim service")
            return false
        }

        val targetGpio = if (enable) 1 else 0
        val prevGpio = runCatching { esim.getEsimGpio() }
            .onFailure { Log.w(TAG, "getEsimGpio failed", it) }
            .getOrDefault(-1)
        Log.i(TAG, "setEsimEnabled($enable): prevGpio=$prevGpio targetGpio=$targetGpio")

        val needSwitch = if (enable) prevGpio != 1 else prevGpio == 1
        if (needSwitch) {
            runCatching { esim.initEsimGpio() }
                .onFailure { Log.w(TAG, "initEsimGpio failed", it) }

            runCatching { esim.setUimPower(0) }
                .onFailure { Log.w(TAG, "setUimPower(0) failed", it) }

            val switched = if (hasSN220Chipset) {
                switchGpioWithSeSession(esim, targetGpio)
            } else {
                applyGpio(esim, targetGpio)
            }
            if (!switched && enable) {
                Log.e(TAG, "Failed to switch eSIM GPIO to $targetGpio")
                return false
            }
        }

        val modemOk = updateModemEsimStatus(enable)
        if (needSwitch) {
            triggerHotswap(esim)
        }

        if (hasEuiccVariant()) {
            prefs.edit().putBoolean(Constants.KEY_ESIM_ENABLED, enable).commit()
        }
        return modemOk
    }

    private fun updateEuiccPackageState(enable: Boolean) {
        try {
            val pm = appContext.packageManager
            val wantState = if (enable && hasEuiccVariant()) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (pm.getApplicationEnabledSetting(EUICC_PACKAGE) != wantState) {
                val flags = if (wantState == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                    PackageManager.DONT_KILL_APP
                } else {
                    0
                }
                pm.setApplicationEnabledSetting(EUICC_PACKAGE, wantState, flags)
                Log.i(TAG, "Set $EUICC_PACKAGE state=$wantState")
            }
        } catch (_: IllegalArgumentException) {
            // EuiccGoogle not installed on this build
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update $EUICC_PACKAGE enabled state", e)
        }
    }

    private fun switchGpioWithSeSession(esim: IOplusEsim, targetGpio: Int): Boolean {
        val done = CountDownLatch(1)
        val switchedInSe = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        var seService: SEService? = null

        val listener = SEService.OnConnectedListener {
            val service = seService
            if (service == null) {
                done.countDown()
                return@OnConnectedListener
            }
            try {
                val reader = service.readers.firstOrNull { it.name == "eSE1" }
                val session = reader?.openSession()
                val channel = session?.openLogicalChannel(null)
                try {
                    switchedInSe.set(applyGpio(esim, targetGpio))
                } finally {
                    runCatching { channel?.close() }
                    runCatching { session?.close() }
                }
            } catch (e: Exception) {
                Log.w(TAG, "eSE1 session failed during eSIM GPIO switch", e)
            } finally {
                runCatching { service.shutdown() }
                done.countDown()
            }
        }

        try {
            seService = SEService(appContext, executor, listener)
            if (!done.await(SE_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out waiting for SEService; falling back to direct GPIO switch")
            }
        } catch (e: Exception) {
            Log.w(TAG, "SEService initialization failed; falling back to direct GPIO switch", e)
        } finally {
            if (!switchedInSe.get()) {
                runCatching { seService?.shutdown() }
            }
            executor.shutdownNow()
        }

        return if (switchedInSe.get()) {
            true
        } else {
            applyGpio(esim, targetGpio)
        }
    }

    private fun applyGpio(esim: IOplusEsim, targetGpio: Int): Boolean {
        var gpioOk = false
        try {
            val res = esim.setEsimGpio(targetGpio)
            Log.i(TAG, "setEsimGpio($targetGpio) returned $res")
            gpioOk = true
        } catch (e: Exception) {
            Log.e(TAG, "setEsimGpio($targetGpio) failed", e)
        }

        runCatching {
            val res = esim.setUimPower(1)
            Log.i(TAG, "setUimPower(1) returned $res")
        }.onFailure { Log.w(TAG, "setUimPower(1) failed", it) }

        return gpioOk
    }

    private fun triggerHotswap(esim: IOplusEsim) {
        runCatching {
            val res = esim.setUimPower(0)
            Log.i(TAG, "triggerHotswap setUimPower(0) returned $res")
        }.onFailure { Log.w(TAG, "triggerHotswap setUimPower(0) failed", it) }

        try {
            Thread.sleep(UIM_POWER_SETTLE_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        runCatching {
            val res = esim.setHotswap()
            Log.i(TAG, "setHotswap() returned $res")
        }.onFailure { Log.w(TAG, "setHotswap() failed", it) }

        runCatching {
            val res = esim.setUimPower(1)
            Log.i(TAG, "triggerHotswap setUimPower(1) returned $res")
        }.onFailure { Log.w(TAG, "triggerHotswap setUimPower(1) failed", it) }
    }

    private fun updateModemEsimStatus(enable: Boolean): Boolean {
        var allOk = true
        for (slot in 0 until MAX_SIM_SLOT) {
            val instance = "$RADIO_SERVICE_PREFIX$slot"
            if (!ServiceManager.isDeclared(instance)) {
                continue
            }
            val radio = IOplusRadio.Stub.asInterface(
                ServiceManager.waitForDeclaredService(instance)
            )
            if (radio == null) {
                Log.e(TAG, "Failed to get service $instance")
                allOk = false
                continue
            }

            var slotOk = false
            for (attempt in 1..RADIO_MAX_RETRIES) {
                val result = AtomicInteger(-1)
                val latch = CountDownLatch(1)
                val callback = RadioResponseCallback(result, latch)
                val indication = RadioIndicationCallback()
                try {
                    // OplusRadioAidlImpl::setCallback throws IllegalArgumentException if either is null.
                    radio.setCallback(callback, indication)
                    radio.setModemEsimStatus(OPLUS_RIL_SERIAL, enable)
                    latch.await(RADIO_RESPONSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    Log.w(TAG, "setModemEsimStatus failed for SIM$slot (attempt $attempt)", e)
                }

                val err = result.get()
                Log.i(TAG, "setModemEsimStatus($enable) SIM$slot result=$err (attempt $attempt)")
                if (err == 0) {
                    slotOk = true
                    break
                }
                try {
                    Thread.sleep(RADIO_RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (!slotOk) {
                allOk = false
            }
        }
        return allOk
    }

    private fun getEsimService(wait: Boolean): IOplusEsim? {
        if (!ServiceManager.isDeclared(ESIM_SERVICE)) {
            return null
        }
        val binder = if (wait) {
            ServiceManager.waitForDeclaredService(ESIM_SERVICE)
        } else {
            ServiceManager.checkService(ESIM_SERVICE)
        }
        return IOplusEsim.Stub.asInterface(binder)
    }

    private class RadioResponseCallback(
        private val result: AtomicInteger,
        private val latch: CountDownLatch,
    ) : IOplusRadioResponse.Stub() {

        override fun setModemEsimStatusResponse(info: OplusRadioResponseInfo?) {
            result.set(info?.error ?: -1)
            latch.countDown()
        }

        override fun getInterfaceVersion(): Int = IOplusRadioResponse.VERSION
        override fun getInterfaceHash(): String = IOplusRadioResponse.HASH

        override fun setCallbackExtResponse() {}
        override fun setNrModeResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun getNrModeResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun setModemErrorFatalResponse(info: OplusRadioResponseInfo?) {}
        override fun setVoNrEnabledResponse(info: OplusRadioResponseInfo?) {}
        override fun getVoNrEnabledResponse(info: OplusRadioResponseInfo?, result: Boolean) {}
        override fun setEccListResponse(info: OplusRadioResponseInfo?, result: String?) {}
        override fun SetHsrModeForListeningResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun SetLogIdForListeningResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun setSlowStartResponse(info: OplusRadioResponseInfo?) {}
        override fun setCtVolteModeResponse(info: OplusRadioResponseInfo?) {}
        override fun simlockReqResponse(info: OplusRadioResponseInfo?, result: ByteArray?) {}
        override fun updateRegionlockBlobResponse(info: OplusRadioResponseInfo?, status: ByteArray?) {}
        override fun updateRegionlockStatusResponse(info: OplusRadioResponseInfo?, status: ByteArray?) {}
        override fun getRegionlockStatusResponse(info: OplusRadioResponseInfo?, status: ByteArray?) {}
        override fun setNwCongestionCfgResponse(info: OplusRadioResponseInfo?, status: ByteArray?) {}
        override fun getSimlockOperatorIdResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun getSimlockFeestateResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun setSimlockFeestateResponse(info: OplusRadioResponseInfo?) {}
        override fun getSimlockUnlockStateResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun setSimlockFactoryResetTimeResponse(info: OplusRadioResponseInfo?) {}
        override fun getSimlockFactoryResetTimeResponse(info: OplusRadioResponseInfo?, status: ByteArray?) {}
        override fun setSimlockActivateTimeResponse(info: OplusRadioResponseInfo?) {}
        override fun getSimlockActivateTimeResponse(info: OplusRadioResponseInfo?, status: ByteArray?) {}
        override fun getSimlockFeatureResponse(info: OplusRadioResponseInfo?, feature: ByteArray?) {}
        override fun getSimlockLockMarkResponse(info: OplusRadioResponseInfo?, lockmark: ByteArray?) {}
        override fun getSimlockDeviceLockStateResponse(info: OplusRadioResponseInfo?, lockstate: Int) {}
        override fun getSimlockDeviceLockinfoResponse(info: OplusRadioResponseInfo?, lockinfo: ByteArray?) {}
        override fun getSimlockVersionInfoResponse(info: OplusRadioResponseInfo?, version: ByteArray?) {}
        override fun getSimlockMaxRetryResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun getSimlockCurrentRetryResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun setPsDetachAttachActionResponse(info: OplusRadioResponseInfo?) {}
        override fun unlockRegionlockResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun updateRegionlockKeyResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun getRegionlockSettingDataResponse(info: OplusRadioResponseInfo?, result: ByteArray?) {}
        override fun setRegionlockSettingDataResponse(info: OplusRadioResponseInfo?, result: Int) {}
        override fun setSimlockOfflineLockResponse(info: OplusRadioResponseInfo?) {}
        override fun getSimlockOfflineLockResponse(info: OplusRadioResponseInfo?, retryCount: IntArray?) {}
    }

    private class RadioIndicationCallback : IOplusRadioIndication.Stub() {
        override fun getInterfaceVersion(): Int = IOplusRadioIndication.VERSION
        override fun getInterfaceHash(): String = IOplusRadioIndication.HASH

        override fun networkInfoInd(type: Int, networkinfo: Array<String>?) {}
        override fun oemHotswapProcessInd(type: Int, slotid: Int, error: Int) {}
        override fun oemHotswapSetInd(type: Int, slotid: Int) {}
        override fun oemKeyLogErrInd(type: Int, errMsg: Oem_key_log_err_msg_type?) {}
        override fun oemLargeDataKeyLogErrInd(type: Int, result: IntArray?) {}
        override fun oemLogPacketInd(type: Int, log_packet_msg: Oem_log_packet_type?) {}
        override fun oemPinPukRetryNumInd(type: Int, slotid: Int, pin_retry_num: Int, puk_retry_num: Int) {}
        override fun smlDeviceLockInfoChangedInd(type: Int, info: String?) {}
        override fun smlEncryptedSerialIdInd(type: Int, indStgs: Array<String>?) {}
        override fun subsidyDeviceLockInfoChangedInd(type: Int, info: String?) {}
        override fun regionlockStatusChangedInd(type: Int, region_lock_status_info: ByteArray?) {}
        override fun nrEvolutionTypeIndication(type: Int, toe: Int) {}
        override fun singleSimConfigChangedInd(type: Int, result: Int) {}
        override fun offlineLockStatusChangedInd(type: Int, status: IntArray?) {}
    }

    companion object {
        private const val TAG = "EsimController"
        private const val EUICC_PACKAGE = "com.google.android.euicc"
        private const val NFC_CONFIG_FILE_NAME_PROP = "persist.vendor.nfc.config_file_name"
        private val ESIM_SERVICE = "${IOplusEsim.DESCRIPTOR}/default"
        private const val RADIO_SERVICE_PREFIX = "vendor.oplus.hardware.radio.IRadioStable/OplusRadio"
        private const val MAX_SIM_SLOT = 2
        private const val OPLUS_RIL_SERIAL = 1002
        private const val UIM_POWER_SETTLE_MS = 200L
        private const val SE_TIMEOUT_SEC = 5L
        private const val RADIO_MAX_RETRIES = 15
        private const val RADIO_RESPONSE_TIMEOUT_MS = 1000L
        private const val RADIO_RETRY_DELAY_MS = 1000L

        @Volatile private var instance: EsimController? = null

        @JvmStatic
        fun getInstance(context: Context): EsimController =
            instance ?: synchronized(this) {
                instance ?: EsimController(context).also { instance = it }
            }
    }
}
