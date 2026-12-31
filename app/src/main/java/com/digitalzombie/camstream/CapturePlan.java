package com.digitalzombie.camstream;

/**
 * What has to run, given what the user wants. The rule: the camera, the encoders and the microphone only run while
 * the stream, a timelapse or motion detection needs them; with nothing active they are all released (the web
 * interface itself never depends on them).
 */
final class CapturePlan {
    private CapturePlan() {}

    /**
     * @param secondaryMotion a second camera should run for motion detection (it needs the main camera session
     *                        open too, to probe whether the phone can use both)
     */
    static boolean cameraNeeded(boolean streaming, boolean timelapseActive, boolean primaryMotion,
                                boolean secondaryMotion) {
        return streaming || timelapseActive || primaryMotion || secondaryMotion;
    }

    /** H.264 encoder: for RTSP viewers or for motion clips. */
    static boolean encoderNeeded(boolean streaming, boolean clips) {
        return streaming || clips;
    }

    /** Microphone and AAC encoder: only if audio is enabled AND the stream or motion clips can use it. */
    static boolean microphoneNeeded(boolean audioSetting, boolean streaming, boolean clips) {
        return audioSetting && (streaming || clips);
    }
}
