/*
 * SPDX-FileCopyrightText: 2025-2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.device.settings.display;

import android.graphics.drawable.Icon;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import org.lineageos.device.settings.R;

public class LtpoTile extends TileService {
    private DisplayModeController mDisplayController;
    private LtpoController mLtpoController;

    @Override
    public void onCreate() {
        super.onCreate();
        mDisplayController = DisplayModeController.getInstance(this);
        mLtpoController = LtpoController.getInstance(this);
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTile();
    }

    @Override
    public void onClick() {
        if (!mLtpoController.isSupported() || mDisplayController.isHbmEnabled()) {
            updateTile();
            return;
        }
        boolean target = !mLtpoController.isLtpoEnabled();
        mLtpoController.setLtpoEnabled(target);
        updateTile();
    }

    private void updateTile() {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        boolean supported = mLtpoController.isSupported();
        boolean hbmActive = mDisplayController.isHbmEnabled();
        boolean enabled = mLtpoController.isLtpoEnabled();

        if (!supported || hbmActive) {
            tile.setState(Tile.STATE_UNAVAILABLE);
            tile.setSubtitle(getString(R.string.ltpo_fixed));
        } else {
            tile.setState(enabled ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            tile.setSubtitle(getString(enabled ? R.string.ltpo_adaptive : R.string.ltpo_fixed));
        }
        tile.setLabel(getString(R.string.ltpo_tile_label));
        tile.setContentDescription(getString(R.string.ltpo_tile_description));
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_speed));
        tile.updateTile();
    }
}
