// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (c) 2026 smbplayer contributors
package com.smbplayer.tv;

import android.content.SharedPreferences;

/** One-time removal of obsolete preferences without touching sources or playback positions. */
final class PlayerDefaults {
    static void migrate(SharedPreferences preferences) {
        int version=preferences.getInt("simpleUiVersion",0);
        if(version>=27)return;
        SharedPreferences.Editor edit=preferences.edit();
        if(version<26){
            String[] obsolete={"speedSteps","scale","rotation","zoomSteps","picturePreset","customPicture",
                "pictureBrightness","pictureContrast","pictureSaturation","deinterlace","denoise","sharpness",
                "hdrToSdr","audioGain","equalizer","subtitleEncoding","subtitleYellow","subtitleRaised",
                "subtitleBold","subtitleShadow","subtitleOpacity","audioDelay","subtitleDelay","showRemaining",
                "focusAnimation","uiMotion","hideSeconds","historyLimit","playlistSort","playlistDescending",
                "playlistSortSeed","onlineMovieMetadata","systemMediaKeys"};
            for(String key:obsolete)edit.remove(key);
            for(String key:preferences.getAll().keySet())if(key.startsWith("shortcut."))edit.remove(key);
            if(!preferences.contains("passthroughMode"))edit.putInt("passthroughMode",preferences.getBoolean("passthrough",false)?2:0);
            int size=preferences.getInt("subtitleSize",14);edit.putInt("subtitleSize",size<=11?11:size>=16?16:14);
            edit.remove("passthrough").putBoolean("gridView",false);
        }
        // The old global "播放结束" setting is gone: loop mode now lives in each player.
        String[] playerLoopKeys={"loop"};
        for(String key:playerLoopKeys)edit.remove(key);
        if(!preferences.contains("videoLoop"))edit.putInt("videoLoop",0);
        if(!preferences.contains("musicMode"))edit.putInt("musicMode",0);
        if(!preferences.contains("musicPanesSwapped"))edit.putBoolean("musicPanesSwapped",false);
        edit.putInt("simpleUiVersion",27).apply();
    }
}
