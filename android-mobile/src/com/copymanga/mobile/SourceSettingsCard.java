package com.copymanga.mobile;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 【v3.1】漫画源设置卡片 —— 对齐 Venera copy 插件「漫画源」页的视觉呈现。
 *
 * 布局结构（与 Venera 截图一一对应）：
 *  ┌─────────────────────────────────────────┐
 *  │ 拷贝漫画  [v1.4.3]        编辑  刷新  删除 │  ← 标题行 + 版本徽章 + 操作图标
 *  ├─────────────────────────────────────────┤
 *  │ 收藏排序方式            [更新时间  ▾]      │  ← 标签 + 带边框下拉框
 *  │ CDN线路                 [大陆线路  ▾]      │
 *  │ 图片质量                [高 (1500)  ▾]     │
 *  │ 搜索方式                [基础API   ▾]      │
 *  │ API地址                                  │
 *  │ api.copy4000.com                  ✎       │  ← 值 + 编辑图标
 *  ├─────────────────────────────────────────┤
 *  │ 清除设备信息        [点击清除设备信息]      │  ← 胶囊按钮
 *  │ 每次请求后自动清除设备信息        [开关]     │
 *  ├─────────────────────────────────────────┤
 *  │ 重新登录                          ↻       │  ← 带副标题的操作行
 *  │ 点击此处如果登录已过期                     │
 *  │ 注销                              ⇥       │
 *  └─────────────────────────────────────────┘
 *
 * 设计原则：
 *  - 保持 App 现有配色（紫色主色 #5B4BFF、浅灰底色），与整体风格一致；
 *  - 每张卡片有浅色描边，标题用主色强调，提升 API 管理入口可见度；
 *  - 所有交互通过 {@link Callback} 回调宿主，本类不直接处理业务。
 */
public class SourceSettingsCard {

    /** 宿主回调：所有需要 Activity 参与的操作 */
    public interface Callback {
        void onRefreshSource();       // 检查源更新（刷新图标）
        void onResetSource();         // 删除/重置源配置
        void onEditApiAddress();      // 编辑 API 地址（铅笔）
        void onClearDevice();         // 清除设备信息
        void onRelogin();             // 重新登录
        void onLogout();              // 注销
        void onOpenSpeedTest();       // API 测速入口
        void onSettingChanged();      // 任一设置项变更（用于刷新页面）
    }

    private final Context c;
    private final Callback cb;

    public SourceSettingsCard(Context c, Callback cb) {
        this.c = c;
        this.cb = cb;
    }

    /** 构建整张卡片 */
    public View build() {
        LinearLayout card = Ui.vertical(c);
        // 卡片：白底 + 浅色描边（比纯色块更醒目、层次更清晰）
        GradientDrawable bg = Ui.roundStroke(Ui.CARD, 14, Color.parseColor("#E4E0FA"), c);
        card.setBackground(bg);
        card.setPadding(Ui.dp(c, 16), Ui.dp(c, 14), Ui.dp(c, 16), Ui.dp(c, 12));

        card.addView(buildHeader());
        card.addView(fullDivider());

        // ---- 线路 / 画质两个核心下拉（Venera 风格）----
        // 注：Venera 原版还有「收藏排序方式」「搜索方式」，但本 App 目前
        // 没有收藏列表接口、网页搜索路径实测 404，故不放置无法生效的假开关；
        // 代之以本 App 真实存在的两个源级开关（请求伪装 / 动态地址变换）。
        card.addView(buildRegionRow());
        card.addView(thickDivider());

        card.addView(buildQualityRow());
        card.addView(thickDivider());

        card.addView(buildToggleRow("请求伪装",
                "随机化 UA / 请求头 / 请求节奏，降低被风控概率",
                Prefs.camouflage(c), new ToggleChange() {
                    public void on(boolean v) {
                        Prefs.setCamouflage(c, v);
                        Camouflage.setEnabled(v);
                    }
                }));
        card.addView(thickDivider());

        card.addView(buildToggleRow("动态地址变换",
                "失败域名自动冷却并轮换入口，应对 IP 封禁",
                Prefs.endpointRotation(c), new ToggleChange() {
                    public void on(boolean v) {
                        Prefs.setEndpointRotation(c, v);
                        EndpointPool.setEnabled(v);
                    }
                }));
        card.addView(thickDivider());

        // ---- API 地址（醒目状态条）----
        card.addView(buildApiAddressRow());
        card.addView(fullDivider());

        // ---- 【v3.1】客户端身份认证 ----
        card.addView(buildClientAuthRow());
        card.addView(thickDivider());

        // ---- 设备信息 ----
        card.addView(buildClearDeviceRow());
        card.addView(thickDivider());
        card.addView(buildAutoClearDeviceRow());
        card.addView(fullDivider());

        // ---- 账号操作 ----
        card.addView(buildActionRow("重新登录", "点击此处如果登录已过期", "↻",
                new View.OnClickListener() {
                    public void onClick(View v) { cb.onRelogin(); }
                }));
        card.addView(thickDivider());
        card.addView(buildActionRow("注销", null, "⇥",
                new View.OnClickListener() {
                    public void onClick(View v) { cb.onLogout(); }
                }));

        return card;
    }

    // ------------------------------------------------------------------
    // 标题行：拷贝漫画 [v1.4.3] + 三个操作图标
    // ------------------------------------------------------------------
    private View buildHeader() {
        LinearLayout head = Ui.horizontal(c);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = Ui.text(c, "拷贝漫画", 16, Ui.TEXT, true);
        head.addView(title,
                new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String ver = Prefs.sourceVersion(c);
        TextView badge = Ui.text(c, ver.isEmpty() ? "未同步" : "v" + ver,
                11.5f, Ui.PRIMARY, true);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(Ui.dp(c, 8), Ui.dp(c, 3), Ui.dp(c, 8), Ui.dp(c, 3));
        badge.setBackground(Ui.round(Color.parseColor("#EEE9FF"), 10, c));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.rightMargin = Ui.dp(c, 10);
        head.addView(badge, bp);

        // 三个操作图标：编辑 / 刷新 / 删除
        head.addView(iconBtn("☰", new View.OnClickListener() {
            public void onClick(View v) { cb.onOpenSpeedTest(); }
        }));
        head.addView(iconBtn("⟳", new View.OnClickListener() {
            public void onClick(View v) { cb.onRefreshSource(); }
        }));
        head.addView(iconBtn("✕", new View.OnClickListener() {
            public void onClick(View v) { cb.onResetSource(); }
        }));
        return head;
    }

    /** 图标按钮（圆形浅底） */
    private TextView iconBtn(String glyph, View.OnClickListener l) {
        TextView t = Ui.text(c, glyph, 17, Ui.TEXT2, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(c, 9), Ui.dp(c, 5), Ui.dp(c, 9), Ui.dp(c, 5));
        t.setBackground(Ui.round(Color.parseColor("#F2F3F8"), 16, c));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = Ui.dp(c, 5);
        t.setLayoutParams(lp);
        t.setOnClickListener(l);
        return t;
    }

    // ------------------------------------------------------------------
    // 通用设置行：左标签 + 右控件
    // ------------------------------------------------------------------
    private LinearLayout settingRow(String label) {
        LinearLayout row = Ui.horizontal(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(c, 11), 0, Ui.dp(c, 11));
        TextView tv = Ui.text(c, label, 14, Ui.TEXT, false);
        row.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private interface ToggleChange { void on(boolean value); }

    /** 带副标题的开关行（Venera 的开关项风格） */
    private View buildToggleRow(String label, String sub, boolean checked,
                                final ToggleChange change) {
        LinearLayout row = Ui.horizontal(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(c, 11), 0, Ui.dp(c, 11));
        LinearLayout left = Ui.vertical(c);
        left.addView(Ui.text(c, label, 14, Ui.TEXT, false));
        TextView s = Ui.text(c, sub, 11, Ui.TEXT2, false);
        s.setPadding(0, Ui.dp(c, 3), 0, 0);
        left.addView(s);
        row.addView(left, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(c);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                change.on(v);
            }
        });
        row.addView(sw);
        return row;
    }

    /** 带边框圆角的下拉框（Venera 风格） */
    private Spinner styledSpinner(String[] items, int sel) {
        Spinner sp = new Spinner(c);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(c,
                android.R.layout.simple_spinner_item, items) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                if (v instanceof TextView) {
                    TextView t = (TextView) v;
                    t.setTextColor(Ui.TEXT);
                    t.setTextSize(13.5f);
                    t.setGravity(Gravity.CENTER_VERTICAL);
                }
                return v;
            }
        };
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        sp.setSelection(sel);
        // 用 background 选择器让下拉框有边框
        sp.setBackgroundResource(R.drawable.spinner_border);
        return sp;
    }

    /** CDN线路：0=海外 / 1=国内（跟随当前入口 region） */
    private View buildRegionRow() {
        LinearLayout row = settingRow("CDN线路");
        final String[] items = {"大陆线路", "海外线路"};
        final String[] vals = {"1", "0"};
        String cur = currentRegion();
        int sel = "0".equals(cur) ? 1 : 0;
        final Spinner sp = styledSpinner(items, sel);
        sp.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            boolean first = true;
            public void onItemSelected(android.widget.AdapterView<?> p, View v, int i, long id) {
                if (first) { first = false; return; }
                applyRegion(vals[i]);
                cb.onSettingChanged();
            }
            public void onNothingSelected(android.widget.AdapterView<?> p) { }
        });
        row.addView(sp, new LinearLayout.LayoutParams(Ui.dp(c, 132),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private String currentRegion() {
        String ov = Prefs.regionOverride(c);
        if (!ov.isEmpty()) return ov;
        String name = Prefs.hostName(c);
        for (Api.Host h : Prefs.allHosts(c)) {
            if (h.name.equals(name)) return h.region;
        }
        return "0";
    }

    private void applyRegion(String region) {
        // 切到"拷贝漫画·海外/国内"内置入口，region 随入口走
        String targetName = "1".equals(region) ? "拷贝漫画·国内" : "拷贝漫画·海外";
        for (Api.Host h : Prefs.allHosts(c)) {
            if (h.name.equals(targetName)) {
                Prefs.setRegionOverride(c, "");
                Prefs.setHost(c, h.name, h.url);
                return;
            }
        }
        // 找不到内置入口则直接写覆盖
        Prefs.setRegionOverride(c, region);
    }

    /** 图片质量：低(800) / 中(1200) / 高(1500) */
    private View buildQualityRow() {
        LinearLayout row = settingRow("图片质量");
        final String[] labels = {"低 (800)", "中 (1200)", "高 (1500)"};
        final String[] vals = {"800", "1200", "1500"};
        String q = Prefs.imageQuality(c);
        int sel = 2;
        for (int i = 0; i < vals.length; i++) if (vals[i].equals(q)) sel = i;
        final Spinner sp = styledSpinner(labels, sel);
        sp.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            boolean first = true;
            public void onItemSelected(android.widget.AdapterView<?> p, View v, int i, long id) {
                if (first) { first = false; return; }
                Prefs.setImageQuality(c, vals[i]);
                Prefs.setHighQuality(c, true);
                cb.onSettingChanged();
            }
            public void onNothingSelected(android.widget.AdapterView<?> p) { }
        });
        row.addView(sp, new LinearLayout.LayoutParams(Ui.dp(c, 132),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    /** API 地址：醒目的状态块（主色左边条 + 值 + 编辑图标） */
    private View buildApiAddressRow() {
        LinearLayout wrap = Ui.vertical(c);
        wrap.setPadding(0, Ui.dp(c, 9), 0, Ui.dp(c, 9));
        wrap.addView(Ui.text(c, "API地址", 14, Ui.TEXT, false));

        LinearLayout bar = Ui.horizontal(c);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable barBg = Ui.round(Color.parseColor("#F5F4FF"), 10, c);
        bar.setBackground(barBg);
        bar.setPadding(Ui.dp(c, 12), Ui.dp(c, 10), Ui.dp(c, 10), Ui.dp(c, 10));

        // 显示当前实际生效的域名（hostName/hostUrl），而非源同步缓存的
        // autoApiHost —— 后者可能是历史残留值，与实际请求入口不一致。
        TextView val = Ui.text(c, hostDisplay(), 13, Ui.PRIMARY, true);
        val.setSingleLine(true);
        bar.addView(val, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView edit = Ui.text(c, "✎", 18, Ui.PRIMARY, true);
        edit.setPadding(Ui.dp(c, 8), 0, Ui.dp(c, 2), 0);
        edit.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { cb.onEditApiAddress(); }
        });
        bar.addView(edit);
        wrap.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) {
            {
                topMargin = Ui.dp(c, 7);
            }
        });
        return wrap;
    }

    private String hostDisplay() {
        String url = Prefs.hostUrl(c);
        String name = url.replace("https://", "").replace("/api/v3", "");
        // 标注线路类型：App API 需签名+设备指纹，兼容性弱于 Web API
        String plat = "1";
        for (Api.Host h : Prefs.allHosts(c)) {
            if (h.name.equals(Prefs.hostName(c)) && h.url.equals(url)) {
                plat = h.platform;
                break;
            }
        }
        return name + ("3".equals(plat) ? "  · App线路" : "  · Web线路");
    }

    /** 清除设备信息：胶囊按钮 */
    private View buildClearDeviceRow() {
        LinearLayout row = settingRow("清除设备信息");
        TextView btn = Ui.text(c, "点击清除设备信息", 12.5f, Ui.TEXT2, false);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(Ui.dp(c, 12), Ui.dp(c, 7), Ui.dp(c, 12), Ui.dp(c, 7));
        btn.setBackground(Ui.round(Color.parseColor("#EEEEF3"), 16, c));
        btn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { cb.onClearDevice(); }
        });
        row.addView(btn);
        return row;
    }

    /** 自动清除设备信息：Switch */
    private View buildAutoClearDeviceRow() {
        LinearLayout row = settingRow("每次请求后自动清除设备信息");
        Switch sw = new Switch(c);
        sw.setChecked(Prefs.autoClearDevice(c));
        sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                Prefs.setAutoClearDevice(c, v);
                cb.onSettingChanged();
            }
        });
        row.addView(sw);
        return row;
    }

    /**
     * 【v3.1】客户端身份认证模式选择。
     *
     * 关闭   —— 不发送任何身份头（完全裸请求）
     * 基础   —— build-signature（我方 APK 签名证书 SHA-1）+ x-client-id
     * 完整   —— 基础 + x-client-nonce / x-client-ts，且把 client-id+nonce 纳入 HMAC 签名
     */
    private View buildClientAuthRow() {
        LinearLayout row = Ui.horizontal(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(c, 10), 0, Ui.dp(c, 10));

        LinearLayout left = Ui.vertical(c);
        left.addView(Ui.text(c, "身份认证", 14, Ui.TEXT, false));
        TextView sub = Ui.text(c, "携带本机 APK 签名证书摘要自证身份（官方 App 同款机制）",
                11.5f, Ui.TEXT2, false);
        sub.setPadding(0, Ui.dp(c, 3), 0, 0);
        left.addView(sub);
        row.addView(left, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final String[] names = {"关闭", "基础", "完整"};
        final int[] vals = {ClientIdentity.MODE_OFF, ClientIdentity.MODE_BASIC,
                ClientIdentity.MODE_FULL};
        int cur = ClientIdentity.mode(c);
        final TextView[] chips = new TextView[3];
        LinearLayout box = Ui.horizontal(c);
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            boolean on = vals[i] == cur;
            TextView t = Ui.text(c, names[i], 12.5f, on ? Color.WHITE : Ui.TEXT2, on);
            t.setGravity(Gravity.CENTER);
            t.setPadding(Ui.dp(c, 12), Ui.dp(c, 6), Ui.dp(c, 12), Ui.dp(c, 6));
            t.setBackground(on ? Ui.round(Ui.PRIMARY, 12, c)
                    : Ui.round(Color.parseColor("#F0F0F5"), 12, c));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = Ui.dp(c, 5);
            chips[i] = t;
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    ClientIdentity.setMode(c, vals[idx]);
                    for (int k = 0; k < chips.length; k++) {
                        boolean sel = (k == idx);
                        chips[k].setTextColor(sel ? Color.WHITE : Ui.TEXT2);
                        chips[k].setBackground(sel ? Ui.round(Ui.PRIMARY, 12, c)
                                : Ui.round(Color.parseColor("#F0F0F5"), 12, c));
                    }
                    cb.onSettingChanged();
                    android.widget.Toast.makeText(c,
                            "身份认证：" + names[idx], android.widget.Toast.LENGTH_SHORT).show();
                }
            });
            box.addView(t, lp);
        }
        row.addView(box);
        return row;
    }

    /** 带副标题的操作行（重新登录 / 注销） */
    private View buildActionRow(String label, String sub, String glyph,
                                View.OnClickListener click) {
        LinearLayout row = Ui.horizontal(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(c, 10), 0, Ui.dp(c, 10));
        LinearLayout left = Ui.vertical(c);
        left.addView(Ui.text(c, label, 14, Ui.TEXT, false));
        if (sub != null && !sub.isEmpty()) {
            TextView s = Ui.text(c, sub, 11.5f, Ui.TEXT2, false);
            s.setPadding(0, Ui.dp(c, 3), 0, 0);
            left.addView(s);
        }
        row.addView(left, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView icon = Ui.text(c, glyph, 19, Ui.TEXT2, true);
        icon.setGravity(Gravity.CENTER);
        icon.setPadding(Ui.dp(c, 8), Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4));
        icon.setOnClickListener(click);
        row.addView(icon);
        return row;
    }

    // ------------------------------------------------------------------
    // 分隔线
    // ------------------------------------------------------------------
    private View thickDivider() {
        View v = new View(c);
        v.setBackgroundColor(Color.parseColor("#F0F1F6"));
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 1)));
        return v;
    }

    private View fullDivider() {
        View v = new View(c);
        v.setBackgroundColor(Ui.DIVIDER);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(c, 0.7f))));
        return v;
    }
}
