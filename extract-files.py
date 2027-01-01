#!/usr/bin/env -S PYTHONPATH=../../../tools/extract-utils:../../../hardware/oplus/extract-utils-ext python3
#
# SPDX-FileCopyrightText: 2024 The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#

from extract_utils.fixups_blob import (
    blob_fixup,
    blob_fixups_user_type,
)
from extract_utils.fixups_lib import (
    lib_fixups,
    lib_fixups_user_type,
)
from extract_utils.main import (
    ExtractUtils,
    ExtractUtilsModule,
)
from extract_utils_oplus import (
    add_generated_thermal_engine_config,
)

namespace_imports = [
    'device/oneplus/sm8650-common',
    'hardware/oplus',
    'hardware/qcom-caf/sm8650',
    'vendor/oneplus/sm8650-common',
    'vendor/qcom/common/vendor/adreno-u',
]


def lib_fixup_vendor_suffix(lib: str, partition: str, *args, **kwargs):
    return f'{lib}_{partition}' if partition == 'vendor' else None

lib_fixups: lib_fixups_user_type = {
    **lib_fixups,
    (
        'libarcsoft_triple_sat',
        'libarcsoft_triple_zoomtranslator',
        'libdualcam_optical_zoom_control',
        'libdualcam_video_optical_zoom',
        'libhwconfigurationutil',
        'libPanelChaplin',
        'libtriplecam_optical_zoom_control',
        'libtriplecam_video_optical_zoom',
    ): lib_fixup_vendor_suffix,
}

blob_fixups: blob_fixups_user_type = {
    ('odm/giulia/etc/camera/CameraHWConfiguration.config', 'odm/giuliacn/etc/camera/CameraHWConfiguration.config'): blob_fixup()
        # Disable face detection AE behaviour
        .regex_replace(r'(enableSWfdForThirdCamUnit += )TRUE', r'\1FALSE')
        .regex_replace(r'(fdSupport += )TRUE;', r'\1FALSE;')
        # Expose AUX cameras
        .regex_replace('SystemCamera =  0;  0;  0;  1;  0; 1;', 'SystemCamera =  0;  0;  0;  0;  0; 0;'),
    'odm/lib64/libAlgoProcess.so': blob_fixup()
        .replace_needed('android.hardware.graphics.common-V3-ndk.so', 'android.hardware.graphics.common-V7-ndk.so')
        .replace_needed('android.hardware.graphics.common-V4-ndk.so', 'android.hardware.graphics.common-V7-ndk.so'),
    ('odm/lib64/libEIS.so', 'odm/lib64/libHIS.so', 'odm/lib64/libOGLManager.so'): blob_fixup()
        .clear_symbol_version('AHardwareBuffer_allocate')
        .clear_symbol_version('AHardwareBuffer_describe')
        .clear_symbol_version('AHardwareBuffer_lock')
        .clear_symbol_version('AHardwareBuffer_release')
        .clear_symbol_version('AHardwareBuffer_unlock'),
    'odm/lib64/libarcsoft_high_dynamic_range_v4.so': blob_fixup()
        .clear_symbol_version('remote_handle_close')
        .clear_symbol_version('remote_handle_invoke')
        .clear_symbol_version('remote_handle_open')
        .clear_symbol_version('remote_register_buf_attr')
        .clear_symbol_version('remote_register_buf'),
    'vendor/etc/libnfc-nci-NXP.conf': blob_fixup()
        .regex_replace('NFC_DEBUG_ENABLED=1', 'NFC_DEBUG_ENABLED=0'),
    ('odm/etc/libnfc-mtp-SN220.conf_23851', 'odm/etc/libnfc-mtp-SN220.conf_23867'): blob_fixup()
        .regex_replace('(NXPLOG_.*_LOGLEVEL)=0x03', '\\1=0x02')
        .regex_replace('NFC_DEBUG_ENABLED=1', 'NFC_DEBUG_ENABLED=0'),
    'vendor/etc/init/vendor.qti.camera.provider-service_64.rc': blob_fixup()
        .regex_replace(
        r'(service vendor\.camera-provider .*?\n)',
        r'\1    setenv JE_MALLOC_ZERO_FILLING 1\n'),
    'odm/etc/init/hw/init.oplus.display.rc': blob_fixup()
        .regex_replace(
            r'(?m)^([ \t]*chmod[ \t]+)0666([ \t]+/sys/kernel/oplus_display/write_panel_reg\b)',
            r'\g<1>0660\2')
        .regex_replace(
            r'(?m)^([ \t]*chmod[ \t]+)0666([ \t]+/sys/kernel/oplus_display/aod_light_mode_set\b)',
            r'\g<1>0664\2'),
    'odm/vendor/etc/wifi/WCNSS_qcom_cfg.ini': blob_fixup()
        .regex_replace('gOptimizedPowerManagement=0', 'gOptimizedPowerManagement=1')
        .regex_replace('gEnableUnitTestFramework=1', 'gEnableUnitTestFramework=0')
        .regex_replace('gRuntimePMDelay=150', 'gRuntimePMDelay=500')
        .regex_replace('gEnableNUDTracking=0', 'gEnableNUDTracking=1')
        .regex_replace(
            r'gActiveModeOffload=1\n\nEND\b',
            'gActiveModeOffload=1\n\n'
            '# Trim RX unicast wakelock hold time (default 50 ms)\n'
            'rx_wakelock_timeout=20\n\nEND',
        )
        .regex_replace(
            r'rx_wakelock_timeout=20\n\nEND\b',
            'rx_wakelock_timeout=20\n\n'
            '# Drop broadcast and multicast (except ARP/ICMPv6) in hardware during DTIM/suspend\n'
            '# and offload IGMP to firmware to prevent uid=-1 / BPF_ALLOW wake bursts\n'
            'gHwFilterMode=3\n'
            'igmp_offload_enable=1\n\nEND',
        ),
    'vendor/etc/thermal-engine.conf': blob_fixup()
        .regex_replace('thresholds 35000 ', 'thresholds 40000 ')
        .regex_replace('thresholds_clr 33000 ', 'thresholds_clr 38000 '),
}  # fmt: skip

module = ExtractUtilsModule(
    'giulia',
    'oneplus',
    namespace_imports=namespace_imports,
    blob_fixups=blob_fixups,
    lib_fixups=lib_fixups,
)

add_generated_thermal_engine_config(
    module,
    horae_target_config='system_ext/etc/horae/horae_SM8650.conf',
    boost_ceiling_below=40,
)

if __name__ == '__main__':
    utils = ExtractUtils.device_with_common(
        module, 'sm8650-common', module.vendor
    )
    utils.run()
