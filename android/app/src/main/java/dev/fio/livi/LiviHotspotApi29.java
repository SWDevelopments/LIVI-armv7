// SPDX-FileCopyrightText: 2025-2026 Lasse Heitgres
// SPDX-License-Identifier: GPL-3.0-or-later
// Additional terms: see NOTICE

package dev.fio.livi;

import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;

/**
 * The configured Wi-Fi Direct group API arrived in Android 10. This class is only touched on
 * that branch; Android 9 and older use {@link LiviHotspot}'s legacy createGroup call.
 */
final class LiviHotspotApi29 {
    private LiviHotspotApi29() {}

    static int create(String network, String passphrase, int frequency) throws Exception {
        int refused = frequency > 0
                ? createOnce(new WifiP2pConfig.Builder()
                        .setNetworkName(network)
                        .setPassphrase(passphrase)
                        .setGroupOperatingFrequency(frequency)
                        .build())
                : WifiP2pManager.ERROR;
        if (refused != LiviHotspot.DONE) {
            refused = createOnce(new WifiP2pConfig.Builder()
                    .setNetworkName(network)
                    .setPassphrase(passphrase)
                    .setGroupOperatingBand(frequency >= 5000
                            ? WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                            : WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                    .build());
        }
        return refused;
    }

    private static int createOnce(WifiP2pConfig config) throws Exception {
        int refused = LiviHotspot.DONE;
        for (int i = 0; i < LiviHotspot.TRIES; i++) {
            refused = LiviHotspot.call(
                    done -> LiviHotspot.manager.createGroup(LiviHotspot.channel, config, done));
            if (refused != WifiP2pManager.BUSY) {
                return refused;
            }
            Thread.sleep(LiviHotspot.GROUP_WAIT_MS / LiviHotspot.TRIES);
        }
        return refused;
    }

    static int frequency(WifiP2pGroup group) {
        return group.getFrequency();
    }
}
