package dev.ccam;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Wind filter: MediaRecorder has no audio hook, so after a clip stops its audio is decoded, run
 * through a high-pass (wind rumble and handling noise sit below about 120 Hz, voices above) and
 * re-encoded as AAC; the video samples are copied untouched.
 */
final class WindFilter {
    static final double CUTOFF_HZ = 120;
    private static final long TIMEOUT_US = 10_000;

    /** Second-order Butterworth high-pass (RBJ cookbook) over interleaved 16-bit PCM, state per channel. */
    static final class HighPass {
        private final double b0, b1, b2, a1, a2;
        private final double[] x1, x2, y1, y2;

        HighPass(int rate, int channels, double cutoff) {
            double w = 2 * Math.PI * cutoff / rate, cos = Math.cos(w), alpha = Math.sin(w) / (2 * Math.sqrt(0.5));
            double a0 = 1 + alpha;
            b0 = (1 + cos) / 2 / a0;
            b1 = -(1 + cos) / a0;
            b2 = b0;
            a1 = -2 * cos / a0;
            a2 = (1 - alpha) / a0;
            x1 = new double[channels];
            x2 = new double[channels];
            y1 = new double[channels];
            y2 = new double[channels];
        }

        void apply(short[] s, int n) {
            int ch = x1.length;
            for (int i = 0; i < n; i++) {
                int c = i % ch;
                double x = s[i], y = b0 * x + b1 * x1[c] + b2 * x2[c] - a1 * y1[c] - a2 * y2[c];
                x2[c] = x1[c];
                x1[c] = x;
                y2[c] = y1[c];
                y1[c] = y;
                s[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(y)));
            }
        }
    }

    /** Writes in with filtered audio to out. False, with nothing written, if in has no audio track. */
    static boolean apply(FileDescriptor in, FileDescriptor out, float[] latLon) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null, enc = null;
        try {
            ex.setDataSource(in);
            int video = -1, audio = -1;
            for (int t = 0; t < ex.getTrackCount(); t++) {
                String mime = ex.getTrackFormat(t).getString(MediaFormat.KEY_MIME);
                if (mime.startsWith("video/")) video = t;
                else if (mime.startsWith("audio/")) audio = t;
            }
            if (audio < 0 || video < 0) return false;
            MediaFormat af = ex.getTrackFormat(audio), vf = ex.getTrackFormat(video);
            int rate = af.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = af.getInteger(MediaFormat.KEY_CHANNEL_COUNT);

            // Audio first, kept in memory (256 kbit/s is about 2 MB a minute), so the muxer gets its final format up front.
            dec = MediaCodec.createDecoderByType(af.getString(MediaFormat.KEY_MIME));
            dec.configure(af, null, null, 0);
            dec.start();
            MediaFormat ef = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch);
            ef.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, af.containsKey(MediaFormat.KEY_BIT_RATE) ? af.getInteger(MediaFormat.KEY_BIT_RATE) : 256_000);
            ef.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024);
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
            HighPass hp = new HighPass(rate, ch, CUTOFF_HZ);
            List<ByteBuffer> samples = new ArrayList<>();
            List<MediaCodec.BufferInfo> infos = new ArrayList<>();
            MediaFormat outFormat = null;
            ex.selectTrack(audio);
            boolean inDone = false, decDone = false, encDone = false;
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            short[] pcm = new short[0];
            int pending = 0, pendingAt = 0; // filtered PCM waiting for encoder input space
            long pendingUs = 0;
            while (!encDone) {
                if (!inDone) {
                    int i = dec.dequeueInputBuffer(TIMEOUT_US);
                    if (i >= 0) {
                        int n = ex.readSampleData(dec.getInputBuffer(i), 0);
                        if (n < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(i, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                if (pending == 0 && !decDone) {
                    int o = dec.dequeueOutputBuffer(bi, TIMEOUT_US);
                    if (o >= 0) {
                        ByteBuffer b = dec.getOutputBuffer(o);
                        b.position(bi.offset).limit(bi.offset + bi.size);
                        int n = bi.size / 2;
                        if (pcm.length < n) pcm = new short[n];
                        b.order(ByteOrder.nativeOrder()).asShortBuffer().get(pcm, 0, n);
                        hp.apply(pcm, n);
                        pending = n;
                        pendingAt = 0;
                        pendingUs = bi.presentationTimeUs;
                        decDone = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        dec.releaseOutputBuffer(o, false);
                        if (decDone && n == 0) pending = -1; // only the end flag left to pass on
                    }
                }
                if (pending != 0) {
                    int i = enc.dequeueInputBuffer(TIMEOUT_US);
                    if (i >= 0) {
                        if (pending < 0) {
                            enc.queueInputBuffer(i, 0, 0, pendingUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            pending = 0;
                        } else {
                            ByteBuffer b = enc.getInputBuffer(i);
                            b.clear();
                            int n = Math.min(pending, b.remaining() / 2 / ch * ch);
                            b.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, pendingAt, n);
                            long us = pendingUs + (long) pendingAt / ch * 1_000_000L / rate;
                            pendingAt += n;
                            pending -= n;
                            boolean last = pending == 0 && decDone;
                            enc.queueInputBuffer(i, 0, n * 2, us, last ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        }
                    }
                }
                int o = enc.dequeueOutputBuffer(bi, pending != 0 ? 0 : TIMEOUT_US);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outFormat = enc.getOutputFormat();
                } else if (o >= 0) {
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bi.size > 0) {
                        ByteBuffer b = enc.getOutputBuffer(o);
                        b.position(bi.offset).limit(bi.offset + bi.size);
                        ByteBuffer copy = ByteBuffer.allocate(bi.size);
                        copy.put(b).flip();
                        MediaCodec.BufferInfo c = new MediaCodec.BufferInfo();
                        c.set(0, bi.size, bi.presentationTimeUs, bi.flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        samples.add(copy);
                        infos.add(c);
                    }
                    encDone = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    enc.releaseOutputBuffer(o, false);
                }
            }
            if (outFormat == null) throw new IOException("the AAC encoder gave no format");

            MediaMuxer mux = new MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int mv = mux.addTrack(vf), ma = mux.addTrack(outFormat);
                if (vf.containsKey(MediaFormat.KEY_ROTATION)) mux.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION));
                if (latLon != null) mux.setLocation(latLon[0], latLon[1]);
                mux.start();
                ex.unselectTrack(audio);
                ex.selectTrack(video);
                ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                ByteBuffer buf = ByteBuffer.allocate(16 << 20); // one 4K HEVC key frame fits easily (as in Mp4Join)
                MediaCodec.BufferInfo vi = new MediaCodec.BufferInfo();
                int n;
                while ((n = ex.readSampleData(buf, 0)) >= 0) {
                    vi.set(0, n, ex.getSampleTime(), (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                    mux.writeSampleData(mv, buf, vi);
                    ex.advance();
                }
                for (int k = 0; k < samples.size(); k++) mux.writeSampleData(ma, samples.get(k), infos.get(k));
                mux.stop();
            } finally {
                mux.release();
            }
            return true;
        } finally {
            if (dec != null) dec.release();
            if (enc != null) enc.release();
            ex.release();
        }
    }
}
