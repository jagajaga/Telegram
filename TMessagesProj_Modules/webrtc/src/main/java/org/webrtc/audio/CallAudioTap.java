package org.webrtc.audio;

import java.nio.ByteBuffer;

/**
 * Lets the app see the call's PCM as it is captured and played (the call recorder). This module cannot depend
 * on the app, so the app installs the listener; with none installed the audio threads do nothing extra.
 */
public final class CallAudioTap {

    public interface Listener {
        /** Audio thread. {@code buffer} holds {@code bytes} of 16-bit PCM from position 0; do not keep it. */
        void onCaptured(ByteBuffer buffer, int bytes, int sampleRate, int channels);

        /** Audio thread, before the samples go to the speaker. Same contract as {@link #onCaptured}. */
        void onPlayed(ByteBuffer buffer, int bytes, int sampleRate, int channels);
    }

    public static volatile Listener listener;

    private CallAudioTap() {
    }
}
