package com.oai.frameloopcaster;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;
import android.util.Size;

final class MediaPreviewLoader {
    private MediaPreviewLoader() {}

    static Bitmap load(Context context, MediaItem item, Size target) throws Exception {
        Exception thumbnailFailure = null;
        try {
            return context.getContentResolver().loadThumbnail(item.uri, target, null);
        } catch (Exception e) {
            thumbnailFailure = e;
        }

        try {
            Bitmap bitmap = item.isVideo()
                    ? loadVideoFrame(context, item, target)
                    : loadImage(context, item, target);
            if (bitmap == null) throw new IllegalStateException("No preview frame could be decoded");
            return bitmap;
        } catch (Exception fallbackFailure) {
            if (thumbnailFailure != null) fallbackFailure.addSuppressed(thumbnailFailure);
            throw fallbackFailure;
        }
    }

    private static Bitmap loadVideoFrame(Context context, MediaItem item, Size target)
            throws Exception {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, item.uri);
            Bitmap frame = retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    Math.max(1, target.getWidth()),
                    Math.max(1, target.getHeight()));
            if (frame == null) {
                frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST);
            }
            return scaleDown(frame, target.getWidth(), target.getHeight());
        } finally {
            try { retriever.release(); } catch (Exception ignored) {}
        }
    }

    private static Bitmap loadImage(Context context, MediaItem item, Size target)
            throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (ParcelFileDescriptor descriptor = context.getContentResolver()
                .openFileDescriptor(item.uri, "r")) {
            if (descriptor == null) throw new IllegalStateException("Cannot open image");
            BitmapFactory.decodeFileDescriptor(descriptor.getFileDescriptor(), null, bounds);
        }

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight,
                target.getWidth(), target.getHeight());
        try (ParcelFileDescriptor descriptor = context.getContentResolver()
                .openFileDescriptor(item.uri, "r")) {
            if (descriptor == null) throw new IllegalStateException("Cannot reopen image");
            Bitmap bitmap = BitmapFactory.decodeFileDescriptor(
                    descriptor.getFileDescriptor(), null, options);
            return scaleDown(bitmap, target.getWidth(), target.getHeight());
        }
    }

    private static int sampleSize(int width, int height, int targetWidth, int targetHeight) {
        int sample = 1;
        while (width / (sample * 2) >= Math.max(1, targetWidth) &&
                height / (sample * 2) >= Math.max(1, targetHeight)) {
            sample *= 2;
        }
        return sample;
    }

    private static Bitmap scaleDown(Bitmap bitmap, int targetWidth, int targetHeight) {
        if (bitmap == null) return null;
        double factor = Math.min(1.0, Math.min(
                (double) Math.max(1, targetWidth) / bitmap.getWidth(),
                (double) Math.max(1, targetHeight) / bitmap.getHeight()));
        if (factor >= 1.0) return bitmap;
        int width = Math.max(1, (int) Math.round(bitmap.getWidth() * factor));
        int height = Math.max(1, (int) Math.round(bitmap.getHeight() * factor));
        return Bitmap.createScaledBitmap(bitmap, width, height, true);
    }
}
