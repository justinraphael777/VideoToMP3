package com.justin.vid2mp3;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/** Decodes the first audio track of a MediaExtractor into raw 16-bit PCM (mono or stereo). */
public class AudioDecoder {

    public interface Progress { void update(float fraction); }

    public static class Result {
        public int sampleRate;
        public int channels;
    }

    /** Selects the first audio track; returns its index or -1. */
    public static int selectAudioTrack(MediaExtractor ex) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                ex.selectTrack(i);
                return i;
            }
        }
        return -1;
    }

    public static Result decode(MediaExtractor ex, int track, File pcmFile, Progress progress) throws IOException {
        MediaFormat fmt = ex.getTrackFormat(track);
        String mime = fmt.getString(MediaFormat.KEY_MIME);
        long durUs = fmt.containsKey(MediaFormat.KEY_DURATION) ? fmt.getLong(MediaFormat.KEY_DURATION) : 0;
        int srcCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int encoding = 2; // ENCODING_PCM_16BIT

        MediaCodec dec = null;
        OutputStream os = null;
        try {
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();

            os = new BufferedOutputStream(new FileOutputStream(pcmFile), 1 << 16);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, wroteAny = false;
            int outCh = Math.min(srcCh, 2);
            short[] sbuf = new short[0];
            float[] fbuf = new float[0];
            byte[] bytes = new byte[0];
            long idleLoops = 0;

            while (true) {
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(ii);
                        int size = ib == null ? -1 : ex.readSampleData(ib, 0);
                        if (size < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, size, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oi = dec.dequeueOutputBuffer(info, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    int newRate = of.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? of.getInteger(MediaFormat.KEY_SAMPLE_RATE) : rate;
                    int newCh = of.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : srcCh;
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    if (wroteAny && (newRate != rate || Math.min(newCh, 2) != outCh))
                        throw new UserException("The audio format changes mid-video, which isn't supported.");
                    rate = newRate; srcCh = newCh; outCh = Math.min(srcCh, 2);
                } else if (oi >= 0) {
                    idleLoops = 0;
                    ByteBuffer ob = dec.getOutputBuffer(oi);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        ByteBuffer bb = ob.slice().order(ByteOrder.nativeOrder());
                        int samples;
                        if (encoding == 4) { // float
                            FloatBuffer fb = bb.asFloatBuffer();
                            samples = fb.remaining();
                            if (fbuf.length < samples) fbuf = new float[samples];
                            fb.get(fbuf, 0, samples);
                            if (sbuf.length < samples) sbuf = new short[samples];
                            for (int i = 0; i < samples; i++) {
                                float v = fbuf[i];
                                if (v > 1f) v = 1f; else if (v < -1f) v = -1f;
                                sbuf[i] = (short) (v * 32767f);
                            }
                        } else if (encoding == 3) { // 8-bit unsigned
                            samples = bb.remaining();
                            if (sbuf.length < samples) sbuf = new short[samples];
                            for (int i = 0; i < samples; i++) sbuf[i] = (short) (((bb.get(i) & 0xff) - 128) << 8);
                        } else {
                            ShortBuffer sb = bb.asShortBuffer();
                            samples = sb.remaining();
                            if (sbuf.length < samples) sbuf = new short[samples];
                            sb.get(sbuf, 0, samples);
                        }
                        int frames = samples / srcCh;
                        int outBytes = frames * outCh * 2;
                        if (bytes.length < outBytes) bytes = new byte[outBytes];
                        int b = 0;
                        for (int f = 0; f < frames; f++) {
                            int base = f * srcCh;
                            if (outCh == 1) {
                                short v = sbuf[base];
                                bytes[b++] = (byte) v; bytes[b++] = (byte) (v >> 8);
                            } else {
                                int l, r;
                                if (srcCh >= 6) { // 5.1 downmix: FL FR FC LFE BL BR
                                    float c = sbuf[base + 2] * 0.7071f;
                                    l = Math.round((sbuf[base] + c + sbuf[base + 4] * 0.7071f) / 2.4142f);
                                    r = Math.round((sbuf[base + 1] + c + sbuf[base + 5] * 0.7071f) / 2.4142f);
                                } else {
                                    l = sbuf[base]; r = sbuf[base + 1];
                                }
                                bytes[b++] = (byte) l; bytes[b++] = (byte) (l >> 8);
                                bytes[b++] = (byte) r; bytes[b++] = (byte) (r >> 8);
                            }
                        }
                        os.write(bytes, 0, b);
                        wroteAny = true;
                        if (durUs > 0) progress.update(Math.min(1f, info.presentationTimeUs / (float) durUs));
                    }
                    dec.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                } else if (inDone && ++idleLoops > 500) {
                    break; // decoder stalled after EOS (~5 s); keep what we have
                }
            }
            os.close();
            os = null;
            if (!wroteAny || pcmFile.length() == 0) throw new UserException("Couldn't decode any audio from this video.");
            Result r = new Result();
            r.sampleRate = rate;
            r.channels = outCh;
            return r;
        } finally {
            if (os != null) try { os.close(); } catch (IOException ignored) { }
            if (dec != null) {
                try { dec.stop(); } catch (Throwable ignored) { }
                try { dec.release(); } catch (Throwable ignored) { }
            }
        }
    }

    /** An error with a message that can be shown to the user as-is. */
    public static class UserException extends IOException {
        public UserException(String m) { super(m); }
    }
}
