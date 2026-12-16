package dev.ccam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.WindowInsets;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Settings, in MainActivity's own preferences file ("MainActivity", what its getPreferences opens).
 * MainActivity reads them in onResume; the launch format only in onCreate.
 */
public class SettingsActivity extends Activity {
    static final float[] VOLUMES = {0f, 0.12f, 0.25f, 0.5f}; // by "sound" level
    private static final String[] SOUNDS = {"Off", "Low", "Medium", "High"};
    private static final String[] FORMATS = {"Remember last used", "FHD 30 fps", "FHD 60 fps", "4K 30 fps", "4K 60 fps"};
    private static final int ACCENT = 0xFFA8C7FA, GREY = 0xFF9AA0A6;

    private SharedPreferences prefs;
    private LinearLayout list;
    private String storage = "Counting...";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("MainActivity", MODE_PRIVATE);
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return in;
        });

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        ImageView back = new ImageView(this);
        back.setImageResource(R.drawable.ic_back);
        back.setScaleType(ImageView.ScaleType.CENTER);
        back.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, null));
        back.setContentDescription("Back");
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams((int) (56 * dp), (int) (56 * dp)));
        TextView title = new TextView(this);
        title.setText("Settings");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(20);
        bar.addView(title);
        root.addView(bar);

        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding((int) (12 * dp), (int) (4 * dp), (int) (12 * dp), (int) (12 * dp));
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        build();
        countStorage();
    }

    private void build() {
        list.removeAllViews();
        choice("Shutter and record sound", SOUNDS, "sound", 2);
        choice("Video format at launch", FORMATS, "format", 0);
        toggle("Grid lines", "grid", true);
        toggle("Location tags", "location", false);
        toggle("Volume keys as shutter", "volumeKeys", true);
        row("Storage", storage, false, null);
    }

    private void choice(String title, String[] items, String key, int def) {
        int cur = prefs.getInt(key, def);
        row(title, items[cur], true, () -> new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(title)
                .setSingleChoiceItems(items, cur, (d, w) -> {
                    prefs.edit().putInt(key, w).apply();
                    d.dismiss();
                    build();
                })
                .show());
    }

    private void toggle(String title, String key, boolean def) {
        boolean location = key.equals("location");
        boolean on = prefs.getBoolean(key, def) && (!location || locationAllowed()); // revoked access shows as off
        row(title, on ? "On" : "Off", on, () -> {
            if (location && !on && !locationAllowed()) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, 1);
                return;
            }
            prefs.edit().putBoolean(key, !on).apply();
            build();
        });
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (locationAllowed()) {
            prefs.edit().putBoolean("location", true).apply();
            build();
        } else {
            Toast.makeText(this, "Location tags need location access; allow it in Ccam's app settings", Toast.LENGTH_LONG).show();
        }
    }

    private boolean locationAllowed() { // approximate (coarse) is enough
        return checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** A dark row: title, and the value under it (accent when on). action null: not tappable. */
    private void row(String title, String value, boolean accent, Runnable action) {
        float dp = getResources().getDisplayMetrics().density;
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.VERTICAL);
        r.setPadding((int) (16 * dp), (int) (14 * dp), (int) (16 * dp), (int) (14 * dp));
        r.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), new ColorDrawable(0xFF1A1A1A), null));
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(16);
        r.addView(t);
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(accent ? ACCENT : GREY);
        v.setTextSize(14);
        v.setPadding(0, (int) (2 * dp), 0, 0);
        r.addView(v);
        if (action != null) r.setOnClickListener(x -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (2 * dp);
        list.addView(r, lp);
    }

    /** Ccam's own captures (as in MainActivity.loadLastCapture) and the free space, off the main thread. */
    private void countStorage() {
        new Thread(() -> {
            int n = 0;
            long bytes = 0;
            Bundle q = new Bundle();
            q.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (1,3) AND "
                    + MediaStore.Files.FileColumns.OWNER_PACKAGE_NAME + "=?");
            q.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{getPackageName()});
            try (Cursor c = getContentResolver().query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    new String[]{MediaStore.MediaColumns.SIZE}, q, null)) {
                while (c != null && c.moveToNext()) {
                    n++;
                    bytes += c.getLong(0);
                }
            } catch (Exception ignored) {
                // counted as none
            }
            long free = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
            String s = "DCIM/Camera\n" + n + (n == 1 ? " photo or video, " : " photos and videos, ")
                    + Formatter.formatShortFileSize(this, bytes) + "\n" + Formatter.formatShortFileSize(this, free) + " free";
            runOnUiThread(() -> {
                storage = s;
                if (!isDestroyed()) build();
            });
        }).start();
    }
}
