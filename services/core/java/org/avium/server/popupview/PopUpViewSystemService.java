/*
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.annotation.NonNull;
import android.content.Context;
import android.util.Slog;

import com.android.server.LocalServices;
import com.android.server.SystemService;
import com.android.server.wm.PopUpViewManagerInternal;
import com.android.server.wm.PopUpViewWmBridge;

/**
 * APEX {@link SystemService} entry point for {@code com.avium.popupview}.
 *
 * <p>Automatically discovered and started by {@code SystemServer.startApexServices()} via the
 * {@code <apex-system-service>} declaration in {@code AndroidManifest.xml}.
 */
public final class PopUpViewSystemService extends SystemService {

    private static final String TAG = "PopUpViewSystemService";

    private PopUpViewWmBridge mBridge;

    public PopUpViewSystemService(@NonNull Context context) {
        super(context);
    }

    @Override
    public void onStart() {
        if (!PopUpViewConstants.FEATURE_SUPPORTED) {
            Slog.i(TAG, "Pop-Up View disabled via ro.avium.feature.pop_up_view; staying idle");
            return;
        }
        mBridge = LocalServices.getService(PopUpViewWmBridge.class);
        if (mBridge == null) {
            Slog.e(TAG, "PopUpViewWmBridge not registered in LocalServices; aborting start");
            return;
        }

        PopUpViewResources.init(getContext());
        PopUpWindowController.getInstance().init(getContext(), mBridge);

        final PopUpViewManagerImpl manager = new PopUpViewManagerImpl(mBridge);
        publishLocalService(PopUpViewManagerInternal.class, manager);

        Slog.i(TAG, "Avium Pop-Up View APEX service started");

        // SystemServer.startApexServices() runs after WMS.systemReady() in AOSP 17;
        // initialize immediately if WMS is already ready.
        if (mBridge.isSystemReady()) {
            PopUpWindowController.getInstance().systemReady();
        }
    }

    @Override
    public void onBootPhase(int phase) {
        if (!PopUpViewConstants.FEATURE_SUPPORTED || mBridge == null) {
            return;
        }
        if (phase == PHASE_SYSTEM_SERVICES_READY || phase == PHASE_THIRD_PARTY_APPS_CAN_START) {
            PopUpWindowController.getInstance().systemReady();
        } else if (phase == PHASE_BOOT_COMPLETED) {
            PopUpWindowController.getInstance().onBootCompleted();
        }
    }
}
