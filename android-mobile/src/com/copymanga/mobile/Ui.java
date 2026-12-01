package com.copymanga.mobile;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 轻量 UI 工具：dp/sp 换算、圆角背景、常用控件 */
public class Ui {

    public static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    public static GradientDrawable round(int color, float radiusDp, Context c) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    public static GradientDrawable roundStroke(int color, float radiusDp, int strokeColor, Context c) {
        GradientDrawable g = round(color, radiusDp, c);
        g.setStroke(dp(c, 1), strokeColor);
        return g;
    }

    public static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    public static View divider(Context c, int color) {
        View v = new View(c);
        v.setBackgroundColor(color);
        v.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                Math.max(1, dp(c, 0.7f))));
        return v;
    }

    public static View space(Context c, float heightDp) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(c, heightDp)));
        return v;
    }

    public static int col(Context c, int res) { return c.getResources().getColor(res); }

    public static LinearLayout horizontal(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    public static LinearLayout vertical(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    // ---------------- 自适应布局 ----------------

    /** 当前屏幕最窄边（dp）——用于判断手机 / 平板 */
    public static int smallestWidthDp(Context c) {
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        float w = dm.widthPixels / dm.density;
        float h = dm.heightPixels / dm.density;
        return (int) Math.min(w, h);
    }

    /** 是否平板（最窄边 >= 600dp，符合 Android 官方 sw600dp 判定） */
    public static boolean isTablet(Context c) {
        return smallestWidthDp(c) >= 600;
    }

    /** 是否横屏（优先用 Configuration，兼容旋转后 metrics 未及时更新的情况） */
    public static boolean isLandscape(Context c) {
        try {
            int ori = c.getResources().getConfiguration().orientation;
            if (ori == android.content.res.Configuration.ORIENTATION_LANDSCAPE) return true;
            if (ori == android.content.res.Configuration.ORIENTATION_PORTRAIT) return false;
        } catch (Exception ignored) {
        }
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        return dm.widthPixels > dm.heightPixels;
    }

    /** 是否需要宽屏（侧边导航）布局：平板 或 横屏 */
    public static boolean useWideLayout(Context c) {
        return isTablet(c) || isLandscape(c);
    }

    /** 列表/网格列数：按可用宽度自适应（手机 1 列，平板 2-3 列） */
    public static int listColumns(Context c) {
        int w = c.getResources().getDisplayMetrics().widthPixels;
        int dp = (int) (w / c.getResources().getDisplayMetrics().density);
        if (dp >= 1100) return 3;
        if (dp >= 700) return 2;
        return 1;
    }

    /** 章节胶囊列数：手机 2 列，平板 3-4 列 */
    public static int chipColumns(Context c) {
        int w = c.getResources().getDisplayMetrics().widthPixels;
        int dp = (int) (w / c.getResources().getDisplayMetrics().density);
        if (dp >= 1100) return 4;
        if (dp >= 700) return 3;
        return 2;
    }

    /** 内容区最大宽度（dp）：平板上限制阅读宽度，避免一行太长 */
    public static int contentMaxWidthDp(Context c) {
        return isTablet(c) ? 1100 : 100000;
    }


    public static int PRIMARY = Color.parseColor("#5B4BFF");
    public static int PRIMARY_DARK = Color.parseColor("#4335D6");
    public static int BG = Color.parseColor("#F6F7FB");
    public static int CARD = Color.WHITE;
    public static int TEXT = Color.parseColor("#1B1D28");
    public static int TEXT2 = Color.parseColor("#6B7280");
    public static int DIVIDER = Color.parseColor("#E8EAF0");
    public static int SUCCESS = Color.parseColor("#12A150");
    public static int WARNING = Color.parseColor("#E08A00");
}
