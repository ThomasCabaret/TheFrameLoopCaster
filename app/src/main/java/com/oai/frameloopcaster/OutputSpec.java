package com.oai.frameloopcaster;

import java.util.Locale;

/** TV canvas used by both the framing preview and FFmpeg. */
final class OutputSpec {
    static final int MAX_WIDTH = 1920;
    static final int MAX_HEIGHT = 1080;
    static final OutputSpec FALLBACK = new OutputSpec(1920, 1080, false);

    final int width;
    final int height;
    final boolean tvReported;

    private OutputSpec(int width, int height, boolean tvReported) {
        this.width = even(Math.max(2, width));
        this.height = even(Math.max(2, height));
        this.tvReported = tvReported;
    }

    static OutputSpec fromReportedSize(int nativeWidth, int nativeHeight, boolean tvReported) {
        if (nativeWidth <= 0 || nativeHeight <= 0) return FALLBACK;
        double aspect = (double) nativeWidth / nativeHeight;
        if (!Double.isFinite(aspect) || aspect < 0.5 || aspect > 4.0) return FALLBACK;

        int width;
        int height;
        if (aspect >= (double) MAX_WIDTH / MAX_HEIGHT) {
            width = MAX_WIDTH;
            height = even((int) Math.round(width / aspect));
        } else {
            height = MAX_HEIGHT;
            width = even((int) Math.round(height * aspect));
        }
        return new OutputSpec(width, height, tvReported);
    }

    float aspect() {
        return (float) width / height;
    }

    String summary() {
        int gcd = gcd(width, height);
        String source = tvReported ? "TV-reported" : "16:9 fallback";
        return String.format(Locale.US, "%d:%d, %dx%d (%s)",
                width / gcd, height / gcd, width, height, source);
    }

    private static int even(int value) {
        return (value & 1) == 0 ? value : value + 1;
    }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int t = a % b;
            a = b;
            b = t;
        }
        return Math.max(1, Math.abs(a));
    }
}
