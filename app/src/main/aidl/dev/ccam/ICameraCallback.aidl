package dev.ccam;

import android.os.Bundle;

oneway interface ICameraCallback {
    void onError(String message);

    /** A captureRaw DNG is written (error null) or failed. */
    void onRaw(String error);

    /** About 15 times a second while a slot's request asks to be watched: focus, lens in use and faces. */
    void onResult(int slot, in Bundle result);
}
