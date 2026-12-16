package dev.ccam;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Joins the segments of a clip that switched cameras (see Cam.switchCamera) into one MP4 without
 * re-encoding: each segment's video and audio play on where the previous segment ended.
 */
final class Mp4Join {
    private static final int BUF = 16 << 20; // one 4K HEVC key frame fits easily
    private static final String[] KEYS = {MediaFormat.KEY_MIME, MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT,
            MediaFormat.KEY_SAMPLE_RATE, MediaFormat.KEY_CHANNEL_COUNT, MediaFormat.KEY_PROFILE, "csd-0", "csd-1", "csd-2"};

    /**
     * Writes the segments back to back into out at orientation hint deg. False, with nothing
     * written, when their formats differ. shortcut: segments with other encoder headers (csd) or
     * sizes can't share one track, so the caller keeps them as separate clips; re-encode them if
     * that happens often.
     */
    static boolean join(FileDescriptor[] in, FileDescriptor out, int deg) throws IOException {
        MediaExtractor[] ex = new MediaExtractor[in.length];
        try {
            int[][] tracks = new int[in.length][];
            for (int i = 0; i < in.length; i++) {
                ex[i] = new MediaExtractor();
                ex[i].setDataSource(in[i]);
                tracks[i] = tracks(ex[i]);
                for (int k = 0; k < 2; k++) {
                    if (!same(format(ex[0], tracks[0][k]), format(ex[i], tracks[i][k]))) return false;
                }
            }
            MediaMuxer mux = new MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int[] to = {-1, -1};
                for (int k = 0; k < 2; k++) if (tracks[0][k] >= 0) to[k] = mux.addTrack(format(ex[0], tracks[0][k]));
                mux.setOrientationHint(deg);
                mux.start();
                ByteBuffer buf = ByteBuffer.allocateDirect(BUF);
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                long offset = 0;
                for (int i = 0; i < in.length; i++) {
                    MediaExtractor e = ex[i];
                    long first = Long.MAX_VALUE, end = offset; // segment start (earliest track), end on the output timeline
                    for (int t : tracks[i]) {
                        if (t < 0) continue;
                        e.selectTrack(t);
                        if (e.getSampleTime() >= 0) first = Math.min(first, e.getSampleTime());
                        e.unselectTrack(t);
                    }
                    for (int k = 0; k < 2; k++) {
                        int t = tracks[i][k];
                        if (t < 0) continue;
                        e.selectTrack(t);
                        e.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        long prev = -1, last = -1;
                        for (int n; (n = e.readSampleData(buf, 0)) >= 0; e.advance()) {
                            long ts = e.getSampleTime();
                            int key = (e.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                            bi.set(0, n, place(offset, first, ts), key);
                            mux.writeSampleData(to[k], buf, bi);
                            prev = last < 0 ? ts : last;
                            last = ts;
                        }
                        e.unselectTrack(t);
                        if (last >= 0) end = Math.max(end, place(offset, first, trackEnd(prev, last)));
                    }
                    offset = end;
                }
                mux.stop();
            } finally {
                mux.release();
            }
            return true;
        } finally {
            for (MediaExtractor e : ex) if (e != null) e.release();
        }
    }

    /** Output time of a sample at t of a segment whose earliest sample is at first, the segment placed at offset. */
    static long place(long offset, long first, long t) {
        return offset + t - first;
    }

    /** A track ends one sample spacing after its last sample (prev: the sample before it). */
    static long trackEnd(long prev, long last) {
        return last + Math.max(1, last - prev); // at least 1 us: the next segment must start after it
    }

    /** First video and audio track indices, -1 if absent. */
    private static int[] tracks(MediaExtractor e) {
        int[] t = {-1, -1};
        for (int i = 0; i < e.getTrackCount(); i++) {
            String mime = e.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            int k = mime == null ? -1 : mime.startsWith("video/") ? 0 : mime.startsWith("audio/") ? 1 : -1;
            if (k >= 0 && t[k] < 0) t[k] = i;
        }
        return t;
    }

    private static MediaFormat format(MediaExtractor e, int track) {
        return track < 0 ? null : e.getTrackFormat(track);
    }

    private static boolean same(MediaFormat a, MediaFormat b) {
        if (a == null || b == null) return a == b;
        for (String k : KEYS) {
            Object x = value(a, k), y = value(b, k);
            if (!Objects.equals(x, y) && !(x instanceof ByteBuffer && y instanceof ByteBuffer
                    && colourTagsOnly((ByteBuffer) x, (ByteBuffer) y))) return false;
        }
        return true;
    }

    /**
     * Headers that differ only in a few bytes at equal length: on this phone a GL-fed segment differs from a
     * camera-fed one only in the VUI colour_primaries and matrix_coefficients (8-bit fields), and Gl
     * pre-compensates the colours. shortcut: a byte count, not a parsed SPS; parse the VUI if another
     * encoder ever changes a decoding field in so few bytes.
     */
    static boolean colourTagsOnly(ByteBuffer a, ByteBuffer b) {
        if (a.remaining() != b.remaining()) return false;
        int diff = 0;
        for (int i = 0; i < a.remaining(); i++) if (a.get(a.position() + i) != b.get(b.position() + i)) diff++;
        return diff <= 4;
    }

    private static Object value(MediaFormat f, String k) {
        if (!f.containsKey(k)) return null;
        switch (f.getValueTypeForKey(k)) {
            case MediaFormat.TYPE_INTEGER: return f.getInteger(k);
            case MediaFormat.TYPE_STRING: return f.getString(k);
            case MediaFormat.TYPE_BYTE_BUFFER: return f.getByteBuffer(k); // equals compares the bytes
            default: return f.getNumber(k);
        }
    }
}
