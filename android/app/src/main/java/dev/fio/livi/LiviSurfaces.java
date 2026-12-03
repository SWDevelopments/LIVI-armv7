// SPDX-FileCopyrightText: 2025-2026 Lasse Heitgres
// SPDX-License-Identifier: GPL-3.0-or-later
// Additional terms: see NOTICE

package dev.fio.livi;

import android.view.SurfaceControl;
import android.view.SurfaceView;

/**
 * SurfaceView alpha is applied to the separate surface layer from Android 10 on. The class is
 * only loaded on that branch; older versions show and hide the view instead.
 */
final class LiviSurfaces {
    private LiviSurfaces() {}

    static void reveal(SurfaceView view) {
        SurfaceControl control = view.getSurfaceControl();
        if (control != null && control.isValid()) {
            new SurfaceControl.Transaction().setAlpha(control, view.getAlpha()).apply();
        }
    }
}
