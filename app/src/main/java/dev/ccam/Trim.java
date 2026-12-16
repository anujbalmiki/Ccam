package dev.ccam;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Cuts a time range out of an MP4 without re-encoding: video starts at the key frame at or before the
 * range start (a decoder can't begin anywhere else), audio is cut at that same instant so both stay in step.
 */
final class Trim {
    private static final int BUF = 16 << 20; // one 4K HEVC key frame fits easily

    /** Writes in's samples from the key frame at or before from (us) up to to (us) into out; in is untouched. */
    static void cut(FileDescriptor in, FileDescriptor out, long from, long to) throws IOException {
        MediaExtractor e = new MediaExtractor();
        try {
            e.setDataSource(in);
            int[] tracks = Mp4Join.tracks(e);
            if (tracks[0] < 0) throw new IOException("No video track");
            e.selectTrack(tracks[0]);
            long start = keyStart(syncTimes(e), from);
            e.unselectTrack(tracks[0]);
            MediaMuxer mux = new MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int[] dst = {-1, -1};
                for (int k = 0; k < 2; k++) if (tracks[k] >= 0) dst[k] = mux.addTrack(e.getTrackFormat(tracks[k]));
                mux.setOrientationHint(rotation(in));
                mux.start();
                ByteBuffer buf = ByteBuffer.allocateDirect(BUF);
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                for (int k = 0; k < 2; k++) {
                    if (tracks[k] < 0) continue;
                    e.selectTrack(tracks[k]);
                    e.seekTo(start, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    // shortcut: stops at the first sample past to in decode order, so a B-frame stream may lose its
                    // last frame or two; camera clips here have none. Collect until the next key frame if that changes.
                    for (int n; (n = e.readSampleData(buf, 0)) >= 0 && e.getSampleTime() < to; e.advance()) {
                        long ts = e.getSampleTime();
                        if (!keep(ts, start, to)) continue;
                        int key = (e.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        bi.set(0, n, ts - start, key);
                        mux.writeSampleData(dst[k], buf, bi);
                    }
                    e.unselectTrack(tracks[k]);
                }
                mux.stop();
            } finally {
                mux.release();
            }
        } finally {
            e.release();
        }
    }

    /** Presentation times of the key frames of the selected track, in file order. */
    private static long[] syncTimes(MediaExtractor e) {
        long[] t = new long[64];
        int n = 0;
        e.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        for (; e.getSampleTime() >= 0; e.advance()) {
            if ((e.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) == 0) continue;
            if (n == t.length) t = Arrays.copyOf(t, n * 2);
            t[n++] = e.getSampleTime();
        }
        return Arrays.copyOf(t, n);
    }

    private static int rotation(FileDescriptor in) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(in);
            String deg = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            return deg == null ? 0 : Integer.parseInt(deg);
        } catch (RuntimeException ex) {
            return 0;
        } finally {
            try {
                r.release();
            } catch (IOException ignored) {
            }
        }
    }

    /** The latest key frame at or before from; the first key frame when from comes before all of them. */
    static long keyStart(long[] sync, long from) {
        if (sync.length == 0) return 0;
        long best = sync[0];
        for (long s : sync) if (s <= from && s > best) best = s;
        return best;
    }

    /** A sample at ts goes into a cut that starts at start and ends before to. */
    static boolean keep(long ts, long start, long to) {
        return ts >= start && ts < to;
    }
}
