package dev.vcam;

import android.os.Bundle;
import android.view.Surface;
import dev.vcam.ICameraCallback;

/** Camera device control. Runs in VCam's process, or as shell through Shizuku for the hidden lenses. */
interface ICameraCore {
    /** Shizuku calls this when it stops the user service. */
    void destroy() = 16777114;

    /** Characteristics VCam needs for one camera id, or null if this process can't see it. */
    Bundle info(String id) = 1;

    /** Opens the camera (reusing it if already open) and builds a session; blocks. Returns an error or null. */
    String open(String id, in Surface[] outputs, in Bundle params, ICameraCallback callback) = 2;

    /** Repeating request to the given output indices. Returns an error or null. */
    String repeat(in Bundle params, in int[] targets) = 3;

    /** One capture to the given output indices. Returns an error or null. */
    String capture(in Bundle params, in int[] targets) = 4;

    /** Stops the session so its surfaces can be released; keeps the camera open. */
    void closeSession() = 5;

    void close() = 6;
}
