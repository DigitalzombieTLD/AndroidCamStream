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

    /** Null while audio is disabled or not running. */
    AudioHub audio();
}
