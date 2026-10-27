package com.connor.audiopreamp;

interface IPreampService {
    void setGain(int gainMb);
    void watch(int gainMb, in IBinder b);
    void pause();
    void clear();
    String status();
    // Re-attach the effect to the current active output thread (route
    // changes can strand the old one). Safe order: new effect fully armed
    // before the old one is released.
    void rearm(int gainMb);
    // True when this host's effect is enabled, in control, and at gainMb.
    boolean effectHealthy(int gainMb);
    // Filtered `dumpsys media.audio_flinger` excerpt (thread list, devices,
    // effect chains) — shell uid can run dumpsys; the app uid can't.
    String dumpAf();
    // Run `sh -c <cmd>` as shell uid; output (capped). Used for codec
    // preference reads/writes (settings put global …) and diagnostics.
    String runCmd(String cmd);
}
