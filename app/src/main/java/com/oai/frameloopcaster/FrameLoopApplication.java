package com.oai.frameloopcaster;

import android.app.Application;

/** Owns the cast engine independently from any one Activity instance. */
public final class FrameLoopApplication extends Application {
    private StreamController streamController;

    @Override
    public void onCreate() {
        super.onCreate();
        streamController = new StreamController(this, null);
    }

    StreamController streamController() {
        return streamController;
    }
}
