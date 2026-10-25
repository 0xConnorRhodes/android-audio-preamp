package com.connor.audiopreamp;

interface IPreampService {
    void setGain(int gainMb);
    void clear();
    String status();
}
