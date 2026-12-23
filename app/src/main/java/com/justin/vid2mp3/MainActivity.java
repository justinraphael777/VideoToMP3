package com.justin.vid2mp3;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaExtractor;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

public class MainActivity extends Activity {

    private static final int REQ_MP3_GALLERY = 1, REQ_MP3_FILES = 2, REQ_MP4 = 3;
    private static final String AUDIO_FOLDER = "Music/Video to MP3";
    private static final String VIDEO_FOLDER = "Movies/Video to MP3";
    private static final int MAX_PICK = 50;

    // colours
    private static final int BG = 0xFFF5F2FA, CARD = 0xFFFFFFFF, ACCENT = 0xFF6750A4, ACCENT_LIGHT = 0xFFEADDFF,
            TEXT = 0xFF1C1B1F, TEXT2 = 0xFF625B71, OK = 0xFF2E7D32, ERR = 0xFFB3261E;

    // UI
    private LinearLayout progressCard, resultsCard, resultsBox, enhanceBody;
    private TextView progressTitle, progressFile, status, enhanceHint;
    private ProgressBar progress;
    private Button galleryBtn, filesBtn, mp4Btn, reexportBtn, stopBtn;
    private Switch moduleSwitch, swNoise, swClarity, swReverb, swNormalize;
    private SeekBar sbNoise, sbReverb;
    private final Button[] bitrateBtns = new Button[3];
    private static final int[] BITRATES = {128, 192, 320};
    private int bitrate = 192;

    // batch state (touched on the main thread only, except the volatile flags)
    private static class Job {
        final Uri uri; final boolean toMp4; final String name;
        Job(Uri u, boolean m, String n) { uri = u; toMp4 = m; name = n; }
    }
    private final List<Job> jobs = new ArrayList<>();
    private int jobIndex;
    private volatile boolean busy, cancelRequested;
    private Converter converter;
    private AudioFx.Settings batchFx;   // null = no enhanced copies
    private int batchBitrate;
    private int okCount, failCount;

    // last extracted audio, kept for "re-export enhanced"
    private File pcmFile;
    private volatile int pcmRate, pcmChannels;
    private volatile String lastName;

    private MediaPlayer player;
    private Button playingBtn;
    private SharedPreferences prefs;
    private long lastUiUpdate;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("settings", 0);
        bitrate = prefs.getInt("bitrate", 192);
        getWindow().setStatusBarColor(ACCENT);
        setContentView(buildUi());
        loadFxPrefs();
        pcmFile = new File(getCacheDir(), "audio.pcm");
        pcmFile.delete();
        handleShareIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleShareIntent(intent);
    }

    private void handleShareIntent(Intent in) {
        if (in == null) return;
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(in.getAction())) {
            Parcelable p = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (p instanceof Uri) uris.add((Uri) p);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())) {
            ArrayList<Parcelable> list = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) for (Parcelable p : list) if (p instanceof Uri) uris.add((Uri) p);
        }
        if (!uris.isEmpty()) startBatch(uris, false);
    }

    @Override
    protected void onDestroy() {
        stopPlayback();
        cancelRequested = true;
        if (converter != null) converter.cancel();
        if (isFinishing() && pcmFile != null && !busy) pcmFile.delete();
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveFxPrefs();
    }

    // ------------------------------------------------------------------ UI

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(24));
        scroll.addView(root);

        // header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(4), dp(16), dp(4), dp(12));
        header.addView(text("Video to MP3", 26, TEXT, true));
        header.addView(text("Extract MP3s and convert AVI to MP4 — several files at once", 14, TEXT2, false));
        root.addView(header);

        // ---- Progress card (visible while working)
        progressCard = card();
        progressTitle = text("", 16, TEXT, true);
        progressCard.addView(progressTitle);
        progressFile = text("", 13, TEXT2, false);
        progressFile.setSingleLine(true);
        progressFile.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        progressCard.addView(progressFile, lpMatch(dp(4)));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progressCard.addView(progress, lpMatch(dp(10)));
        status = text("", 13, TEXT2, false);
        progressCard.addView(status, lpMatch(dp(4)));
        stopBtn = button("Stop", false);
        stopBtn.setOnClickListener(v -> requestStop());
        progressCard.addView(stopBtn, lpMatch(dp(12)));
        progressCard.setVisibility(View.GONE);
        root.addView(progressCard, lpMatch(dp(8)));

        // ---- Extract card
        LinearLayout c1 = card();
        c1.addView(text("1  ·  Extract MP3", 17, TEXT, true));
        c1.addView(text("Pick one or many videos. Works with AVI too.", 13, TEXT2, false), lpMatch(dp(2)));
        LinearLayout pickRow = row();
        galleryBtn = button("From gallery", true);
        filesBtn = button("From files", false);
        galleryBtn.setOnClickListener(v -> pickForMp3(true));
        filesBtn.setOnClickListener(v -> pickForMp3(false));
        pickRow.addView(galleryBtn, lpWeight());
        pickRow.addView(spacer());
        pickRow.addView(filesBtn, lpWeight());
        c1.addView(pickRow, lpMatch(dp(12)));

        c1.addView(text("MP3 quality", 13, TEXT2, false), lpMatch(dp(16)));
        LinearLayout br = row();
        for (int i = 0; i < 3; i++) {
            final int kbps = BITRATES[i];
            Button b = button(kbps + " kbps", false);
            b.setTextSize(13);
            b.setOnClickListener(v -> setBitrate(kbps));
            bitrateBtns[i] = b;
            if (i > 0) br.addView(spacer());
            br.addView(b, lpWeight());
        }
        c1.addView(br, lpMatch(dp(6)));
        setBitrate(bitrate);
        root.addView(c1, lpMatch(dp(14)));

        // ---- Enhance card
        LinearLayout c2 = card();
        LinearLayout eh = row();
        eh.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(text("2  ·  Enhance module", 17, TEXT, true));
        titles.addView(text("When on, every MP3 also gets an enhanced copy", 13, TEXT2, false));
        eh.addView(titles, lpWeight());
        moduleSwitch = new Switch(this);
        eh.addView(moduleSwitch);
        c2.addView(eh);

        enhanceBody = new LinearLayout(this);
        enhanceBody.setOrientation(LinearLayout.VERTICAL);
        swNoise = toggle("Noise reduction", "Removes steady background hiss, hum and wind");
        sbNoise = slider("Strength");
        swClarity = toggle("Voice clarity", "Cuts rumble and boominess, brightens voices");
        swReverb = toggle("Reverb", "Adds room / hall ambience");
        sbReverb = slider("Amount");
        swNormalize = toggle("Normalize volume", "Makes it as loud as possible without distortion");
        enhanceBody.addView(swNoise, lpMatch(dp(14)));
        enhanceBody.addView((View) sbNoise.getTag(), lpMatch(dp(2)));
        enhanceBody.addView(swClarity, lpMatch(dp(14)));
        enhanceBody.addView(swReverb, lpMatch(dp(14)));
        enhanceBody.addView((View) sbReverb.getTag(), lpMatch(dp(2)));
        enhanceBody.addView(swNormalize, lpMatch(dp(14)));
        reexportBtn = button("Re-export last MP3 with these settings", false);
        reexportBtn.setOnClickListener(v -> startReexport());
        enhanceBody.addView(reexportBtn, lpMatch(dp(18)));
        enhanceHint = text("Tweak the settings and re-export the last extracted file without picking it again.", 12, TEXT2, false);
        enhanceBody.addView(enhanceHint, lpMatch(dp(6)));
        c2.addView(enhanceBody, lpMatch(0));

        moduleSwitch.setOnCheckedChangeListener((b, on) -> {
            enhanceBody.setVisibility(on ? View.VISIBLE : View.GONE);
            prefs.edit().putBoolean("module", on).apply();
        });
        CompoundButton.OnCheckedChangeListener sliderVis = (b, on) -> updateSliderVisibility();
        swNoise.setOnCheckedChangeListener(sliderVis);
        swReverb.setOnCheckedChangeListener(sliderVis);
        root.addView(c2, lpMatch(dp(14)));

        // ---- Convert to MP4 card
        LinearLayout c3 = card();
        c3.addView(text("3  ·  Convert to MP4", 17, TEXT, true));
        c3.addView(text("Turns AVI (and MKV, MOV, 3GP, FLV…) into MP4 that plays everywhere. Pick as many as you like.",
                13, TEXT2, false), lpMatch(dp(2)));
        mp4Btn = button("Choose AVI / video files", true);
        mp4Btn.setOnClickListener(v -> pickForMp4());
        c3.addView(mp4Btn, lpMatch(dp(12)));
        root.addView(c3, lpMatch(dp(14)));

        // ---- Results card
        resultsCard = card();
        LinearLayout rh = row();
        rh.setGravity(Gravity.CENTER_VERTICAL);
        rh.addView(text("Saved files", 17, TEXT, true), lpWeight());
        Button clear = button("Clear", false);
        clear.setTextSize(13);
        clear.setMinHeight(dp(36));
        clear.setOnClickListener(v -> { stopPlayback(); resultsBox.removeAllViews(); resultsCard.setVisibility(View.GONE); });
        rh.addView(clear);
        resultsCard.addView(rh);
        resultsBox = new LinearLayout(this);
        resultsBox.setOrientation(LinearLayout.VERTICAL);
        resultsCard.addView(resultsBox, lpMatch(dp(4)));
        resultsCard.setVisibility(View.GONE);
        root.addView(resultsCard, lpMatch(dp(14)));

        TextView foot = text("MP3s go to Music › Video to MP3.  MP4s go to Movies › Video to MP3.", 12, TEXT2, false);
        foot.setGravity(Gravity.CENTER);
        root.addView(foot, lpMatch(dp(18)));

        refreshButtons();
        return scroll;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        styleButton(b, primary, false);
        b.setMinHeight(dp(48));
        return b;
    }

    private void styleButton(Button b, boolean primary, boolean selected) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(24));
        if (primary) {
            d.setColor(ACCENT);
            b.setTextColor(0xFFFFFFFF);
        } else if (selected) {
            d.setColor(ACCENT_LIGHT);
            d.setStroke(dp(2), ACCENT);
            b.setTextColor(ACCENT);
        } else {
            d.setColor(0xFFFFFFFF);
            d.setStroke(dp(1), 0xFF79747E);
            b.setTextColor(ACCENT);
        }
        b.setBackground(d);
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable d = new GradientDrawable();
        d.setColor(CARD);
        d.setCornerRadius(dp(20));
        c.setBackground(d);
        c.setElevation(dp(1));
        return c;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        return r;
    }

    private View spacer() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(10), 1));
        return v;
    }

    private Switch toggle(String title, String desc) {
        Switch s = new Switch(this);
        s.setText(title + "\n" + desc);
        s.setTextSize(15);
        s.setTextColor(TEXT);
        return s;
    }

    /** Returns a SeekBar whose tag holds the row (label + bar) to add to the layout. */
    private SeekBar slider(String label) {
        LinearLayout r = row();
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(8), 0, 0, 0);
        r.addView(text(label, 13, TEXT2, false), new LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT));
        SeekBar sb = new SeekBar(this);
        sb.setMax(100);
        r.addView(sb, lpWeight());
        sb.setTag(r);
        return sb;
    }

    private LinearLayout.LayoutParams lpMatch(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = top;
        return p;
    }

    private LinearLayout.LayoutParams lpWeight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private void setBitrate(int kbps) {
        bitrate = kbps;
        for (int i = 0; i < 3; i++) styleButton(bitrateBtns[i], false, BITRATES[i] == kbps);
        if (prefs != null) prefs.edit().putInt("bitrate", kbps).apply();
    }

    private void updateSliderVisibility() {
        ((View) sbNoise.getTag()).setVisibility(swNoise.isChecked() ? View.VISIBLE : View.GONE);
        ((View) sbReverb.getTag()).setVisibility(swReverb.isChecked() ? View.VISIBLE : View.GONE);
    }

    private void loadFxPrefs() {
        boolean module = prefs.getBoolean("module", false);
        moduleSwitch.setChecked(module);
        enhanceBody.setVisibility(module ? View.VISIBLE : View.GONE);
        swNoise.setChecked(prefs.getBoolean("noise", true));
        swClarity.setChecked(prefs.getBoolean("clarity", false));
        swReverb.setChecked(prefs.getBoolean("reverb", false));
        swNormalize.setChecked(prefs.getBoolean("normalize", true));
        sbNoise.setProgress(prefs.getInt("noiseAmt", 60));
        sbReverb.setProgress(prefs.getInt("reverbAmt", 40));
        updateSliderVisibility();
    }

    private void saveFxPrefs() {
        if (prefs == null || swNoise == null) return;
        prefs.edit()
                .putBoolean("noise", swNoise.isChecked())
                .putBoolean("clarity", swClarity.isChecked())
                .putBoolean("reverb", swReverb.isChecked())
                .putBoolean("normalize", swNormalize.isChecked())
                .putInt("noiseAmt", sbNoise.getProgress())
                .putInt("reverbAmt", sbReverb.getProgress())
                .apply();
    }

    private AudioFx.Settings currentFx() {
        AudioFx.Settings s = new AudioFx.Settings();
        s.noiseReduction = swNoise.isChecked();
        s.noiseStrength = sbNoise.getProgress() / 100f;
        s.clarity = swClarity.isChecked();
        s.reverb = swReverb.isChecked();
        s.reverbAmount = sbReverb.getProgress() / 100f;
        s.normalize = swNormalize.isChecked();
        return s;
    }

    private void refreshButtons() {
        boolean haveAudio = pcmFile != null && pcmFile.exists() && pcmRate > 0;
        for (Button b : new Button[]{galleryBtn, filesBtn, mp4Btn}) {
            b.setEnabled(!busy);
            b.setAlpha(busy ? 0.5f : 1f);
        }
        reexportBtn.setEnabled(!busy && haveAudio);
        reexportBtn.setAlpha(!busy && haveAudio ? 1f : 0.5f);
        enhanceHint.setVisibility(haveAudio ? View.GONE : View.VISIBLE);
        for (Button b : bitrateBtns) b.setEnabled(!busy);
        progressCard.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    // ------------------------------------------------------------------ picking

    private void pickForMp3(boolean gallery) {
        if (busy) return;
        Intent i;
        if (gallery && Build.VERSION.SDK_INT >= 33) {
            i = new Intent(MediaStore.ACTION_PICK_IMAGES);
            i.setType("video/*");
            i.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, Math.min(MAX_PICK, MediaStore.getPickImagesMaxLimit()));
        } else {
            i = filesIntent();
        }
        launchPicker(i, REQ_MP3_GALLERY);
    }

    private void pickForMp4() {
        if (busy) return;
        launchPicker(filesIntent(), REQ_MP4);
    }

    private Intent filesIntent() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "application/x-troff-msvideo", "application/octet-stream"});
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        return i;
    }

    private void launchPicker(Intent i, int req) {
        try {
            startActivityForResult(i, req);
        } catch (Exception e) {
            startActivityForResult(filesIntent(), req);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        startBatch(uris, requestCode == REQ_MP4);
    }

    // ------------------------------------------------------------------ batch engine

    private void startBatch(List<Uri> uris, boolean toMp4) {
        if (busy) {
            Toast.makeText(this, "Still working — wait for the current batch to finish", Toast.LENGTH_SHORT).show();
            return;
        }
        jobs.clear();
        for (Uri u : uris) jobs.add(new Job(u, toMp4, cleanName(queryName(u))));
        jobIndex = 0;
        okCount = failCount = 0;
        cancelRequested = false;
        batchBitrate = bitrate;
        batchFx = null;
        if (!toMp4 && moduleSwitch.isChecked()) {
            AudioFx.Settings s = currentFx();
            if (s.anyEnabled()) batchFx = s;
        }
        saveFxPrefs();
        busy = true;
        stopPlayback();
        getWindow().addFlags(0x80); // FLAG_KEEP_SCREEN_ON
        refreshButtons();
        processNext();
    }

    private void processNext() {
        converter = null;
        if (cancelRequested || jobIndex >= jobs.size()) {
            finishBatch();
            return;
        }
        final Job job = jobs.get(jobIndex);
        int n = jobs.size();
        progressTitle.setText((job.toMp4 ? "Converting to MP4" : "Extracting MP3") + (n > 1 ? "  ·  file " + (jobIndex + 1) + " of " + n : ""));
        progressFile.setText(job.name);
        lastUiUpdate = 0;
        showProgress(0f, "Starting…");
        if (job.toMp4) runMp4(job); else runMp3(job);
    }

    private void jobFinished() {
        runOnUiThread(() -> {
            jobIndex++;
            processNext();
        });
    }

    private void finishBatch() {
        busy = false;
        getWindow().clearFlags(0x80);
        refreshButtons();
        String msg;
        if (cancelRequested) msg = "Stopped. " + okCount + " file(s) saved.";
        else if (failCount == 0) msg = okCount == 1 ? "Done!" : "Done! " + okCount + " files saved.";
        else msg = okCount + " saved, " + failCount + " failed — see below.";
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private void requestStop() {
        cancelRequested = true;
        status.setText("Stopping…");
        if (converter != null) converter.cancel();
    }

    /** Thread-safe progress update; also aborts work if the user pressed Stop. */
    private void showProgress(final float fileFrac, final String label) {
        if (cancelRequested) throw new Converter.Cancelled();
        long now = System.currentTimeMillis();
        if (now - lastUiUpdate < 120 && fileFrac < 1f) return;
        lastUiUpdate = now;
        final float overall = (jobIndex + Math.max(0, Math.min(1, fileFrac))) / Math.max(1, jobs.size());
        runOnUiThread(() -> {
            progress.setProgress(Math.round(overall * 1000));
            status.setText(label + "  " + Math.round(Math.max(0, Math.min(1, fileFrac)) * 100) + "%");
        });
    }

    // ------------------------------------------------------------------ MP3 jobs

    private void runMp3(final Job job) {
        final int kbps = batchBitrate;
        final AudioFx.Settings fx = batchFx;
        new Thread(() -> {
            try {
                float[] stage = extractToPcm(job.uri);       // returns {start, span} of remaining progress
                final float base = stage[0], span = stage[1];
                final float encSpan = fx != null ? span * 0.4f : span;
                String name = job.name + ".mp3";
                Uri out = saveToStore(audioCollection(), AUDIO_FOLDER, "audio/mpeg", name,
                        os -> encodePcm(os, kbps, base, encSpan));
                lastName = job.name;
                addResult(name, out, false, null);
                if (fx != null) {
                    String ename = job.name + " (enhanced).mp3";
                    final int rate = pcmRate, ch = pcmChannels;
                    Uri eout = saveToStore(audioCollection(), AUDIO_FOLDER, "audio/mpeg", ename,
                            os -> AudioFx.process(pcmFile, rate, ch, fx, getCacheDir(), os, effectiveBitrate(kbps, rate), 5,
                                    (f, label) -> showProgress(base + encSpan + (span - encSpan) * f, label)));
                    addResult(ename, eout, false, fx.describe());
                }
                okCount++;
            } catch (Converter.Cancelled c) {
                // user stopped
            } catch (Throwable t) {
                failCount++;
                addError(job.name, errorText(t));
            }
            jobFinished();
        }).start();
    }

    /**
     * Decodes the video's audio to pcmFile. Uses Android's own extractor where it can, and
     * falls back to Media3 (which reads AVI and more) when the phone can't open the file.
     * Returns {progressBase, progressSpan} for the remaining stages.
     */
    private float[] extractToPcm(Uri uri) throws Exception {
        pcmRate = 0;
        MediaExtractor ex = new MediaExtractor();
        boolean opened = false;
        try {
            ex.setDataSource(this, uri, null);
            opened = true;
        } catch (Exception e) {
            ex.release();
        }
        float base = 0f;
        if (!opened) {
            // e.g. AVI: let Media3 pull the audio out into a temporary MP4 first
            File tmp = new File(getCacheDir(), "audio_tmp.mp4");
            convertBlocking(uri, tmp, true, 0f, 0.35f, "Reading audio…");
            ex = new MediaExtractor();
            ex.setDataSource(tmp.getAbsolutePath());
            base = 0.35f;
        }
        try {
            int track = AudioDecoder.selectAudioTrack(ex);
            if (track < 0) throw new AudioDecoder.UserException("This video has no audio track.");
            final float b0 = base, decSpan = (1f - base) * 0.45f;
            AudioDecoder.Result r = AudioDecoder.decode(ex, track, pcmFile, f -> showProgress(b0 + decSpan * f, "Extracting audio…"));
            pcmRate = r.sampleRate;
            pcmChannels = r.channels;
            return new float[]{b0 + decSpan, 1f - b0 - decSpan};
        } finally {
            ex.release();
            new File(getCacheDir(), "audio_tmp.mp4").delete();
        }
    }

    /** Runs a Media3 conversion from a worker thread and waits for it. */
    private void convertBlocking(final Uri in, final File out, final boolean audioOnly,
                                 final float base, final float span, final String label) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] err = new Throwable[1];
        runOnUiThread(() -> {
            if (cancelRequested) { err[0] = new Converter.Cancelled(); latch.countDown(); return; }
            converter = new Converter();
            converter.start(this, in, out, audioOnly, new Converter.Callback() {
                public void onProgress(float f) {
                    try { showProgress(base + span * f, label); } catch (Converter.Cancelled ignored) { }
                }
                public void onDone(Throwable e) { err[0] = e; latch.countDown(); }
            });
        });
        latch.await();
        converter = null;
        if (err[0] instanceof Converter.Cancelled) throw (Converter.Cancelled) err[0];
        if (err[0] instanceof Exception) throw (Exception) err[0];
        if (err[0] != null) throw new IOException(err[0]);
    }

    private int effectiveBitrate(int kbps, int rate) {
        if (rate < 16000) return Math.min(kbps, 64);
        if (rate < 32000) return Math.min(kbps, 160);
        return kbps;
    }

    private void encodePcm(OutputStream os, int kbps, float base, float span) throws IOException {
        final int ch = pcmChannels;
        Mp3Encoder enc = new Mp3Encoder(pcmRate, ch, effectiveBitrate(kbps, pcmRate), 5);
        InputStream in = new BufferedInputStream(new FileInputStream(pcmFile), 1 << 16);
        try {
            final int block = 4096;
            byte[] raw = new byte[block * ch * 2];
            short[] pcm = new short[block * ch];
            byte[] mp3 = new byte[Mp3Encoder.outBufSize(block)];
            long total = pcmFile.length(), done = 0;
            while (true) {
                int got = AudioFx.readFully(in, raw, raw.length);
                int frames = got / (2 * ch);
                if (frames == 0) break;
                for (int i = 0; i < frames * ch; i++) pcm[i] = (short) ((raw[2 * i] & 0xff) | (raw[2 * i + 1] << 8));
                os.write(mp3, 0, enc.encode(pcm, frames, mp3));
                done += got;
                showProgress(base + span * done / (float) total, "Converting to MP3…");
                if (got < raw.length) break;
            }
            os.write(mp3, 0, enc.flush(mp3));
        } finally {
            in.close();
            enc.close();
        }
    }

    // ------------------------------------------------------------------ re-export enhanced

    private void startReexport() {
        if (busy || pcmRate == 0 || lastName == null) return;
        final AudioFx.Settings s = currentFx();
        if (!s.anyEnabled()) {
            Toast.makeText(this, "Turn on at least one effect first", Toast.LENGTH_SHORT).show();
            return;
        }
        saveFxPrefs();
        jobs.clear();
        jobs.add(new Job(null, false, lastName));
        jobIndex = 0;
        okCount = failCount = 0;
        cancelRequested = false;
        busy = true;
        stopPlayback();
        getWindow().addFlags(0x80);
        refreshButtons();
        progressTitle.setText("Enhancing");
        progressFile.setText(lastName);
        final int kbps = bitrate, rate = pcmRate, ch = pcmChannels;
        final String name = lastName + " (enhanced).mp3";
        new Thread(() -> {
            try {
                Uri out = saveToStore(audioCollection(), AUDIO_FOLDER, "audio/mpeg", name,
                        os -> AudioFx.process(pcmFile, rate, ch, s, getCacheDir(), os, effectiveBitrate(kbps, rate), 5,
                                (f, label) -> showProgress(f, label)));
                addResult(name, out, false, s.describe());
                okCount++;
            } catch (Converter.Cancelled c) {
                // stopped
            } catch (Throwable t) {
                failCount++;
                addError(lastName, errorText(t));
            }
            jobFinished();
        }).start();
    }

    // ------------------------------------------------------------------ MP4 jobs

    private void runMp4(final Job job) {
        final File tmp = new File(getCacheDir(), "convert.mp4");
        converter = new Converter();
        converter.start(this, job.uri, tmp, false, new Converter.Callback() {
            public void onProgress(float f) {
                try { showProgress(f * 0.95f, "Converting…"); } catch (Converter.Cancelled ignored) { }
            }

            public void onDone(Throwable e) {
                converter = null;
                if (e instanceof Converter.Cancelled) {
                    tmp.delete();
                    jobFinished();
                    return;
                }
                if (e != null) {
                    tmp.delete();
                    failCount++;
                    addError(job.name, errorText(e));
                    jobFinished();
                    return;
                }
                new Thread(() -> {
                    try {
                        final String name = job.name + ".mp4";
                        final long total = Math.max(1, tmp.length());
                        Uri out = saveToStore(videoCollection(), VIDEO_FOLDER, "video/mp4", name, os -> {
                            InputStream in = new FileInputStream(tmp);
                            try {
                                byte[] buf = new byte[1 << 16];
                                long done = 0;
                                int r;
                                while ((r = in.read(buf)) > 0) {
                                    os.write(buf, 0, r);
                                    done += r;
                                    showProgress(0.95f + 0.05f * done / total, "Saving…");
                                }
                            } finally {
                                in.close();
                            }
                        });
                        addResult(name, out, true, null);
                        okCount++;
                    } catch (Converter.Cancelled c) {
                        // stopped
                    } catch (Throwable t) {
                        failCount++;
                        addError(job.name, errorText(t));
                    } finally {
                        tmp.delete();
                    }
                    jobFinished();
                }).start();
            }
        });
    }

    // ------------------------------------------------------------------ saving / results / playback

    interface Writer { void write(OutputStream os) throws IOException; }

    private Uri audioCollection() { return MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY); }

    private Uri videoCollection() { return MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY); }

    private Uri saveToStore(Uri collection, String folder, String mime, String displayName, Writer writer) throws IOException {
        ContentResolver cr = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
        v.put(MediaStore.MediaColumns.TITLE, displayName.substring(0, displayName.lastIndexOf('.')));
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(collection, v);
        if (uri == null) throw new IOException("Couldn't create the output file.");
        boolean ok = false;
        try {
            OutputStream os = cr.openOutputStream(uri);
            if (os == null) throw new IOException("Couldn't open the output file for writing.");
            OutputStream bos = new BufferedOutputStream(os, 1 << 16);
            try {
                writer.write(bos);
            } finally {
                bos.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            ok = true;
            return uri;
        } finally {
            if (!ok) try { cr.delete(uri, null, null); } catch (Throwable ignored) { }
        }
    }

    private void addResult(final String name, final Uri uri, final boolean video, final String note) {
        runOnUiThread(() -> {
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setPadding(0, dp(12), 0, dp(4));
            TextView t = text((video ? "🎬  " : "🎵  ") + name, 14, OK, true);
            t.setMaxLines(2);
            t.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            item.addView(t);
            if (note != null) item.addView(text(note, 12, TEXT2, false));
            LinearLayout r = row();
            final Button play = button(video ? "Open" : "▶  Play", false);
            play.setTextSize(14);
            play.setMinHeight(dp(40));
            Button share = button("Share", false);
            share.setTextSize(14);
            share.setMinHeight(dp(40));
            play.setOnClickListener(v -> { if (video) openVideo(uri); else togglePlay(uri, play); });
            share.setOnClickListener(v -> share(uri, video ? "video/mp4" : "audio/mpeg"));
            r.addView(play, lpWeight());
            r.addView(spacer());
            r.addView(share, lpWeight());
            item.addView(r, lpMatch(dp(6)));
            resultsBox.addView(item, 0);
            resultsCard.setVisibility(View.VISIBLE);
            refreshButtons();
        });
    }

    private void addError(final String name, final String msg) {
        runOnUiThread(() -> {
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setPadding(0, dp(12), 0, dp(4));
            item.addView(text("✗  " + name, 14, ERR, true));
            item.addView(text(msg, 12, TEXT2, false));
            resultsBox.addView(item, 0);
            resultsCard.setVisibility(View.VISIBLE);
        });
    }

    private void share(Uri uri, String mime) {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType(mime);
        i.putExtra(Intent.EXTRA_STREAM, uri);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "Share"));
    }

    private void openVideo(Uri uri) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, "video/mp4");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "No video player found", Toast.LENGTH_SHORT).show();
        }
    }

    private void togglePlay(Uri uri, final Button btn) {
        boolean wasThis = playingBtn == btn;
        stopPlayback();
        if (wasThis) return;
        try {
            player = new MediaPlayer();
            player.setDataSource(this, uri);
            player.setOnCompletionListener(mp -> stopPlayback());
            player.prepare();
            player.start();
            playingBtn = btn;
            btn.setText("■  Stop");
        } catch (Exception e) {
            stopPlayback();
            Toast.makeText(this, "Can't play: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void stopPlayback() {
        if (player != null) {
            try { player.stop(); } catch (Throwable ignored) { }
            player.release();
            player = null;
        }
        if (playingBtn != null) {
            playingBtn.setText("▶  Play");
            playingBtn = null;
        }
    }

    // ------------------------------------------------------------------ helpers

    private String errorText(Throwable t) {
        if (t instanceof AudioDecoder.UserException) return t.getMessage();
        if (t instanceof OutOfMemoryError) return "Ran out of memory — try a shorter video.";
        String m = t.getMessage();
        return "Something went wrong: " + (m != null ? m : t.getClass().getSimpleName());
    }

    private String queryName(Uri uri) {
        String name = null;
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        if (name == null) name = uri.getLastPathSegment();
        if (name == null) name = "video";
        return name;
    }

    private static String cleanName(String n) {
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        int dot = n.lastIndexOf('.');
        if (dot > 0) n = n.substring(0, dot);
        n = n.replaceAll("[\\\\/:*?\"<>|\\n\\r]", "_").trim();
        if (n.isEmpty()) n = "video";
        if (n.length() > 80) n = n.substring(0, 80);
        return n;
    }
}
