package com.oai.frameloopcaster;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class ThumbnailAdapter extends BaseAdapter {
    private final Context context;
    private final List<MediaItem> items = new ArrayList<>();
    private final ExecutorService thumbnails = Executors.newFixedThreadPool(3);
    private final Set<String> inFlight = Collections.synchronizedSet(new HashSet<>());
    private final Map<String, List<WeakReference<ImageView>>> waitingViews = new HashMap<>();
    private final Object waitingLock = new Object();
    private final LruCache<String, Bitmap> cache;

    ThumbnailAdapter(Context context) {
        this.context = context;
        int maxKb = (int) Math.min(64 * 1024L, Runtime.getRuntime().maxMemory() / 1024L / 8L);
        cache = new LruCache<>(Math.max(8 * 1024, maxKb)) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return Math.max(1, value.getAllocationByteCount() / 1024);
            }
        };
    }

    void setItems(List<MediaItem> newItems) {
        items.clear();
        items.addAll(newItems);
        notifyDataSetChanged();
    }

    MediaItem getMediaItem(int position) {
        return items.get(position);
    }

    @Override public int getCount() { return items.size(); }
    @Override public Object getItem(int position) { return items.get(position); }
    @Override public long getItemId(int position) { return position; }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        Holder holder;
        if (convertView == null) {
            LinearLayout root = new LinearLayout(context);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(3), dp(3), dp(3), dp(3));
            root.setLayoutParams(new AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(150)));

            ImageView image = new ImageView(context);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundColor(Color.rgb(30, 30, 30));
            root.addView(image, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            TextView label = new TextView(context);
            label.setTextSize(11f);
            label.setGravity(Gravity.CENTER_VERTICAL);
            label.setSingleLine(true);
            root.addView(label, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(28)));

            holder = new Holder(image, label);
            root.setTag(holder);
            convertView = root;
        } else {
            holder = (Holder) convertView.getTag();
        }

        MediaItem item = items.get(position);
        String tag = item.uri.toString();
        holder.image.setTag(tag);
        holder.label.setText(item.name + (item.isVideo() ? "  [video]" : ""));

        Bitmap cached = cache.get(tag);
        if (cached != null) {
            holder.image.setImageBitmap(cached);
            return convertView;
        }
        holder.image.setImageDrawable(null);

        // Progressive folder-scan updates may rebind the same visible cell many times. Do not
        // decode the same thumbnail concurrently for every partial adapter refresh.
        boolean startDecode;
        synchronized (waitingLock) {
            waitingViews.computeIfAbsent(tag, unused -> new ArrayList<>())
                    .add(new WeakReference<>(holder.image));
            startDecode = inFlight.add(tag);
        }
        if (!startDecode) return convertView;

        thumbnails.submit(() -> {
            try {
                Bitmap bitmap = MediaPreviewLoader.load(context, item, new Size(420, 280));
                cache.put(tag, bitmap);
                parent.post(() -> {
                    List<WeakReference<ImageView>> waiters;
                    synchronized (waitingLock) {
                        waiters = waitingViews.remove(tag);
                    }
                    if (waiters == null) return;
                    for (WeakReference<ImageView> reference : waiters) {
                        ImageView image = reference.get();
                        if (image != null && tag.equals(image.getTag())) image.setImageBitmap(bitmap);
                    }
                });
            } catch (Exception ignored) {
                synchronized (waitingLock) {
                    waitingViews.remove(tag);
                }
            } finally {
                inFlight.remove(tag);
            }
        });
        return convertView;
    }

    void shutdown() {
        thumbnails.shutdownNow();
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private static final class Holder {
        final ImageView image;
        final TextView label;
        Holder(ImageView image, TextView label) {
            this.image = image;
            this.label = label;
        }
    }
}
