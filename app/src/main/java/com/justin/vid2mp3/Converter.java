package com.justin.vid2mp3;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;

import java.io.File;

/**
 * Converts any video Media3 can read (AVI, MKV, MOV, 3GP, FLV, TS, MP4…) into an MP4 with
 * H.264 video and AAC audio, using Google's Media3 Transformer. Must be used on the main thread.
 */
public class Converter {

    public interface Callback {
        void onProgress(float fraction);
        void onDone(Throwable error); // null on success
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Transformer transformer;
    private Runnable poller;
    private Callback cb;

    /** Thrown/reported when the user stops the job. */
    public static class Cancelled extends RuntimeException {
        public Cancelled() { super("Cancelled"); }
    }

    public void start(Context ctx, Uri input, File output, boolean audioOnly, Callback callback) {
        output.delete();
        this.cb = callback;
        transformer = new Transformer.Builder(ctx)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(new Transformer.Listener() {
                    @Override
                    public void onCompleted(Composition composition, ExportResult result) {
                        deliver(null);
                    }

                    @Override
                    public void onError(Composition composition, ExportResult result, ExportException e) {
                        deliver(new AudioDecoder.UserException(describe(e)));
                    }
                })
                .build();
        EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(input))
                .setRemoveVideo(audioOnly)
                .build();
        transformer.start(item, output.getAbsolutePath());

        final ProgressHolder holder = new ProgressHolder();
        poller = new Runnable() {
            @Override
            public void run() {
                if (transformer == null) return;
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE && cb != null) {
                    cb.onProgress(holder.progress / 100f);
                }
                handler.postDelayed(this, 250);
            }
        };
        handler.postDelayed(poller, 250);
    }

    public void cancel() {
        if (transformer != null) {
            transformer.cancel();
            deliver(new Cancelled());
        }
    }

    private void deliver(Throwable error) {
        finish();
        Callback c = cb;
        cb = null;
        if (c != null) c.onDone(error);
    }

    private void finish() {
        if (poller != null) handler.removeCallbacks(poller);
        poller = null;
        transformer = null;
    }

    static String describe(ExportException e) {
        String code = e.getErrorCodeName();
        if (code != null && code.contains("DECODER")) {
            return "Your phone can't decode the video/audio format inside this file (" + code + ").";
        }
        if (code != null && (code.contains("PARSING") || code.contains("UNSUPPORTED"))) {
            return "This file's format isn't supported (" + code + ").";
        }
        String m = e.getMessage();
        return "Conversion failed: " + (m != null ? m : code);
    }
}
