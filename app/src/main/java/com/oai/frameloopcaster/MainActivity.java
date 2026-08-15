package com.oai.frameloopcaster;

import android.app.Activity;
import android.annotation.SuppressLint;
import android.content.pm.ActivityInfo;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MainActivity extends Activity implements StreamController.Listener {
    private static final int REQ_TREE = 1001;
    private static final String PREFS = "frame_loop_prefs";
    private static final String KEY_TREE = "tree_uri";

    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final List<MediaItem> media = new ArrayList<>();
    private final List<UpnpRenderer> renderers = new ArrayList<>();

    private ThumbnailAdapter mediaAdapter;
    private ArrayAdapter<UpnpRenderer> rendererAdapter;
    private GridView grid;
    private Spinner tvSpinner;
    private CheckBox landscapeFirst;
    private CheckBox dualView;
    private ZoomPanImageView preview;
    private TextView selectedInfo;
    private TextView framingInfo;
    private TextView status;
    private View statusContainer;
    private ProgressBar statusProgress;
    private RadioButton loopMode;
    private RadioButton pingPongMode;
    private MediaItem selected;
    private StreamController streamController;
    private LinearLayout root;
    private View folderRow;
    private View tvRow;
    private View modeRow;
    private View framingRow;
    private View actionRow;
    private Button fullFrame;
    private Button clearCache;
    private Future<?> scanTask;
    private int scanGeneration;
    private boolean streamStatusHasPriority;
    private boolean fullScreenFraming;
    private OnBackInvokedCallback backCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        streamController = ((FrameLoopApplication) getApplication()).streamController();
        buildUi();
        streamController.setListener(this);
        streamController.refreshCacheUsage();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback = this::handleBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }

        String saved = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_TREE, null);
        if (saved != null) {
            try { scanFolder(Uri.parse(saved)); }
            catch (Exception ignored) {}
        }
        discoverTvs();
    }

    private void buildUi() {
        int pad = dp(8);
        FrameLayout shell = new FrameLayout(this);
        shell.setBackgroundColor(Color.rgb(62, 65, 70));
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Color.rgb(245, 245, 245));
        shell.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        shell.setOnApplyWindowInsetsListener((view, insets) -> {
            // Android 15+ enforces edge-to-edge layouts for recent target SDKs. Keep every control
            // below the status bar. The dark shell remains visible behind the white system icons.
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) root.getLayoutParams();
            params.topMargin = top;
            root.setLayoutParams(params);
            root.setPadding(pad, pad, pad, pad + bottom);
            return insets;
        });
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().getDecorView().setSystemUiVisibility(
                getWindow().getDecorView().getSystemUiVisibility() &
                        ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        setContentView(shell);
        shell.requestApplyInsets();

        LinearLayout folderControls = row();
        folderRow = folderControls;
        Button pickFolder = button("Choose folder");
        landscapeFirst = new CheckBox(this);
        landscapeFirst.setText("Landscape first");
        landscapeFirst.setChecked(true);
        Button rescan = button("Rescan");
        folderControls.addView(pickFolder, new LinearLayout.LayoutParams(0, dp(44), 1f));
        folderControls.addView(landscapeFirst, new LinearLayout.LayoutParams(0, dp(44), 1.25f));
        folderControls.addView(rescan, new LinearLayout.LayoutParams(0, dp(44), 0.8f));
        root.addView(folderControls);

        LinearLayout tvControls = row();
        tvRow = tvControls;
        tvSpinner = new Spinner(this);
        rendererAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, renderers);
        tvSpinner.setAdapter(rendererAdapter);
        Button discover = button("Discover TVs");
        tvControls.addView(tvSpinner, new LinearLayout.LayoutParams(0, dp(44), 1.7f));
        tvControls.addView(discover, new LinearLayout.LayoutParams(0, dp(44), 1f));
        root.addView(tvControls);

        grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(3));
        grid.setVerticalSpacing(dp(3));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        mediaAdapter = new ThumbnailAdapter(this);
        grid.setAdapter(mediaAdapter);
        root.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        selectedInfo = new TextView(this);
        selectedInfo.setText("Select an image or video.");
        selectedInfo.setTextSize(12f);
        selectedInfo.setPadding(0, dp(4), 0, dp(3));
        root.addView(selectedInfo);

        preview = new ZoomPanImageView(this);
        preview.setBackgroundColor(Color.BLACK);
        root.addView(preview, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout settings = row();
        modeRow = settings;
        RadioGroup modes = new RadioGroup(this);
        modes.setOrientation(RadioGroup.HORIZONTAL);
        loopMode = new RadioButton(this);
        loopMode.setId(View.generateViewId());
        loopMode.setText("Loop");
        loopMode.setChecked(true);
        pingPongMode = new RadioButton(this);
        pingPongMode.setId(View.generateViewId());
        pingPongMode.setText("Loop + reverse");
        modes.addView(loopMode);
        modes.addView(pingPongMode);
        settings.addView(modes, new LinearLayout.LayoutParams(0, dp(48), 1.8f));
        root.addView(settings);

        LinearLayout framingControls = row();
        framingRow = framingControls;
        dualView = new CheckBox(this);
        dualView.setText("Dual view");
        dualView.setEnabled(false);
        Button resetFrame = button("Reset framing");
        fullFrame = button("Full-screen setup");
        framingControls.addView(dualView, new LinearLayout.LayoutParams(0, dp(44), 1f));
        framingControls.addView(resetFrame, new LinearLayout.LayoutParams(0, dp(44), 1f));
        framingControls.addView(fullFrame, new LinearLayout.LayoutParams(0, dp(44), 1.2f));
        root.addView(framingControls);

        framingInfo = new TextView(this);
        framingInfo.setText("Zoom 1.00 | center 0.00, 0.00 | pinch + drag the preview");
        framingInfo.setTextSize(12f);
        root.addView(framingInfo);

        LinearLayout actions = row();
        actionRow = actions;
        Button cast = button("CAST");
        Button stop = button("STOP");
        clearCache = button("Clear cache");
        actions.addView(cast, new LinearLayout.LayoutParams(0, dp(48), 1f));
        actions.addView(stop, new LinearLayout.LayoutParams(0, dp(48), 1f));
        actions.addView(clearCache, new LinearLayout.LayoutParams(0, dp(48), 1f));
        root.addView(actions);

        LinearLayout statusStrip = row();
        statusContainer = statusStrip;
        statusStrip.setPadding(dp(8), dp(3), dp(8), dp(3));
        statusStrip.setBackgroundColor(Color.rgb(238, 238, 238));
        statusProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        statusProgress.setIndeterminate(true);
        statusProgress.setVisibility(View.GONE);
        statusStrip.addView(statusProgress, new LinearLayout.LayoutParams(dp(28), dp(28)));
        status = new TextView(this);
        status.setText("Ready.");
        status.setTextSize(12f);
        status.setMinHeight(dp(38));
        status.setGravity(Gravity.CENTER_VERTICAL);
        statusStrip.addView(status, new LinearLayout.LayoutParams(0, dp(42), 1f));
        root.addView(statusStrip);

        pickFolder.setOnClickListener(v -> chooseFolder());
        rescan.setOnClickListener(v -> rescanSavedFolder());
        discover.setOnClickListener(v -> discoverTvs());
        landscapeFirst.setOnCheckedChangeListener((buttonView, isChecked) -> sortAndRefresh());
        resetFrame.setOnClickListener(v -> preview.resetFraming());
        fullFrame.setOnClickListener(v -> setFullScreenFraming(!fullScreenFraming));
        dualView.setOnCheckedChangeListener((buttonView, isChecked) -> {
            preview.setDualView(isChecked);
            updateFramingInfo(preview.getZoomFactor(), preview.getCenterXNormalized(),
                    preview.getCenterYNormalized());
        });
        clearCache.setOnClickListener(v -> streamController.clearCache());
        stop.setOnClickListener(v -> streamController.stop());
        cast.setOnClickListener(v -> startCast());

        grid.setOnItemClickListener((parent, view, position, id) -> selectMedia(mediaAdapter.getMediaItem(position)));
        preview.setListener(this::updateFramingInfo);
        tvSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateOutputFormat();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {
                updateOutputFormat();
            }
        });
    }

    private void chooseFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION |
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        startActivityForResult(intent, REQ_TREE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_TREE || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {}
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_TREE, tree.toString()).apply();
        scanFolder(tree);
    }

    private void rescanSavedFolder() {
        String saved = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_TREE, null);
        if (saved == null) {
            toast("Choose a folder first.");
            return;
        }
        scanFolder(Uri.parse(saved));
    }

    private void scanFolder(Uri tree) {
        final int generation = ++scanGeneration;
        Future<?> previous = scanTask;
        if (previous != null) previous.cancel(true);
        if (!streamStatusHasPriority) setStatus("Scanning folder...");
        scanTask = io.submit(() -> {
            try {
                List<MediaItem> found = MediaScanner.scanFolder(this, tree, partial ->
                        runOnUiThread(() -> showScanProgress(generation, partial)));
                runOnUiThread(() -> {
                    if (generation != scanGeneration) return;
                    media.clear();
                    media.addAll(found);
                    sortAndRefresh();
                    if (!streamStatusHasPriority) {
                        setStatus("Found " + found.size() +
                                " media files. Thumbnails load progressively as you scroll.");
                    }
                });
            } catch (InterruptedException ignored) {
                // A newer folder scan replaced this one.
            } catch (Exception e) {
                if (generation != scanGeneration) return;
                onError("Folder scan failed: " + e.getMessage(), e);
            }
        });
    }

    private void showScanProgress(int generation, List<MediaItem> partial) {
        if (generation != scanGeneration || isFinishing() || isDestroyed()) return;
        media.clear();
        media.addAll(partial);
        sortAndRefresh();
        if (!streamStatusHasPriority) {
            setStatus("Scanning folder... " + partial.size() + " media found so far.");
        }
    }

    private void sortAndRefresh() {
        if (landscapeFirst != null && landscapeFirst.isChecked()) MediaScanner.sortLandscapeFirst(media);
        else MediaScanner.sortNewestFirst(media);
        if (mediaAdapter != null) mediaAdapter.setItems(media);
    }

    private void selectMedia(MediaItem item) {
        selected = item;
        dualView.setChecked(false);
        preview.resetFraming();
        selectedInfo.setText(String.format(Locale.US, "%s | %dx%d%s",
                item.name, item.width, item.height,
                item.isVideo() ? String.format(Locale.US, " | %.2f s", item.durationMs / 1000.0) : " | image"));
        if (!streamStatusHasPriority) setStatus("Loading preview...");
        io.submit(() -> {
            try {
                Bitmap bitmap = MediaPreviewLoader.load(this, item, new Size(1280, 720));
                runOnUiThread(() -> {
                    if (selected != item) return;
                    preview.setImageBitmap(bitmap);
                    updateDualAvailability();
                    if (!streamStatusHasPriority) setStatus("Ready to cast.");
                });
            } catch (Exception e) {
                e.printStackTrace();
                runOnUiThread(() -> {
                    if (selected != item || streamStatusHasPriority) return;
                    String message = "Preview failed: " + e.getMessage();
                    setStatus(message);
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void discoverTvs() {
        setStatus("Discovering DLNA/UPnP renderers on Wi-Fi...");
        io.submit(() -> {
            try {
                List<UpnpRenderer> found = UpnpDiscovery.discover(this);
                runOnUiThread(() -> {
                    renderers.clear();
                    renderers.addAll(found);
                    rendererAdapter.notifyDataSetChanged();
                    updateOutputFormat();
                    setStatus(found.isEmpty()
                            ? "No MediaRenderer found. Confirm phone and TV are on the same Wi-Fi."
                            : "Found " + found.size() + " renderer(s). TV canvas: " +
                                    currentOutputSpec().summary());
                });
            } catch (Exception e) {
                onError("TV discovery failed: " + e.getMessage(), e);
            }
        });
    }

    private void startCast() {
        if (selected == null) {
            toast("Select a media file first.");
            return;
        }
        if (renderers.isEmpty() || tvSpinner.getSelectedItem() == null) {
            toast("Discover and select the TV first.");
            return;
        }
        UpnpRenderer renderer = (UpnpRenderer) tvSpinner.getSelectedItem();
        StreamController.Mode mode = pingPongMode.isChecked()
                ? StreamController.Mode.PING_PONG : StreamController.Mode.LOOP;
        StreamController.Framing framing = new StreamController.Framing(
                preview.getZoomFactor(), preview.getCenterXNormalized(), preview.getCenterYNormalized(),
                dualView.isChecked());
        streamStatusHasPriority = true;
        streamController.start(selected, renderer, mode, framing);
    }

    @Override
    public void onStatus(String text) {
        runOnUiThread(() -> {
            if (text.startsWith("Stopped") || text.startsWith("Prepared-media cache cleared")) {
                streamStatusHasPriority = false;
            } else if (text.startsWith("Preparing") || text.startsWith("Starting") ||
                    text.startsWith("Sending") || text.startsWith("Switching") ||
                    text.startsWith("Casting")) {
                streamStatusHasPriority = true;
            }
            setStatus(text);
        });
    }

    @Override
    public void onError(String message, Throwable error) {
        if (error != null) error.printStackTrace();
        runOnUiThread(() -> {
            streamStatusHasPriority = false;
            setStatus(message);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        });
    }

    @Override
    public void onCacheUsage(long bytes, int preparedFiles) {
        runOnUiThread(() -> {
            if (clearCache == null) return;
            clearCache.setText(bytes <= 0 ? "Clear cache" : "Clear " + formatBytes(bytes));
            clearCache.setContentDescription(String.format(Locale.US,
                    "Clear prepared-media cache: %s in %d file(s)",
                    formatBytes(bytes), preparedFiles));
        });
    }

    private void updateOutputFormat() {
        OutputSpec output = currentOutputSpec();
        if (preview != null) preview.setOutputAspect(output.aspect());
        updateDualAvailability();
    }

    private OutputSpec currentOutputSpec() {
        Object selectedRenderer = tvSpinner == null ? null : tvSpinner.getSelectedItem();
        return selectedRenderer instanceof UpnpRenderer
                ? ((UpnpRenderer) selectedRenderer).outputSpec
                : OutputSpec.FALLBACK;
    }

    private void updateDualAvailability() {
        if (dualView == null) return;
        boolean eligible = StreamController.isDualEligible(selected, currentOutputSpec());
        dualView.setEnabled(eligible);
        dualView.setAlpha(eligible ? 1f : 0.45f);
        if (!eligible && dualView.isChecked()) dualView.setChecked(false);
        dualView.setContentDescription(eligible
                ? "Dual view: original at left and framed copy at right"
                : "Dual view requires at least one third of the TV width to remain at right");
    }

    private void updateFramingInfo(float zoom, float x, float y) {
        if (framingInfo == null) return;
        OutputSpec output = currentOutputSpec();
        framingInfo.setText(String.format(Locale.US,
                "%s %.2f | center %.2f, %.2f | pinch + drag\nOutput: %s",
                dualView != null && dualView.isChecked() ? "Dual zoom" : "Zoom", zoom, x, y,
                output.summary()));
    }

    private void setFullScreenFraming(boolean enabled) {
        fullScreenFraming = enabled;
        int visibility = enabled ? View.GONE : View.VISIBLE;
        folderRow.setVisibility(visibility);
        tvRow.setVisibility(visibility);
        grid.setVisibility(visibility);
        selectedInfo.setVisibility(visibility);
        modeRow.setVisibility(visibility);
        actionRow.setVisibility(visibility);
        statusContainer.setVisibility(visibility);
        fullFrame.setText(enabled ? "Done" : "Full-screen setup");
        preview.setLayoutParams(enabled
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
        setRequestedOrientation(enabled
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    }

    private static String formatBytes(long bytes) {
        double mib = bytes / (1024.0 * 1024.0);
        if (mib < 10.0) return String.format(Locale.US, "%.1f MB", mib);
        if (mib < 1024.0) return String.format(Locale.US, "%.0f MB", mib);
        return String.format(Locale.US, "%.2f GB", mib / 1024.0);
    }

    private void setStatus(String text) {
        if (status == null) return;
        status.setText(text);
        String normalized = text == null ? "" : text.toLowerCase(Locale.ROOT);
        boolean busy = normalized.startsWith("scanning") ||
                normalized.startsWith("discovering") ||
                normalized.startsWith("loading") ||
                normalized.startsWith("preparing") ||
                normalized.startsWith("starting") ||
                normalized.startsWith("sending") ||
                normalized.startsWith("switching");
        boolean failed = normalized.startsWith("unable") ||
                normalized.contains(" failed") || normalized.startsWith("stream process stopped");
        statusProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        status.setTypeface(Typeface.DEFAULT, busy ? Typeface.BOLD : Typeface.NORMAL);
        statusContainer.setBackgroundColor(failed
                ? Color.rgb(255, 205, 210)
                : (busy ? Color.rgb(255, 224, 130)
                : (normalized.startsWith("casting") ? Color.rgb(220, 237, 220)
                : Color.rgb(238, 238, 238))));
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private Button button(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        return b;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @SuppressLint("GestureBackNavigation")
    @Override
    public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (fullScreenFraming) {
            setFullScreenFraming(false);
            return;
        }
        finishAfterTransition();
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
        scanGeneration++;
        if (scanTask != null) scanTask.cancel(true);
        if (mediaAdapter != null) mediaAdapter.shutdown();
        if (streamController != null) streamController.clearListener(this);
        io.shutdownNow();
        super.onDestroy();
    }
}
