package com.copymanga.mobile;

import java.io.File;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 自然排序（Natural Sort）工具（v1.9）。
 *
 * 问题：Java 的 String.compareTo 是**字典序**，会得到
 *        "第09話" < "第100話" < "第109話" < "第10話" < "第110話"
 *        导致章节/页面顺序完全错乱。
 *
 * 方案：把字符串切成「数字段」与「非数字段」，数字段按**数值**比较，
 *      非数字段按字典序比较，从而 "第2話" < "第10話"。
 *
 * 支持的常见命名：
 *      第001话 / 第01話 / 第01卷 / Chapter 001 / chapter-12 / 0001 / 1
 *      001.jpg / 1.webp / 0001.png …
 *
 * 设计要点：
 *  - 纯静态工具，无状态、线程安全；
 *  - 不依赖任何 Android API，可在任何环境（含单元测试）使用；
 *  - 对没有数字的名字，退化为普通字典序（保证稳定、可预期）。
 */
public class NaturalSort {

    private NaturalSort() {}

    /**
     * 自然排序比较器：数字段按数值比，非数字段按字典序比。
     * 数值相同时（如 "第01話" 与 "第1話"）再按字典序兜底，保证比较器**全序**，
     * 不会出现排序结果不稳定。
     */
    public static final Comparator<String> COMPARATOR = new Comparator<String>() {
        @Override
        public int compare(String a, String b) {
            if (a == null) return b == null ? 0 : -1;
            if (b == null) return 1;
            int r = compareNatural(a, b);
            if (r != 0) return r;
            return a.compareTo(b);   // 全序兜底
        }
    };

    /** 文件名自然排序比较器 */
    public static final Comparator<File> FILE_COMPARATOR = new Comparator<File>() {
        @Override
        public int compare(File a, File b) {
            if (a == null) return b == null ? 0 : -1;
            if (b == null) return 1;
            return COMPARATOR.compare(a.getName(), b.getName());
        }
    };

    /**
     * 自然比较两个字符串。
     * 返回 &lt;0 / 0 / &gt;0。
     */
    public static int compareNatural(String a, String b) {
        if (a == null) return b == null ? 0 : -1;
        if (b == null) return 1;
        int i = 0, j = 0;
        int la = a.length(), lb = b.length();
        while (i < la && j < lb) {
            char ca = a.charAt(i);
            char cb = b.charAt(j);
            boolean da = ca >= '0' && ca <= '9';
            boolean db = cb >= '0' && cb <= '9';
            if (da && db) {
                // ---- 数字段：按数值比较，跳过前导零 ----
                int si = i, sj = j;
                while (i < la && a.charAt(i) >= '0' && a.charAt(i) <= '9') i++;
                while (j < lb && b.charAt(j) >= '0' && b.charAt(j) <= '9') j++;
                String na = a.substring(si, i);
                String nb = b.substring(sj, j);
                int cmp = compareNumeric(na, nb);
                if (cmp != 0) return cmp;
            } else {
                // ---- 非数字段：字典序 ----
                if (ca != cb) return ca < cb ? -1 : 1;
                i++;
                j++;
            }
        }
        // 长度不同：先比剩余长度（"第1話" vs "第1話Extra" → 前者小）
        if (i < la) return 1;
        if (j < lb) return -1;
        return 0;
    }

    /**
     * 比较两个纯数字串的数值大小（忽略前导零）。
     * 长度不同则位数多的更大；长度相同则逐位比。
     */
    private static int compareNumeric(String a, String b) {
        String sa = stripLeadingZeros(a);
        String sb = stripLeadingZeros(b);
        if (sa.length() != sb.length()) {
            return sa.length() < sb.length() ? -1 : 1;
        }
        return sa.compareTo(sb);
    }

    /** 去掉前导零；全为 0 时保留一个 "0" */
    private static String stripLeadingZeros(String s) {
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') i++;
        return s.substring(i);
    }

    /**
     * 提取字符串中的首个数字（用于把 "第12話" → 12）。
     * 没有数字返回 -1。
     */
    public static int extractNumber(String s) {
        if (s == null) return -1;
        int i = 0, n = s.length();
        while (i < n && !(s.charAt(i) >= '0' && s.charAt(i) <= '9')) i++;
        if (i >= n) return -1;
        int start = i;
        long v = 0;
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            v = v * 10 + (s.charAt(i) - '0');
            if (v > Integer.MAX_VALUE) v = Integer.MAX_VALUE;
            i++;
        }
        if (i == start) return -1;
        return (int) v;
    }

    // ---------------------------------------------------------------- 便捷方法

    /** 自然排序字符串数组（原地） */
    public static void sort(String[] arr) {
        if (arr == null) return;
        Arrays.sort(arr, COMPARATOR);
    }

    /** 自然排序 List<String>（原地） */
    public static void sort(List<String> list) {
        if (list == null) return;
        java.util.Collections.sort(list, COMPARATOR);
    }

    /** 自然排序 File[]（原地） */
    public static void sort(File[] files) {
        if (files == null) return;
        Arrays.sort(files, FILE_COMPARATOR);
    }

    /** 自然排序 List<File>（原地） */
    public static void sortFiles(List<File> files) {
        if (files == null) return;
        java.util.Collections.sort(files, FILE_COMPARATOR);
    }
}
