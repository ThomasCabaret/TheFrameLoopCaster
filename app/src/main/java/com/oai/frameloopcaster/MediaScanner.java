package com.oai.frameloopcaster;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class MediaScanner {
    interface ProgressListener {
        void onProgress(List<MediaItem> items);
    }

    private MediaScanner() {}

    static List<MediaItem> scanFolder(Context context, Uri treeUri,
                                      ProgressListener progressListener) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        String treeId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId);

        String[] projection = new String[] {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };

        List<MediaItem> items = new ArrayList<>();
        try (Cursor cursor = resolver.query(children, projection, null, null, null)) {
            if (cursor == null) return items;
            int idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE);
            int modifiedCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED);

            while (cursor.moveToNext()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                String mime = cursor.getString(mimeCol);
                if (mime == null || !(mime.startsWith("image/") || mime.startsWith("video/"))) continue;

                String docId = cursor.getString(idCol);
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                String name = cursor.getString(nameCol);
                long modified = cursor.isNull(modifiedCol) ? 0L : cursor.getLong(modifiedCol);

                Metadata metadata = readMetadata(context, docUri, mime);
                items.add(new MediaItem(docUri, name, mime, modified,
                        metadata.width, metadata.height, metadata.durationMs));

                // Populate the gallery while large folders are still being scanned. A moderate
                // batch size avoids flooding the UI and thumbnail executor with duplicate work.
                if (progressListener != null &&
                        (items.size() == 12 || items.size() % 50 == 0)) {
                    progressListener.onProgress(new ArrayList<>(items));
                }
            }
        }
        return items;
    }

    static void sortLandscapeFirst(List<MediaItem> items) {
        items.sort(Comparator
                .comparingDouble(MediaItem::landscapeRatio).reversed()
                .thenComparing(Comparator.comparingLong((MediaItem i) -> i.modifiedMs).reversed())
                .thenComparing(i -> i.name == null ? "" : i.name, String.CASE_INSENSITIVE_ORDER));
    }

    static void sortNewestFirst(List<MediaItem> items) {
        items.sort(Comparator
                .comparingLong((MediaItem i) -> i.modifiedMs).reversed()
                .thenComparing(i -> i.name == null ? "" : i.name, String.CASE_INSENSITIVE_ORDER));
    }

    private static Metadata readMetadata(Context context, Uri uri, String mime) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(context, uri);
            boolean image = mime != null && mime.startsWith("image/");
            int w = parseInt(mmr.extractMetadata(image
                    ? MediaMetadataRetriever.METADATA_KEY_IMAGE_WIDTH
                    : MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int h = parseInt(mmr.extractMetadata(image
                    ? MediaMetadataRetriever.METADATA_KEY_IMAGE_HEIGHT
                    : MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int rotation = parseInt(mmr.extractMetadata(image
                    ? MediaMetadataRetriever.METADATA_KEY_IMAGE_ROTATION
                    : MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            if ((rotation % 180) != 0) {
                int t = w; w = h; h = t;
            }
            long duration = image ? 0L : parseLong(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            if (w > 0 && h > 0) return new Metadata(w, h, duration);
        } catch (Exception ignored) {
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }

        if (mime != null && mime.startsWith("image/")) {
            try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeStream(in, null, options);
                return new Metadata(options.outWidth, options.outHeight, 0L);
            } catch (Exception ignored) {}
        }
        return new Metadata(0, 0, 0L);
    }

    private static int parseInt(String value) {
        try { return value == null ? 0 : Integer.parseInt(value); }
        catch (Exception ignored) { return 0; }
    }

    private static long parseLong(String value) {
        try { return value == null ? 0L : Long.parseLong(value); }
        catch (Exception ignored) { return 0L; }
    }

    private static final class Metadata {
        final int width;
        final int height;
        final long durationMs;

        Metadata(int width, int height, long durationMs) {
            this.width = width;
            this.height = height;
            this.durationMs = durationMs;
        }
    }
}
