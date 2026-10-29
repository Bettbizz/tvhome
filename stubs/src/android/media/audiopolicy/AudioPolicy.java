package android.media.audiopolicy;
public class AudioPolicy {
    public static abstract class AudioPolicyFocusListener {
        public void onAudioFocusGrant(android.media.AudioFocusInfo afi, int requestResult) {}
        public void onAudioFocusLoss(android.media.AudioFocusInfo afi, boolean wasNotified) {}
        public void onAudioFocusRequest(android.media.AudioFocusInfo afi, int requestResult) {}
        public void onAudioFocusAbandon(android.media.AudioFocusInfo afi) {}
    }
}
