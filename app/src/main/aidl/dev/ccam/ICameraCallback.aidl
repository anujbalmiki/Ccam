package dev.ccam;

oneway interface ICameraCallback {
    void onError(String message);

    /** A captureRaw DNG is written (error null) or failed. */
    void onRaw(String error);
}
