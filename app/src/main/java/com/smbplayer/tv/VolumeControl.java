package com.smbplayer.tv;

import android.content.Context;
import android.media.AudioManager;

/** Shared media-volume helper for the music and video players. */
final class VolumeControl {
    static int percent(Context context) {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) return 0;
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (max <= 0) return 0;
        return Math.round(audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max);
    }

    static void setPercent(Context context, int percent) {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) return;
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (max <= 0) return;
        int value = Math.max(0, Math.min(100, percent));
        int index = Math.round(value * max / 100f);
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0);
        } catch (SecurityException ignored) {
        }
    }
}
