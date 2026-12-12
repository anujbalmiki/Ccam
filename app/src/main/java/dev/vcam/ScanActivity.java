package dev.vcam;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Insets;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.widget.TextView;
import android.widget.Toast;

import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.client.result.ParsedResult;
import com.google.zxing.client.result.ResultParser;
import com.google.zxing.client.result.URIParsedResult;
import com.google.zxing.client.result.WifiParsedResult;
import com.google.zxing.common.HybridBinarizer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Live QR / barcode scanning with its own in-process Camera2 session, plus ML Kit document scanning. */
public class ScanActivity extends Activity implements SurfaceHolder.Callback {
    private static final int W = 1280, H = 720, REQ_DOC = 2;

    private final MultiFormatReader reader = new MultiFormatReader();
    private SurfaceView preview;
    private View hint, card, open, connect, copy, share;
    private TextView type, text;
    private HandlerThread thread;
    private Handler bg;
    private CameraDevice device;
    private ImageReader images;
    private boolean resumed, surfaceReady, asked;
    private int retries;
    private volatile boolean hold; // no decoding while a result card is up
    private String copyText;
    private Intent shareIntent;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.scan);
        getWindow().getInsetsController().hide(WindowInsets.Type.statusBars());
        findViewById(R.id.scanRoot).setOnApplyWindowInsetsListener((v, in) -> {
            Insets nav = in.getInsets(WindowInsets.Type.navigationBars());
            Insets cut = in.getInsets(WindowInsets.Type.displayCutout());
            v.setPadding(0, cut.top, 0, nav.bottom);
            return in;
        });
        preview = findViewById(R.id.scanPreview);
        preview.getHolder().setFixedSize(W, H);
        preview.getHolder().addCallback(this);
        hint = findViewById(R.id.scanHint);
        card = findViewById(R.id.scanCard);
        type = findViewById(R.id.scanType);
        text = findViewById(R.id.scanText);
        open = findViewById(R.id.scanOpen);
        connect = findViewById(R.id.scanConnect);
        copy = findViewById(R.id.scanCopy);
        share = findViewById(R.id.scanShare);
        findViewById(R.id.scanClose).setOnClickListener(v -> finish());
        findViewById(R.id.scanDismiss).setOnClickListener(v -> dismiss());
        findViewById(R.id.scanDocument).setOnClickListener(v -> scanDocument());
        copy.setOnClickListener(v -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Scan", copyText));
            toast("Copied");
        });
        share.setOnClickListener(v -> startActivity(Intent.createChooser(shareIntent, null)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        thread = new HandlerThread("scan");
        thread.start();
        bg = new Handler(thread.getLooper());
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED && !asked) {
            asked = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        }
        retries = 0;
        openCamera();
    }

    @Override
    protected void onPause() {
        resumed = false;
        closeCamera();
        thread.quitSafely();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCamera();
        else toast("VCam needs camera access");
    }

    @Override public void surfaceCreated(SurfaceHolder h) { surfaceReady = true; openCamera(); }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {}
    @Override public void surfaceDestroyed(SurfaceHolder h) { surfaceReady = false; closeCamera(); }

    private void openCamera() {
        if (device != null || !resumed || !surfaceReady
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        CameraManager cm = getSystemService(CameraManager.class);
        try {
            String id = null;
            for (String c : cm.getCameraIdList()) {
                Integer facing = cm.getCameraCharacteristics(c).get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) { id = c; break; }
            }
            if (id == null) { toast("No back camera"); return; }
            cm.openCamera(id, getMainExecutor(), new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (!resumed || !surfaceReady) { d.close(); return; }
                    device = d;
                    retries = 0;
                    startSession();
                }
                @Override public void onDisconnected(CameraDevice d) { lost(d); }
                @Override public void onError(CameraDevice d, int error) { lost(d); }
            });
        } catch (CameraAccessException | SecurityException e) {
            retry();
        }
    }

    private void lost(CameraDevice d) {
        d.close();
        if (device == d) closeCamera();
        retry();
    }

    // MainActivity's camera (in the Shizuku process) may still be closing when we open; retry a few times.
    private void retry() {
        if (!resumed) return;
        if (retries++ < 6) preview.postDelayed(this::openCamera, 400);
        else toast("Camera busy");
    }

    private void startSession() {
        // shortcut: assumes the back camera offers a 1280x720 YUV stream (nearly all do), pick from the stream map if one does not.
        images = ImageReader.newInstance(W, H, ImageFormat.YUV_420_888, 2);
        images.setOnImageAvailableListener(this::decode, bg);
        Surface ps = preview.getHolder().getSurface(), ys = images.getSurface();
        CameraDevice d = device;
        try {
            d.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    List.of(new OutputConfiguration(ps), new OutputConfiguration(ys)), getMainExecutor(),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            if (device != d) return;
                            try {
                                CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                b.addTarget(ps);
                                b.addTarget(ys);
                                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                s.setRepeatingRequest(b.build(), null, null);
                            } catch (CameraAccessException | IllegalStateException e) {
                                toast("Camera error");
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) { toast("Camera error"); }
                    }));
        } catch (CameraAccessException | IllegalStateException e) {
            toast("Camera error");
        }
    }

    private void closeCamera() {
        if (device != null) { device.close(); device = null; }
        if (images != null) {
            ImageReader r = images;
            images = null;
            bg.post(r::close); // on the decode thread so a frame in use is never closed under it
        }
    }

    /** Runs on the scan thread. */
    private void decode(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        if (hold) { img.close(); return; }
        int w = img.getWidth(), h = img.getHeight();
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int stride = plane.getRowStride();
        // Rotate the luma plane 90 degrees so a barcode held level in portrait is level for the 1D readers.
        // Which way does not matter: ZXing reads codes upside down too.
        byte[] row = new byte[w], out = new byte[w * h];
        for (int y = 0; y < h; y++) {
            buf.position(y * stride);
            buf.get(row, 0, w);
            int col = h - 1 - y;
            for (int x = 0; x < w; x++) out[x * h + col] = row[x];
        }
        img.close();
        try {
            Result res = reader.decodeWithState(new BinaryBitmap(new HybridBinarizer(
                    new PlanarYUVLuminanceSource(out, h, w, 0, 0, h, w, false))));
            hold = true;
            runOnUiThread(() -> show(res));
        } catch (NotFoundException ignored) {
            // no code in this frame
        } finally {
            reader.reset();
        }
    }

    private void show(Result res) {
        ParsedResult p = ResultParser.parseResult(res);
        boolean url = p instanceof URIParsedResult, wifi = p instanceof WifiParsedResult;
        copyText = wifi ? ((WifiParsedResult) p).getPassword() : res.getText();
        shareIntent = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, res.getText());
        String kind = url ? "Link" : wifi ? "Wi-Fi" : p.getType().name().charAt(0) + p.getType().name().substring(1).toLowerCase(Locale.ROOT);
        type.setText(kind + " (" + res.getBarcodeFormat() + ")");
        text.setText(wifi ? ((WifiParsedResult) p).getSsid() : p.getDisplayResult());
        open.setOnClickListener(v -> openUrl(((URIParsedResult) p).getURI()));
        connect.setOnClickListener(v -> connectWifi((WifiParsedResult) p));
        open.setVisibility(url ? View.VISIBLE : View.GONE);
        connect.setVisibility(wifi ? View.VISIBLE : View.GONE);
        copy.setVisibility(copyText == null || copyText.isEmpty() ? View.GONE : View.VISIBLE);
        share.setVisibility(View.VISIBLE);
        showCard();
        preview.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
    }

    private void showCard() {
        hint.setVisibility(View.GONE);
        card.setVisibility(View.VISIBLE);
    }

    private void dismiss() {
        card.setVisibility(View.GONE);
        hint.setVisibility(View.VISIBLE);
        hold = false;
    }

    private void openUrl(String uri) {
        // BROWSABLE: a scanned link may only reach apps that accept links from the web.
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException e) {
            toast("No app can open this link");
        }
    }

    private void connectWifi(WifiParsedResult w) {
        String enc = w.getNetworkEncryption() == null ? "" : w.getNetworkEncryption().toUpperCase(Locale.ROOT);
        String pw = w.getPassword();
        try {
            // WEP and enterprise (EAP) networks cannot be suggested this way; they go to the Wi-Fi panel below.
            if (enc.equals("WEP") || w.getEapMethod() != null) throw new IllegalArgumentException(enc);
            WifiNetworkSuggestion.Builder b = new WifiNetworkSuggestion.Builder()
                    .setSsid(w.getSsid()).setIsHiddenSsid(w.isHidden());
            if (pw != null && !pw.isEmpty()) {
                if (enc.equals("SAE")) b.setWpa3Passphrase(pw); else b.setWpa2Passphrase(pw);
            }
            ArrayList<WifiNetworkSuggestion> list = new ArrayList<>(List.of(b.build()));
            // System "add network" dialog: the user confirms, no Wi-Fi permissions needed.
            startActivity(new Intent(Settings.ACTION_WIFI_ADD_NETWORKS)
                    .putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, list));
        } catch (IllegalArgumentException | ActivityNotFoundException e) {
            if (pw != null && !pw.isEmpty()) {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Wi-Fi password", pw));
                toast("Password copied. Pick " + w.getSsid() + " in Wi-Fi settings.");
            }
            startActivity(new Intent(Settings.Panel.ACTION_WIFI));
        }
    }

    private void scanDocument() {
        GmsDocumentScannerOptions o = new GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(false)
                .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG, GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
                .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                .build();
        GmsDocumentScanning.getClient(o).getStartScanIntent(this)
                .addOnSuccessListener(sender -> {
                    try {
                        startIntentSenderForResult(sender, REQ_DOC, null, 0, 0, 0);
                    } catch (IntentSender.SendIntentException e) {
                        toast("Document scanner unavailable");
                    }
                })
                .addOnFailureListener(e -> toast("Document scanner unavailable: " + e.getMessage()));
    }

    @Override
    protected void onActivityResult(int req, int code, Intent data) {
        super.onActivityResult(req, code, data);
        if (req != REQ_DOC || code != RESULT_OK) return;
        GmsDocumentScanningResult r = GmsDocumentScanningResult.fromActivityResultIntent(data);
        if (r == null) return;
        new Thread(() -> saveDocument(r)).start();
    }

    /** Pages go to Pictures/VCam as JPEGs, the PDF to Documents/VCam. */
    private void saveDocument(GmsDocumentScanningResult r) {
        String name = "Scan_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        List<GmsDocumentScanningResult.Page> pages = r.getPages() == null ? List.of() : r.getPages();
        try {
            for (int i = 0; i < pages.size(); i++) {
                store(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), name + "_" + (i + 1) + ".jpg",
                        "image/jpeg", Environment.DIRECTORY_PICTURES + "/VCam", pages.get(i).getImageUri());
            }
            Uri pdf = r.getPdf() == null ? null : store(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    name + ".pdf", "application/pdf", Environment.DIRECTORY_DOCUMENTS + "/VCam", r.getPdf().getUri());
            runOnUiThread(() -> {
                hold = true;
                copyText = null;
                shareIntent = pdf == null ? null : new Intent(Intent.ACTION_SEND).setType("application/pdf")
                        .putExtra(Intent.EXTRA_STREAM, pdf).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                type.setText("Document");
                text.setText("Saved " + pages.size() + (pages.size() == 1 ? " page" : " pages")
                        + " to Pictures/VCam" + (pdf == null ? "" : " and PDF to Documents/VCam"));
                open.setVisibility(View.GONE);
                connect.setVisibility(View.GONE);
                copy.setVisibility(View.GONE);
                share.setVisibility(pdf == null ? View.GONE : View.VISIBLE);
                showCard();
            });
        } catch (IOException | RuntimeException e) {
            runOnUiThread(() -> toast("Could not save scan: " + e.getMessage()));
        }
    }

    private Uri store(Uri collection, String name, String mime, String dir, Uri src) throws IOException {
        ContentResolver cr = getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, dir);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri dst = cr.insert(collection, v);
        if (dst == null) throw new IOException("MediaStore refused " + name);
        try (InputStream in = cr.openInputStream(src); OutputStream out = cr.openOutputStream(dst)) {
            if (in == null || out == null) throw new IOException("Cannot open " + name);
            in.transferTo(out);
        } catch (IOException | RuntimeException e) {
            cr.delete(dst, null, null);
            throw e;
        }
        v.clear();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(dst, v, null, null);
        return dst;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
