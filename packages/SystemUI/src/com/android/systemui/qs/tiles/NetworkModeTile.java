/*
 * Copyright (C) 2026 The LineageOS Project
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

package com.android.systemui.qs.tiles;

import static android.telephony.TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_USER;
import static android.telephony.TelephonyManager.NETWORK_TYPE_BITMASK_NR;
import static com.android.internal.logging.MetricsLogger.VIEW_UNKNOWN;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.annotation.Nullable;

import com.android.internal.logging.MetricsLogger;
import com.android.systemui.animation.Expandable;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.qs.QSTile.BooleanState;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.qs.QSHost;
import com.android.systemui.qs.QsEventLogger;
import com.android.systemui.qs.logging.QSLogger;
import com.android.systemui.qs.tileimpl.QSTileImpl;
import com.android.systemui.res.R;

import javax.inject.Inject;

/**
 * Quick settings tile: cycle the preferred network mode between
 * "5G / LTE" (NR allowed) and "LTE" (NR disallowed).
 *
 * The tile only toggles the NR bit of the USER allowed-network-types
 * bitmask, preserving every other bit (LTE, WCDMA, GSM, ...). This keeps
 * the carrier/2G/power-manager reason masks untouched.
 */
public class NetworkModeTile extends QSTileImpl<BooleanState> {

    public static final String TILE_SPEC = "networkmode";

    private static final String TAG = "NetworkModeTile";

    private final Icon mIcon = ResourceIcon.get(R.drawable.ic_qs_network_mode);
    private final TelephonyCallback mTelephonyCallback = new NetworkModeCallback();
    private TelephonyManager mCallbackTelephonyManager;

    @Inject
    public NetworkModeTile(
            QSHost host,
            QsEventLogger uiEventLogger,
            @Background Looper backgroundLooper,
            @Main Handler mainHandler,
            FalsingManager falsingManager,
            MetricsLogger metricsLogger,
            StatusBarStateController statusBarStateController,
            ActivityStarter activityStarter,
            QSLogger qsLogger
    ) {
        super(host, uiEventLogger, backgroundLooper, mainHandler, falsingManager, metricsLogger,
                statusBarStateController, activityStarter, qsLogger);
    }

    @Override
    public BooleanState newTileState() {
        return new BooleanState();
    }

    @Override
    public void handleSetListening(boolean listening) {
        // Pin the callback to the same default data subscription the tile writes to.
        TelephonyManager tm = telephonyManager();
        if (tm == null) {
            return;
        }
        if (listening) {
            if (mCallbackTelephonyManager == null) {
                try {
                    tm.registerTelephonyCallback(mUiHandler::post, mTelephonyCallback);
                    mCallbackTelephonyManager = tm;
                } catch (RuntimeException e) {
                    Log.w(TAG, "Failed to register telephony callback: " + e);
                }
            }
        } else if (mCallbackTelephonyManager != null) {
            mCallbackTelephonyManager.unregisterTelephonyCallback(mTelephonyCallback);
            mCallbackTelephonyManager = null;
        }
    }

    @Override
    protected void handleClick(@Nullable Expandable expandable) {
        if (!isAvailable()) {
            return;
        }
        TelephonyManager tm = telephonyManager();
        if (tm == null) {
            return;
        }
        // Read and write through the same subscription-pinned TelephonyManager so a
        // default-data-subscription change between the two cannot split them across SIMs.
        long current = getAllowedMask(tm);
        // Telephony may be up while the allowed mask is still empty (e.g. before the
        // SIM/modem is ready). Seed it with LTE so the first tap lands on LTE + NR
        // instead of NR alone.
        if (current == 0) {
            current = TelephonyManager.NETWORK_TYPE_BITMASK_LTE;
        }
        long next = (current & NETWORK_TYPE_BITMASK_NR) != 0
                ? current & ~NETWORK_TYPE_BITMASK_NR
                : current | NETWORK_TYPE_BITMASK_NR;

        try {
            tm.setAllowedNetworkTypesForReason(ALLOWED_NETWORK_TYPES_REASON_USER, next);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to set allowed network types: " + e);
        }
        refreshState();
    }

    @Override
    protected void handleSecondaryClick(@Nullable Expandable expandable) {
        // Same behaviour as the cellular tile: secondary click opens settings.
        handleLongClick(expandable);
    }

    @Override
    public Intent getLongClickIntent() {
        if (!isAvailable() || getState().state == Tile.STATE_UNAVAILABLE) {
            return new Intent(Settings.ACTION_WIRELESS_SETTINGS);
        }
        // Open the network settings for the subscription that carries mobile data,
        // i.e. the same SIM whose allowed network types this tile changes.
        Intent intent = new Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS);
        int subId = getDataSubscriptionId();
        if (SubscriptionManager.isValidSubscriptionId(subId)) {
            intent.putExtra(Settings.EXTRA_SUB_ID, subId);
        }
        return intent;
    }

    @Override
    public CharSequence getTileLabel() {
        return mContext.getString(R.string.quick_settings_network_mode_label);
    }

    @Override
    public int getMetricsCategory() {
        return VIEW_UNKNOWN;
    }

    @Override
    protected void handleUpdateState(BooleanState state, Object arg) {
        state.icon = mIcon;
        state.label = mContext.getString(R.string.quick_settings_network_mode_label);
        state.hasLongClickEffect = false;

        if (!isAvailable()) {
            state.value = false;
            state.secondaryLabel = null;
            state.contentDescription = mContext.getString(
                    R.string.accessibility_quick_settings_network_mode_unavailable);
            state.state = Tile.STATE_UNAVAILABLE;
            return;
        }

        long mask = getAllowedMask(telephonyManager());
        boolean nrAllowed = (mask & NETWORK_TYPE_BITMASK_NR) != 0;

        state.value = nrAllowed;
        state.secondaryLabel = mContext.getString(nrAllowed
                ? R.string.quick_settings_network_mode_5g
                : R.string.quick_settings_network_mode_lte);
        state.contentDescription = mContext.getString(nrAllowed
                ? R.string.accessibility_quick_settings_network_mode_5g
                : R.string.accessibility_quick_settings_network_mode_lte);
        state.state = nrAllowed ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE;
    }

    private boolean isAvailable() {
        return mContext.getSystemService(TelephonyManager.class) != null
                && SubscriptionManager.isValidSubscriptionId(getDataSubscriptionId());
    }

    /** The subscription whose mobile network this tile controls. */
    private int getDataSubscriptionId() {
        return SubscriptionManager.getDefaultDataSubscriptionId();
    }

    /** TelephonyManager pinned to the default data subscription (for dual-SIM devices). */
    private TelephonyManager telephonyManager() {
        TelephonyManager tm = mContext.getSystemService(TelephonyManager.class);
        if (tm == null) {
            return null;
        }
        int subId = getDataSubscriptionId();
        if (SubscriptionManager.isValidSubscriptionId(subId)) {
            return tm.createForSubscriptionId(subId);
        }
        return tm;
    }

    /** Current USER-reason allowed network types; falls back to NR|LTE if telephony is unavailable. */
    private long getAllowedMask(TelephonyManager tm) {
        if (tm == null) {
            return NETWORK_TYPE_BITMASK_NR | TelephonyManager.NETWORK_TYPE_BITMASK_LTE;
        }
        try {
            return tm.getAllowedNetworkTypesForReason(ALLOWED_NETWORK_TYPES_REASON_USER);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to read allowed network types: " + e);
            return NETWORK_TYPE_BITMASK_NR | TelephonyManager.NETWORK_TYPE_BITMASK_LTE;
        }
    }

    /** Refreshes the tile when the USER allowed network types change outside the tile. */
    private final class NetworkModeCallback extends TelephonyCallback
            implements TelephonyCallback.AllowedNetworkTypesListener {
        @Override
        public void onAllowedNetworkTypesChanged(int reason, long allowedNetworkType) {
            if (reason == ALLOWED_NETWORK_TYPES_REASON_USER) {
                refreshState();
            }
        }
    }
}
