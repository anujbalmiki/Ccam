package dev.ccam;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import dev.ccam.ICameraCallback;

/**
 * Camera device control for up to two cameras at once ("slots"). Runs in Ccam's own process; the
 * allowlisted package name gives it the hidden lenses. (AIDL is kept as the in-process interface.)
 */
interface ICameraCore {
    /** Releases the core's camera thread. */
    void destroy() = 16777114;

    /** Characteristics Ccam needs for one camera id, or null if this process can't see it. */
    Bundle info(String id) = 1;

    /**
     * Makes exactly these cameras open, ids[i] in slot i. Keeps cameras that are already open when
     * no new one is needed; otherwise closes all and opens all before any session. Blocks.
     */
    String openDevices(in String[] ids, ICameraCallback callback) = 2;

    /** (Re)builds the session of one slot; blocks. Returns an error or null. */
    String configure(int slot, in Surface[] outputs, in Bundle params) = 3;

    /** Repeating request of one slot to the given output indices. Returns an error or null. */
    String repeat(int slot, in Bundle params, in int[] targets) = 4;

    /** One capture of one slot to the given output indices. Returns an error or null. */
    String capture(int slot, in Bundle params, in int[] targets) = 5;

    /**
     * capture() plus the slot's RAW stream (configured with params "raw"), written as a DNG into dng
     * here (the capture result never leaves this process); ICameraCallback.onRaw reports the outcome.
     */
    String captureRaw(int slot, in Bundle params, in int[] targets, in ParcelFileDescriptor dng) = 7;

    /** Closes every session and camera. */
    void close() = 6;
}
