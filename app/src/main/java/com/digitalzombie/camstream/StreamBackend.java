package com.digitalzombie.camstream;

/** What the HTTP server needs from the streaming service. */
interface StreamBackend {
    String capabilitiesJson();

    String statusJson();

    String settingsJson();

    /** Merges a (partial) settings JSON object, applies it and returns the resulting settings JSON. */
    String applySettings(String patchJson) throws Exception;

    byte[] webUi();

    JpegHub jpeg();

    /** False while video/audio streaming is switched off (the web interface keeps working). */
    boolean streamingEnabled();

    /** Null while audio is disabled or not running. */
    AudioHub audio();

    /**
     * Sets the custom overlay text of the live stream and/or the timelapse overlay (null = leave unchanged).
     * Returns the resulting texts as JSON.
     */
    String setOverlayText(String stream, String timelapse) throws Exception;

    /** Timelapse sessions on disk, or null if storage is unavailable. */
    TimelapseStore timelapseStore();

    /** HTTPS / certificate settings and status. The KAS password is never included (only whether one is set). */
    String httpsJson();

    /** config | request | forgetpassword; returns the new {@link #httpsJson()}. */
    String httpsAction(String json) throws Exception;

    /** Motion detection status, per-camera configuration and recorded clips. */
    String motionJson();

    /** config | secondary | retrysecondary | simulate | testsms | testurl | delete | clearlog */
    String motionAction(String json) throws Exception;

    /** Motion clips on disk (may be null). */
    MotionStore motionStore();

    /** The tail of the motion log as plain text. */
    String motionLogText();

    /** Frames recorded so far if {@code session} is the one being recorded, else -1. */
    long timelapseActiveFrames(String session);

    /** Timelapse status, configuration and session list. */
    String timelapseJson();

    /** {"action":"start"|"stop"|"delete"|"config", ...}; returns the new {@link #timelapseJson()}. */
    String timelapseAction(String json) throws Exception;
}
