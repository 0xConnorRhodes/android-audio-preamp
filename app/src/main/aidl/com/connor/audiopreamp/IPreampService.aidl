package com.connor.audiopreamp;

interface IPreampService {
    // All gain params are TRUE dB — the same number shown on the slider.
    // DynamicsProcessing takes dB directly; LoudnessEnhancer millibels are
    // derived via PreampMath.toMillibels inside PreampEngine. Never pass
    // PreampMath.toMillibels() output into these (the v16 100x bug).
    void setGain(float gainDb);
    void watch(float gainDb, in IBinder b);
    void pause();
    void clear();
    String status();
    // Re-attach the effect to the current active output thread (route
    // changes can strand the old one). Safe order: new effect fully armed
    // before the old one is released.
    void rearm(float gainDb);
    // True when this host's effect is enabled, in control, and at gainDb.
    boolean effectHealthy(float gainDb);
    // Filtered `dumpsys media.audio_flinger` excerpt (thread list, devices,
    // effect chains) — shell uid can run dumpsys; the app uid can't.
    String dumpAf();
    // Run `sh -c <cmd>` as shell uid; output (capped). Used for codec
    // preference reads/writes (settings put global …) and diagnostics.
    String runCmd(String cmd);
}
