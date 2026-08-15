package com.oai.frameloopcaster;

import android.net.Uri;

final class MediaItem {
    final Uri uri;
    final String name;
    final String mimeType;
    final long modifiedMs;
    final int width;
    final int height;
    final long durationMs;

    MediaItem(Uri uri, String name, String mimeType, long modifiedMs,
              int width, int height, long durationMs) {
        this.uri = uri;
        this.name = name;
        this.mimeType = mimeType;
        this.modifiedMs = modifiedMs;
        this.width = width;
        this.height = height;
        this.durationMs = durationMs;
    }

    boolean isVideo() {
        return mimeType != null && mimeType.startsWith("video/");
    }

    boolean isImage() {
        return mimeType != null && mimeType.startsWith("image/");
    }

    double landscapeRatio() {
        if (width <= 0 || height <= 0) return 0.0;
        return (double) width / (double) height;
    }
}
