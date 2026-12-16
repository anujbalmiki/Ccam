package dev.ccam;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraExtensionCharacteristics;
import android.hardware.camera2.CameraExtensionSession;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.ExtensionSessionConfiguration;
import android.hardware.camera2.params.OutputConfiguration;
import android.location.Location;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * NIGHT mode: Camera2's night extension on the main camera, opened in Ccam's own process (the
 * only way Android offers extensions to third-party apps). While it runs, Cam keeps its core's
 * camera closed. Everything runs on Cam's camera thread; nothing here blocks.
 * shortcut: no zoom, tap-to-focus or flash in night mode; add them from
 * getAvailableCaptureRequestKeys if users want them.
 */
final class NightCapture {
    private static final int EXT = CameraExtensionCharacteristics.EXTENSION_NIGHT;

    final Size previewSize;
    private final CameraManager cm;
    private final String id;
    private final Cam cam;
    private final Size jpegSize;
    private final boolean orientationKey;

    private Handler h;
    private int gen; // bumps on close, so late callbacks from an old open are dropped
    private CameraDevice device;
    private CameraExtensionSession session;
    private ImageReader reader;
    volatile boolean busy; // a night shot is processing; read by the idle pause
    private int exifDeg;

    /** Null if this camera has no night extension. */
    static NightCapture create(Context ctx, String id, Cam cam) {
        try {
            CameraManager cm = ctx.getSystemService(CameraManager.class);
            CameraExtensionCharacteristics ec = cm.getCameraExtensionCharacteristics(id);
            if (!ec.getSupportedExtensions().contains(EXT)) return null;
            Size p = pick(ec.getExtensionSupportedSizes(EXT, SurfaceTexture.class), 1920);
            Size j = pick(ec.getExtensionSupportedSizes(EXT, ImageFormat.JPEG), Integer.MAX_VALUE);
            if (p == null || j == null) return null;
            boolean orient = ec.getAvailableCaptureRequestKeys(EXT).contains(CaptureRequest.JPEG_ORIENTATION);
            return new NightCapture(cm, id, cam, p, j, orient);
        } catch (Exception e) {
            return null;
        }
    }

    private NightCapture(CameraManager cm, String id, Cam cam, Size preview, Size jpeg, boolean orientationKey) {
        this.cm = cm;
        this.id = id;
        this.cam = cam;
        this.previewSize = preview;
        this.jpegSize = jpeg;
        this.orientationKey = orientationKey;
    }

    /** Largest 4:3 size up to maxW wide, else the first one. */
    private static Size pick(List<Size> sizes, int maxW) {
        if (sizes == null || sizes.isEmpty()) return null;
        Size best = null;
        for (Size s : sizes) {
            int w = s.getWidth(), ht = s.getHeight();
            if (w > maxW || Math.abs((double) w / ht - 4 / 3.0) > 0.01) continue;
            if (best == null || w * ht > best.getWidth() * best.getHeight()) best = s;
        }
        return best != null ? best : sizes.get(0);
    }

    @SuppressWarnings("MissingPermission") // Ccam holds CAMERA before Cam starts
    void start(Surface preview, Handler handler) {
        close();
        h = handler;
        int g = gen;
        try {
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    if (g != gen) {
                        d.close();
                        return;
                    }
                    device = d;
                    configure(d, preview, g);
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    if (g == gen) fail("Camera was taken by another app");
                }

                @Override
                public void onError(CameraDevice d, int code) {
                    d.close();
                    if (g == gen) fail("Camera error " + code);
                }
            }, h);
        } catch (Exception e) {
            fail("Night mode can't open the camera: " + e.getMessage());
        }
    }

    private void configure(CameraDevice d, Surface preview, int g) {
        try {
            reader = ImageReader.newInstance(jpegSize.getWidth(), jpegSize.getHeight(), ImageFormat.JPEG, 1);
            reader.setOnImageAvailableListener(this::onImage, h);
            List<OutputConfiguration> outs = List.of(new OutputConfiguration(preview), new OutputConfiguration(reader.getSurface()));
            d.createExtensionSession(new ExtensionSessionConfiguration(EXT, outs, h::post, new CameraExtensionSession.StateCallback() {
                @Override
                public void onConfigured(CameraExtensionSession s) {
                    if (g != gen) {
                        try {
                            s.close();
                        } catch (Exception ignored) {
                        }
                        return;
                    }
                    session = s;
                    try {
                        CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                        b.addTarget(preview);
                        s.setRepeatingRequest(b.build(), h::post, new CameraExtensionSession.ExtensionCaptureCallback() {
                        });
                    } catch (Exception e) {
                        fail("Night preview failed: " + e.getMessage());
                    }
                }

                @Override
                public void onConfigureFailed(CameraExtensionSession s) {
                    if (g == gen) fail("Night mode isn't available right now");
                }
            }));
        } catch (Exception e) {
            fail("Night mode failed: " + e.getMessage());
        }
    }

    /** deg: JPEG rotation, as Cam computes it for normal photos. */
    void capture(int deg) {
        if (session == null || busy) return;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(reader.getSurface());
            if (orientationKey) b.set(CaptureRequest.JPEG_ORIENTATION, deg);
            exifDeg = orientationKey ? -1 : deg;
            busy = true;
            cam.hint("Hold still");
            session.capture(b.build(), h::post, new CameraExtensionSession.ExtensionCaptureCallback() {
                @Override
                public void onCaptureProcessProgressed(CameraExtensionSession s, CaptureRequest r, int progress) {
                    if (busy) cam.hint("Hold still  " + progress + "%");
                }

                @Override
                public void onCaptureFailed(CameraExtensionSession s, CaptureRequest r) {
                    busy = false;
                    cam.hint(null);
                    cam.msg("Night photo failed");
                }
            });
        } catch (Exception e) {
            busy = false;
            cam.hint(null);
            cam.msg("Night photo failed: " + e.getMessage());
        }
    }

    private void onImage(ImageReader r) {
        busy = false;
        cam.hint(null);
        try (Image img = r.acquireNextImage()) {
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);
            cam.saveJpeg(bytes, exifDeg);
        } catch (Exception e) {
            cam.msg("Night photo not saved: " + e.getMessage());
        }
    }

    private void fail(String text) {
        close();
        cam.msg(text);
    }

    void close() {
        gen++;
        if (busy) cam.hint(null);
        busy = false;
        if (session != null) {
            try {
                session.close();
            } catch (Exception ignored) {
            }
            session = null;
        }
        if (device != null) {
            device.close();
            device = null;
        }
        if (reader != null) {
            reader.close();
            reader = null;
        }
    }

    /** For extensions that ignore JPEG_ORIENTATION: rotate through EXIF instead. */
    /** Writes EXIF rotation (deg -1: leave it) and GPS position (loc null: none) into a saved JPEG. */
    static void setExif(ContentResolver cr, Uri uri, int deg, Location loc) throws Exception {
        int o = switch (deg) {
            case 90 -> ExifInterface.ORIENTATION_ROTATE_90;
            case 180 -> ExifInterface.ORIENTATION_ROTATE_180;
            case 270 -> ExifInterface.ORIENTATION_ROTATE_270;
            default -> ExifInterface.ORIENTATION_NORMAL;
        };
        try (ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "rw")) {
            ExifInterface exif = new ExifInterface(pfd.getFileDescriptor());
            if (deg >= 0) exif.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(o));
            if (loc != null) { // the framework ExifInterface has no setter for these: degrees/minutes/seconds rationals
                exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, dms(loc.getLatitude()));
                exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, loc.getLatitude() < 0 ? "S" : "N");
                exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, dms(loc.getLongitude()));
                exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, loc.getLongitude() < 0 ? "W" : "E");
            }
            exif.saveAttributes();
        }
    }

    /** EXIF GPS coordinate: |deg| as "d/1,m/1,s*1000/1000" (the sign goes in the REF tag). */
    static String dms(double deg) {
        long ms = Math.round(Math.abs(deg) * 3_600_000); // milliseconds of arc
        return ms / 3_600_000 + "/1," + ms / 60_000 % 60 + "/1," + ms % 60_000 + "/1000";
    }
}
