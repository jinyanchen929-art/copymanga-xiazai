package com.copymanga.mobile;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** 漫画列表适配器（封面 + 标题 + 作者；排行榜模式带名次徽标） */
public class ComicAdapter extends BaseAdapter {

    private final Context ctx;
    public final List<Api.Comic> items = new ArrayList<>();
    /** 排行榜模式：显示名次徽标 */
    public boolean showRank = false;

    public ComicAdapter(Context c) { this.ctx = c; }

    public void setData(List<Api.Comic> d, boolean append) {
        // 【v2.1】先复制到临时列表再赋值，避免 getView 并发遍历时 ConcurrentModificationException
        List<Api.Comic> copy = new ArrayList<>();
        if (d != null) copy.addAll(d);
        if (!append) items.clear();
        items.addAll(copy);
        notifyDataSetChanged();
    }

    public int getCount() { return items.size(); }
    public Object getItem(int i) { return items.get(i); }
    public long getItemId(int i) { return i; }

    private static int medalColor(int rank) {
        if (rank == 1) return Color.parseColor("#E8A317");
        if (rank == 2) return Color.parseColor("#8B95A5");
        if (rank == 3) return Color.parseColor("#C08552");
        return Color.parseColor("#C8CCD8");
    }

    public View getView(int pos, View convert, ViewGroup parent) {
        // 【v2.1】滑到底部触发分页加载时，setData 会清空并重建 items，
        // ListView 可能仍用旧 pos 调 getView → 越界崩溃。必须做边界防护。
        if (pos < 0 || pos >= items.size()) {
            // 返回一个占位空行，绝不能在此处访问 items.get(pos)
            if (convert != null) return convert;
            LinearLayout empty = Ui.horizontal(ctx);
            empty.setLayoutParams(new android.widget.AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(ctx, 100)));
            empty.setBackgroundColor(Ui.CARD);
            return empty;
        }
        LinearLayout row;
        Holder h;
        if (convert == null) {
            row = Ui.horizontal(ctx);
            row.setPadding(Ui.dp(ctx, 12), Ui.dp(ctx, 10), Ui.dp(ctx, 14), Ui.dp(ctx, 10));
            row.setBackgroundColor(Ui.CARD);
            row.setLayoutParams(new android.widget.AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setGravity(Gravity.CENTER_VERTICAL);

            // 名次徽标（排行榜用）
            TextView badge = Ui.text(ctx, "", 13, Color.WHITE, true);
            badge.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    Ui.dp(ctx, 26), Ui.dp(ctx, 26));
            blp.rightMargin = Ui.dp(ctx, 9);
            badge.setLayoutParams(blp);
            badge.setVisibility(View.GONE);

            ImageView cover = new ImageView(ctx);
            cover.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(ctx, 66), Ui.dp(ctx, 88)));
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.setBackgroundResource(R.drawable.cover_bg);
            cover.setClipToOutline(true);

            LinearLayout info = Ui.vertical(ctx);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            ilp.leftMargin = Ui.dp(ctx, 12);
            info.setLayoutParams(ilp);

            TextView title = Ui.text(ctx, "", 14.5f, Ui.TEXT, true);
            title.setMaxLines(2);
            TextView author = Ui.text(ctx, "", 11.5f, Ui.TEXT2, false);
            author.setPadding(0, Ui.dp(ctx, 4), 0, 0);
            TextView status = Ui.text(ctx, "", 10.5f, Ui.PRIMARY, false);
            status.setPadding(0, Ui.dp(ctx, 5), 0, 0);

            info.addView(title);
            info.addView(author);
            info.addView(status);

            row.addView(badge);
            row.addView(cover);
            row.addView(info);

            h = new Holder();
            h.badge = badge;
            h.cover = cover;
            h.title = title;
            h.author = author;
            h.status = status;
            row.setTag(h);
            convert = row;
        } else {
            h = (Holder) convert.getTag();
            // 【v2.1】tag 可能被复用/破坏，兜底重建，避免 h.title 空指针
            if (h == null || h.title == null || h.cover == null) {
                return getView(pos, null, parent);
            }
        }
        Api.Comic c = items.get(pos);
        h.title.setText(c.name);
        h.author.setText(c.author.isEmpty() ? "佚名" : c.author);
        h.status.setText(c.status == null ? "" : c.status);

        if (showRank) {
            int rank = pos + 1;
            h.badge.setVisibility(View.VISIBLE);
            h.badge.setText(rank <= 99 ? String.valueOf(rank) : "99+");
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(medalColor(rank));
            h.badge.setBackground(g);
            h.badge.setTextSize(rank <= 3 ? 13f : 11f);
            h.badge.setTypeface(null, Typeface.BOLD);
        } else {
            h.badge.setVisibility(View.GONE);
        }

        h.cover.setImageDrawable(null);
        ImgLoader.load(c.cover, h.cover);
        return convert;
    }

    static class Holder {
        TextView badge;
        ImageView cover;
        TextView title, author, status;
    }
}
