/*
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.server.popupview;

import android.os.SystemProperties;
import android.util.Slog;

/**
 * Runtime-configurable debug logging for Avium Pop-Up View.
 */
final class PopUpViewLogger {

    static final boolean DEBUG_POP_UP =
            SystemProperties.getBoolean("persist.sys.avium.popup.debug", false);

    static final boolean DEBUG_WMS_TOP_APP =
            SystemProperties.getBoolean("persist.sys.avium.wm.top_app.debug", false);

    private PopUpViewLogger() {}

    static void d(String tag, String msg) {
        if (DEBUG_POP_UP) {
            Slog.d(tag, msg);
        }
    }

    static void w(String tag, String msg) {
        if (DEBUG_POP_UP) {
            Slog.w(tag, msg);
        }
    }

    static void w(String tag, String msg, Throwable tr) {
        if (DEBUG_POP_UP) {
            Slog.w(tag, msg, tr);
        }
    }

    static void e(String tag, String msg) {
        Slog.e(tag, msg);
    }

    static void e(String tag, String msg, Throwable tr) {
        Slog.e(tag, msg, tr);
    }

    static void topD(String tag, String msg) {
        if (DEBUG_WMS_TOP_APP) {
            Slog.d(tag, msg);
        }
    }
}
