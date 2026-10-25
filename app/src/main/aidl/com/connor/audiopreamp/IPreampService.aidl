package com.connor.audiopreamp;

interface IPreampService {
    void setGain(int gainMb);
    void watch(int gainMb, in IBinder b);
    void pause();
    void clear();
    String status();
}
