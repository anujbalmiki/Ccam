package dev.ccam;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/** Full-width frame whose height follows the camera preview's aspect ratio (portrait). */
public class AspectFrame extends FrameLayout {
    private float ratio = 16f / 9f; // height / width

    public AspectFrame(Context c, AttributeSet a) {
        super(c, a);
    }

    /** True when the ratio changed (the caller may animate the new size). */
    boolean setRatio(float r) {
        if (r == ratio) return false;
        ratio = r;
        requestLayout();
        return true;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = Math.round(w * ratio);
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }
}
