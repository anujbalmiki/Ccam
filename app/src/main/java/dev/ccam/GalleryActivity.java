package dev.ccam;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.RecoverableSecurityException;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ImageDecoder;
import android.graphics.Insets;
import android.graphics.Paint;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.AttributeSet;
import android.util.LruCache;
import android.util.Size;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Ccam's own photos and videos: a grid, a full-screen viewer with share, delete and open in, and a lossless video trim. */
public class GalleryActivity extends Activity {
    private static final int ACCENT = 0xFFA8C7FA, REQ_DELETE = 1;

    private static final class Item {
        final long id, ms;
        final boolean video;
        final Uri uri;

        Item(long id, boolean video, long ms) {
            this.id = id;
            this.video = video;
            this.ms = ms;
            uri = ContentUris.withAppendedId(video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
        }
    }

    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<Long, Bitmap> thumbs = new LruCache<>(32 << 20) {
        @Override
        protected int sizeOf(Long id, Bitmap b) {
            return b.getAllocationByteCount();
        }
    };
    private final List<Item> items = new ArrayList<>();
    private final OnBackInvokedCallback back = this::closeViewer;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            seek.setProgress(video.getCurrentPosition());
            play.setText(video.isPlaying() ? "Pause" : "Play");
            main.postDelayed(this, 200);
        }
    };
    private BaseAdapter adapter;
    private View viewer, videoBar, empty, save;
    private ImageView photo;
    private VideoView video;
    private SeekBar seek;
    private TextView play, range;
    private TrimBar trim;
    private MediaPlayer player; // VideoView's, for exact preview seeks; released under us when the surface goes
    private Item shown, deleting;
    private boolean saving;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.gallery);
        getWindow().getInsetsController().hide(WindowInsets.Type.statusBars());
        findViewById(R.id.galleryRoot).setOnApplyWindowInsetsListener((v, in) -> {
            Insets nav = in.getInsets(WindowInsets.Type.navigationBars());
            Insets cut = in.getInsets(WindowInsets.Type.displayCutout());
            v.setPadding(0, cut.top, 0, nav.bottom);
            return in;
        });
        findViewById(R.id.galleryClose).setOnClickListener(v -> finish());
        empty = findViewById(R.id.galleryEmpty);
        GridView grid = findViewById(R.id.galleryGrid);
        adapter = new Tiles();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> show(items.get(pos)));

        viewer = findViewById(R.id.viewer);
        photo = findViewById(R.id.viewerPhoto);
        video = findViewById(R.id.viewerVideo);
        videoBar = findViewById(R.id.viewerVideoBar);
        seek = findViewById(R.id.viewerSeek);
        play = findViewById(R.id.viewerPlay);
        range = findViewById(R.id.viewerRange);
        trim = findViewById(R.id.viewerTrim);
        save = findViewById(R.id.viewerSave);
        findViewById(R.id.viewerClose).setOnClickListener(v -> closeViewer());
        findViewById(R.id.viewerShare).setOnClickListener(v -> share());
        findViewById(R.id.viewerOpen).setOnClickListener(v -> openIn());
        findViewById(R.id.viewerDelete).setOnClickListener(v -> askDelete());
        save.setOnClickListener(v -> saveCopy());
        play.setOnClickListener(v -> {
            if (video.isPlaying()) video.pause();
            else video.start();
        });
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int ms, boolean fromUser) {
                if (fromUser) video.seekTo(ms);
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        video.setOnPreparedListener(mp -> {
            player = mp;
            seek.setMax(video.getDuration());
            showRange();
            video.seekTo(1); // shows the first frame instead of black
        });
        video.setOnCompletionListener(mp -> video.seekTo(0));
        video.setOnErrorListener((mp, what, extra) -> {
            player = null;
            toast("Can't play this video");
            return true;
        });
        trim.listener = at -> {
            video.pause();
            int ms = (int) (at * video.getDuration());
            try {
                player.seekTo(ms, MediaPlayer.SEEK_CLOSEST);
            } catch (RuntimeException e) { // not prepared yet, or released: the nearest key frame will do
                video.seekTo(ms);
            }
            showRange();
        };
        // Photos: pinch or double-tap to zoom, drag to pan. Unzoomed, swipe sideways for the neighbouring capture.
        android.view.ScaleGestureDetector pinch = new android.view.ScaleGestureDetector(this,
                new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(android.view.ScaleGestureDetector d) {
                        zoomPhoto(zoom * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                        return true;
                    }
                });
        GestureDetector swipe = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (shown == null || shown.video) return false;
                zoomPhoto(zoom > 1.01f ? 1f : 2.5f, e.getX(), e.getY());
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (zoom <= 1.01f) return false;
                panPhoto(photo.getTranslationX() - dx, photo.getTranslationY() - dy);
                return true;
            }

            @Override
            public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                int i = items.indexOf(shown) + (vx < 0 ? 1 : -1);
                if (zoom > 1.01f || Math.abs(vx) < 800 || Math.abs(vx) < 2 * Math.abs(vy) || i < 0 || i >= items.size()) return false;
                show(items.get(i));
                return true;
            }
        });
        viewer.setOnTouchListener((v, e) -> {
            if (shown != null && !shown.video) pinch.onTouchEvent(e);
            if (!pinch.isInProgress()) swipe.onTouchEvent(e);
            return true;
        });
        load();
    }

    @Override
    protected void onPause() {
        video.pause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        io.shutdownNow();
        super.onDestroy();
    }

    // ---- grid ------------------------------------------------------------------------

    /** Ccam's own photos and videos, newest first; no read permission needed for files the app owns. */
    private void load() {
        io.execute(() -> {
            List<Item> found = new ArrayList<>();
            Uri files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            String[] cols = {MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.Files.FileColumns.DURATION};
            Bundle q = new Bundle();
            q.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (1,3) AND "
                    + MediaStore.Files.FileColumns.OWNER_PACKAGE_NAME + "=?");
            q.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{getPackageName()});
            q.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, MediaStore.Files.FileColumns.DATE_ADDED + " DESC, "
                    + MediaStore.Files.FileColumns._ID + " DESC");
            try (Cursor c = getContentResolver().query(files, cols, q, null)) {
                while (c != null && c.moveToNext()) {
                    found.add(new Item(c.getLong(0), c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO, c.getLong(2)));
                }
            } catch (Exception e) {
                main.post(() -> toast("Can't list captures"));
            }
            main.post(() -> {
                items.clear();
                items.addAll(found);
                adapter.notifyDataSetChanged();
                empty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
                if (shown == null) return;
                Item s = find(shown.id);
                if (s == null) closeViewer();
                else shown = s;
            });
        });
    }

    private Item find(long id) {
        for (Item it : items) if (it.id == id) return it;
        return null;
    }

    private final class Tiles extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int pos) {
            return items.get(pos);
        }

        @Override
        public long getItemId(int pos) {
            return items.get(pos).id;
        }

        @Override
        public View getView(int pos, View v, ViewGroup parent) {
            FrameLayout tile = (FrameLayout) v;
            float d = getResources().getDisplayMetrics().density;
            if (tile == null) {
                tile = new FrameLayout(GalleryActivity.this);
                tile.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, parent.getWidth() / 3));
                tile.setBackgroundColor(0xFF1F1F1F);
                ImageView iv = new ImageView(GalleryActivity.this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                tile.addView(iv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                TextView badge = new TextView(GalleryActivity.this);
                badge.setTextColor(0xFFFFFFFF);
                badge.setTextSize(11);
                badge.setBackgroundColor(0x99000000);
                badge.setPadding((int) (5 * d), (int) (1 * d), (int) (5 * d), (int) (1 * d));
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
                lp.setMargins(0, 0, (int) (4 * d), (int) (4 * d));
                tile.addView(badge, lp);
            }
            Item it = items.get(pos);
            ImageView iv = (ImageView) tile.getChildAt(0);
            TextView badge = (TextView) tile.getChildAt(1);
            badge.setVisibility(it.video ? View.VISIBLE : View.GONE);
            badge.setText(time(it.ms));
            tile.setContentDescription(it.video ? "Video, " + time(it.ms) : "Photo");
            iv.setTag(it);
            Bitmap b = thumbs.get(it.id);
            iv.setImageBitmap(b);
            if (b == null) io.execute(() -> {
                if (iv.getTag() != it) return; // scrolled away before its turn
                try {
                    Bitmap t = getContentResolver().loadThumbnail(it.uri, new Size(384, 384), null);
                    thumbs.put(it.id, t);
                    main.post(() -> {
                        if (iv.getTag() == it) iv.setImageBitmap(t);
                    });
                } catch (Exception ignored) {
                    // A dark tile is fine.
                }
            });
            return tile;
        }
    }

    // ---- viewer ----------------------------------------------------------------------

    private float zoom = 1;

    /** Scales the photo to z (1 to 6), keeping the point under (fx, fy) in place. */
    private void zoomPhoto(float z, float fx, float fy) {
        z = Math.max(1f, Math.min(6f, z));
        float cx = photo.getWidth() / 2f, cy = photo.getHeight() / 2f, k = z / zoom;
        float tx = fx - cx - (fx - cx - photo.getTranslationX()) * k;
        float ty = fy - cy - (fy - cy - photo.getTranslationY()) * k;
        zoom = z;
        photo.setScaleX(z);
        photo.setScaleY(z);
        panPhoto(tx, ty);
    }

    private void panPhoto(float tx, float ty) {
        float mx = (zoom - 1) * photo.getWidth() / 2f, my = (zoom - 1) * photo.getHeight() / 2f;
        photo.setTranslationX(Math.max(-mx, Math.min(mx, tx)));
        photo.setTranslationY(Math.max(-my, Math.min(my, ty)));
    }

    private void show(Item it) {
        zoom = 1;
        photo.setScaleX(1f);
        photo.setScaleY(1f);
        photo.setTranslationX(0f);
        photo.setTranslationY(0f);
        if (shown == null) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        shown = it;
        viewer.setVisibility(View.VISIBLE);
        stopVideo();
        photo.setVisibility(it.video ? View.GONE : View.VISIBLE);
        video.setVisibility(it.video ? View.VISIBLE : View.GONE);
        videoBar.setVisibility(it.video ? View.VISIBLE : View.GONE);
        if (it.video) {
            trim.lo = 0;
            trim.hi = 1;
            trim.invalidate();
            range.setText("");
            seek.setProgress(0);
            video.setVideoURI(it.uri);
            main.post(tick);
            return;
        }
        photo.setImageBitmap(thumbs.get(it.id)); // the thumbnail until the full image is ready
        io.execute(() -> {
            try {
                Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(getContentResolver(), it.uri), (dec, info, src) -> {
                    Size s = info.getSize(); // keep the long side within a GPU texture
                    dec.setTargetSampleSize((Math.max(s.getWidth(), s.getHeight()) + 4095) / 4096);
                });
                main.post(() -> {
                    if (shown == it) photo.setImageBitmap(b);
                });
            } catch (Exception ignored) {
                // The thumbnail stays.
            }
        });
    }

    private void closeViewer() {
        if (shown == null) return;
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        shown = null;
        stopVideo();
        photo.setImageBitmap(null);
        viewer.setVisibility(View.GONE);
    }

    private void stopVideo() {
        main.removeCallbacks(tick);
        player = null;
        video.stopPlayback();
    }

    private void showRange() {
        int ms = video.getDuration();
        if (ms <= 0) return;
        range.setText(time((long) (trim.lo * ms)) + " to " + time((long) (trim.hi * ms)));
    }

    private static String time(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private String mime(Item it) {
        return it.video ? "video/mp4" : "image/jpeg";
    }

    private void share() {
        Intent i = new Intent(Intent.ACTION_SEND).setType(mime(shown)).putExtra(Intent.EXTRA_STREAM, shown.uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, null));
    }

    private void openIn() {
        Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(shown.uri, mime(shown))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
        } catch (Exception e) {
            toast("No app to open it");
        }
    }

    private void askDelete() {
        Item it = shown;
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setMessage(it.video ? "Delete this video?" : "Delete this photo?")
                .setPositiveButton("Delete", (d, w) -> delete(it))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void delete(Item it) {
        try {
            getContentResolver().delete(it.uri, null, null);
            removed(it);
        } catch (RecoverableSecurityException e) {
            // Ccam no longer owns it (e.g. after a reinstall): the system asks the user instead.
            try {
                deleting = it;
                startIntentSenderForResult(MediaStore.createDeleteRequest(getContentResolver(), List.of(it.uri)).getIntentSender(),
                        REQ_DELETE, null, 0, 0, 0);
            } catch (IntentSender.SendIntentException ex) {
                toast("Can't delete it");
            }
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code == REQ_DELETE && result == RESULT_OK && deleting != null) removed(deleting);
        deleting = null;
    }

    /** Drops a deleted item and shows its neighbour, or the grid when none is left. */
    private void removed(Item gone) {
        Item it = find(gone.id);
        if (it == null) return;
        int i = items.indexOf(it);
        items.remove(it);
        thumbs.remove(it.id);
        adapter.notifyDataSetChanged();
        empty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        if (shown != it) return;
        if (items.isEmpty()) closeViewer();
        else show(items.get(Math.min(i, items.size() - 1)));
    }

    /** Writes the trim range to a new MP4 next to the original, which stays untouched. */
    private void saveCopy() {
        int ms = video.getDuration();
        if (saving || ms <= 0) return;
        Item it = shown;
        long from = (long) (trim.lo * ms) * 1000, to = trim.hi >= 1 ? Long.MAX_VALUE : (long) (trim.hi * ms) * 1000;
        saving = true;
        save.setAlpha(0.4f);
        toast("Saving copy");
        io.execute(() -> {
            ContentResolver cr = getContentResolver();
            Uri out = null;
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME,
                        "VID_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + "_trim.mp4");
                v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera");
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                out = cr.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
                if (out == null) throw new IllegalStateException("no new file");
                try (ParcelFileDescriptor src = cr.openFileDescriptor(it.uri, "r");
                     ParcelFileDescriptor dst = cr.openFileDescriptor(out, "rw")) {
                    Trim.cut(src.getFileDescriptor(), dst.getFileDescriptor(), from, to);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(out, done, null, null);
                main.post(() -> toast("Saved copy"));
                load();
            } catch (Exception e) {
                if (out != null) cr.delete(out, null, null);
                main.post(() -> toast("Can't trim: " + e.getMessage()));
            } finally {
                main.post(() -> {
                    saving = false;
                    save.setAlpha(1);
                });
            }
        });
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    /** Two handles on a track: the part of the clip to keep, as shares of its length. */
    public static class TrimBar extends View {
        private static final float GAP = 0.02f; // the handles never cross or meet
        interface Listener {
            void onTrim(float at);
        }

        float lo, hi = 1;
        Listener listener;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float d = getResources().getDisplayMetrics().density;
        private int drag = -1; // 0: start handle, 1: end handle

        public TrimBar(Context c, AttributeSet a) {
            super(c, a);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            // The handles sit near the screen edges, where a drag is otherwise the system back gesture.
            setSystemGestureExclusionRects(java.util.List.of(new android.graphics.Rect(0, 0, r - l, b - t)));
        }

        private float x(float f) {
            float pad = 24 * d;
            return pad + f * (getWidth() - 2 * pad);
        }

        @Override
        protected void onDraw(Canvas c) {
            float y = getHeight() / 2f;
            paint.setColor(0x4DFFFFFF);
            c.drawRoundRect(x(0), y - 2 * d, x(1), y + 2 * d, 2 * d, 2 * d, paint);
            paint.setColor(ACCENT);
            c.drawRect(x(lo), y - 3 * d, x(hi), y + 3 * d, paint);
            paint.setColor(0xFFFFFFFF);
            for (float f : new float[]{lo, hi}) c.drawRoundRect(x(f) - 4 * d, y - 14 * d, x(f) + 4 * d, y + 14 * d, 4 * d, 4 * d, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float f = Math.max(0, Math.min(1, (e.getX() - x(0)) / (x(1) - x(0))));
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                drag = f < (lo + hi) / 2 ? 0 : 1;
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) drag = -1;
            if (drag < 0) return true;
            if (drag == 0) lo = Math.min(f, hi - GAP);
            else hi = Math.max(f, lo + GAP);
            invalidate();
            if (listener != null) listener.onTrim(drag == 0 ? lo : hi);
            return true;
        }
    }
}
