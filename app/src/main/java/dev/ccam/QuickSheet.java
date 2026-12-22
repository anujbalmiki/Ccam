package dev.ccam;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Quick settings sheet: titled sections of segmented rows (every option visible, one tap picks) and on/off
 * tiles. MainActivity declares the rows with lambdas; refresh() re-reads every state and shows only the rows
 * that apply to the current mode.
 */
final class QuickSheet {
    private static final int ACCENT = 0xFFA8C7FA, ON_BG = 0xFF24324A, OFF_BG = 0xFF1E1E21, TEXT = 0xFFE6E6E6, MUTED = 0xFF9A9A9A;

    private final Context ctx;
    private final LinearLayout body;
    private final float dp;
    private final List<Runnable> refreshers = new ArrayList<>();
    private GridLayout tiles; // the section's tile grid, made on its first toggle
    private View sectionTitle;
    private final List<View> sectionRows = new ArrayList<>();

    QuickSheet(Context ctx, LinearLayout body) {
        this.ctx = ctx;
        this.body = body;
        dp = ctx.getResources().getDisplayMetrics().density;
    }

    /** Starts a section; its title hides when none of its rows shows. */
    void section(String title) {
        endSection();
        TextView t = new TextView(ctx);
        t.setText(title);
        t.setTextColor(MUTED);
        t.setTextSize(12);
        t.setPadding(px(4), px(14), 0, px(6));
        body.addView(t);
        sectionTitle = t;
        tiles = null;
    }

    /** A row of options, the current one highlighted. options may change between refreshes (connected mics). */
    void segmented(String label, Supplier<String[]> options, IntSupplier selected, IntConsumer pick, BooleanSupplier visible) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(ctx);
        name.setText(label);
        name.setTextColor(TEXT);
        name.setTextSize(13);
        name.setPadding(px(4), px(4), 0, px(4));
        row.addView(name);
        LinearLayout seg = new LinearLayout(ctx);
        seg.setBackground(round(OFF_BG, 12));
        seg.setPadding(px(3), px(3), px(3), px(3));
        row.addView(seg, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(42)));
        row.setPadding(0, 0, 0, px(8));
        body.addView(row);
        sectionRows.add(row);
        String[][] shown = {null};
        refreshers.add(() -> {
            boolean v = visible.getAsBoolean();
            row.setVisibility(v ? View.VISIBLE : View.GONE);
            if (!v) return;
            String[] o = options.get();
            if (!Arrays.equals(o, shown[0])) { // labels changed: rebuild the buttons
                shown[0] = o;
                seg.removeAllViews();
                for (int k = 0; k < o.length; k++) {
                    int i = k;
                    TextView b = new TextView(ctx);
                    b.setText(o[k]);
                    b.setGravity(Gravity.CENTER);
                    b.setTextSize(13);
                    b.setOnClickListener(x -> {
                        pick.accept(i);
                        refresh();
                    });
                    seg.addView(b, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1));
                }
            }
            int sel = selected.getAsInt();
            for (int k = 0; k < seg.getChildCount(); k++) {
                TextView b = (TextView) seg.getChildAt(k);
                boolean on = k == sel;
                b.setTextColor(on ? ACCENT : TEXT);
                b.setBackground(on ? round(ON_BG, 10) : null);
                b.setSelected(on);
            }
        });
    }

    /** An on/off tile: icon and label, tinted when on. Tiles of a section share a three-column grid. */
    void toggle(String label, int icon, BooleanSupplier on, Runnable flip, BooleanSupplier visible) {
        if (tiles == null) {
            tiles = new GridLayout(ctx);
            tiles.setColumnCount(3);
            tiles.setPadding(0, 0, 0, px(6));
            body.addView(tiles, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            sectionRows.add(tiles);
        }
        LinearLayout t = new LinearLayout(ctx);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(px(10), 0, px(8), 0);
        ImageView i = new ImageView(ctx);
        i.setImageResource(icon);
        t.addView(i, new LinearLayout.LayoutParams(px(18), px(18)));
        TextView l = new TextView(ctx);
        l.setText(label);
        l.setTextSize(12);
        l.setMaxLines(1);
        l.setPadding(px(7), 0, 0, 0);
        t.addView(l);
        t.setContentDescription(label);
        t.setOnClickListener(x -> {
            flip.run();
            refresh();
        });
        tiles.addView(t, cell());
        refreshers.add(() -> {
            boolean v = visible.getAsBoolean();
            t.setVisibility(v ? View.VISIBLE : View.GONE);
            boolean o = on.getAsBoolean();
            t.setBackground(round(o ? ON_BG : OFF_BG, 12));
            l.setTextColor(o ? ACCENT : TEXT);
            i.setColorFilter(o ? ACCENT : TEXT);
            t.setSelected(o);
        });
    }

    private GridLayout.LayoutParams cell() {
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f));
        lp.width = 0;
        lp.height = px(44);
        lp.setMargins(px(3), px(3), px(3), px(3));
        return lp;
    }

    /** A plain text row at the end (a link to the full settings). */
    void link(String label, Runnable open) {
        endSection();
        TextView t = new TextView(ctx);
        t.setText(label);
        t.setTextColor(ACCENT);
        t.setTextSize(13);
        t.setPadding(px(4), px(14), 0, px(4));
        t.setOnClickListener(x -> open.run());
        body.addView(t);
    }

    /** Closes the last section: its title shows only while one of its rows or tiles does. */
    void endSection() {
        if (sectionTitle == null) return;
        View title = sectionTitle;
        List<View> rows = new ArrayList<>(sectionRows);
        List<View> all = new ArrayList<>(); // every tile of the section; the grid holds only the ones that show
        if (tiles != null) for (int k = 0; k < tiles.getChildCount(); k++) all.add(tiles.getChildAt(k));
        List<View> placed = new ArrayList<>();
        refreshers.add(() -> {
            boolean any = false;
            for (View r : rows) {
                if (r instanceof GridLayout g) {
                    List<View> now = new ArrayList<>();
                    for (View t : all) if (t.getVisibility() == View.VISIBLE) now.add(t);
                    if (!now.equals(placed)) { // a hidden child would keep its cell
                        placed.clear();
                        placed.addAll(now);
                        g.removeAllViews();
                        for (View t : now) g.addView(t, cell());
                        for (int k = now.size(); k < 3; k++) g.addView(new View(ctx), cell()); // one or two tiles keep their usual width
                    }
                    r.setVisibility(!now.isEmpty() ? View.VISIBLE : View.GONE);
                }
                any |= r.getVisibility() == View.VISIBLE;
            }
            title.setVisibility(any ? View.VISIBLE : View.GONE);
        });
        sectionTitle = null;
        sectionRows.clear();
        tiles = null;
    }

    void refresh() {
        for (Runnable r : refreshers) r.run();
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusDp * dp);
        return d;
    }

    private int px(int v) {
        return Math.round(v * dp);
    }
}
