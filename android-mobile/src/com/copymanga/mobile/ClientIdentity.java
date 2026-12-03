package com.copymanga.mobile;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * 【v3.1】客户端身份认证。
 *
 * ── 背景（来自对官方 APK 的静态分析）────────────────────────────
 * 官方 App（copymanga 3.1.1，Flutter）在每个请求里带 `buildSignature` 字段，
 * 作用是**客户端身份自证**——官方 App 运行时从 PackageManager 读取自己的
 * APK 签名证书摘要并上报，服务端据此识别"这是正版 App 构建"。
 * 证书指纹**没有硬编码**在二进制里（实测 libapp.so 中 0 处），
 * 说明它就是"各自报各自的证书"，而非某个共享密钥。
 *
 * ── 我们的做法（诚实自证，不冒充官方）────────────────────────
 * 1. `build-signature` 携带**我们自己的 APK 签名证书 SHA-1**，
 *    运行时从 PackageManager 读取，和官方 App 的机制完全同构；
 * 2. 额外带 `x-client-id`（稳定客户端 ID，首次生成后持久化）、
 *    `x-client-nonce`（每次请求随机）、`x-client-ts`（毫秒时间戳）；
 * 3. **把身份摘要与 nonce 一起纳入 HMAC 签名**，使签名同时覆盖
 *    "时间窗 + 请求身份 + 防重放随机数"，伪造请求的成本显著提高。
 *
 * ── 诚实的边界说明 ─────────────────────────────────────────
 * 实测（.venera_analysis/probe_auth.py）：带 / 不带 build-signature、
 * 带我方证书 / 带官方证书，服务端响应**完全一致**（均 200 且数据相同）。
 * 也就是说 build-signature **不是数据接口的放行硬门槛**，它更像服务端
 * 打分与灰度统计用的软信号。
 * 因此本模块的作用是：
 *   - 让服务端能把我们识别为"一个身份稳定、请求格式正规的客户端"，
 *     而不是"一堆格式随机的裸爬虫"；
 *   - 真正规避 IP 级 210 仍然只能靠换出口 IP（切网络 / 代理）。
 *
 * 模式开关（Prefs.clientAuthMode）：
 *   0 = 关闭（完全不发送身份头）
 *   1 = 基础（build-signature + client-id）
 *   2 = 完整（+ nonce + ts 纳入签名）
 */
public class ClientIdentity {

    public static final int MODE_OFF = 0;
    public static final int MODE_BASIC = 1;
    public static final int MODE_FULL = 2;

    /** 本机 APK 签名证书 SHA-1（运行时读取，失败时退化为主机级随机标识） */
    private static volatile String certSha1 = "";
    private static volatile boolean certLoaded = false;

    private static final SecureRandom RND = new SecureRandom();

    /**
     * 读取本 App 的签名证书 SHA-1（大写 hex，无冒号）。
     * 与官方 App 同构：读取自己 APK 的签名，而不是硬编码某个固定值。
     */
    public static String certSha1(Context ctx) {
        if (certLoaded) return certSha1;
        synchronized (ClientIdentity.class) {
            if (certLoaded) return certSha1;
            String v = "";
            try {
                PackageManager pm = ctx.getPackageManager();
                String pkg = ctx.getPackageName();
                Signature[] sigs = null;
                if (Build.VERSION.SDK_INT >= 28) {
                    PackageInfo pi = pm.getPackageInfo(pkg,
                            PackageManager.GET_SIGNING_CERTIFICATES);
                    if (pi.signingInfo != null) {
                        sigs = pi.signingInfo.hasMultipleSigners()
                                ? pi.signingInfo.getApkContentsSigners()
                                : pi.signingInfo.getSigningCertificateHistory();
                    }
                } else {
                    PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
                    sigs = pi.signatures;
                }
                if (sigs != null && sigs.length > 0 && sigs[0] != null) {
                    MessageDigest md = MessageDigest.getInstance("SHA-1");
                    byte[] d = md.digest(sigs[0].toByteArray());
                    StringBuilder sb = new StringBuilder(40);
                    for (byte b : d) sb.append(String.format("%02X", b));
                    v = sb.toString();
                }
            } catch (Exception e) {
                v = "";
            }
            if (v.isEmpty()) {
                // 读不到证书（极少数 ROM）：退化为稳定的本地随机标识
                v = "LOCAL" + randomHex(18);
            }
            certSha1 = v;
            certLoaded = true;
        }
        return certSha1;
    }

    /**
     * 稳定客户端 ID：首次生成后持久化。
     * 作用与"每次请求换设备指纹"相反 —— 让服务端看到的是"同一个 App 客户端"，
     * 而不是成千上万一次性身份，从而降低被判定为爬虫的观感。
     */
    public static String clientId(Context ctx) {
        String id = Prefs.raw(ctx, "client_id", "");
        if (id == null || id.isEmpty()) {
            id = "CM" + certSha1(ctx).substring(0, Math.min(12, certSha1(ctx).length()))
                    + randomHex(10);
            Prefs.putRaw(ctx, "client_id", id);
        }
        return id;
    }

    /** 每次请求的随机 nonce（十六进制），用于防重放 */
    public static String nonce() {
        return randomHex(16);
    }

    /** 毫秒时间戳 */
    public static String timestampMs() {
        return String.valueOf(System.currentTimeMillis());
    }

    private static String randomHex(int len) {
        byte[] b = new byte[len];
        RND.nextBytes(b);
        StringBuilder sb = new StringBuilder(len * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** 认证模式：0 关闭 / 1 基础 / 2 完整 */
    public static int mode(Context ctx) {
        return Prefs.rawInt(ctx, "client_auth_mode", MODE_FULL);
    }

    public static void setMode(Context ctx, int m) {
        Prefs.putRawInt(ctx, "client_auth_mode", m);
    }

    /**
     * 生成签名附加摘要：在 HMAC 覆盖的时间戳之外，把客户端身份与 nonce 一起纳入。
     * 完整模式（MODE_FULL）才启用 —— 因为服务端若按老规则校验签名，
     * 多加字段会导致签名不匹配，所以做成可选。
     */
    public static String signExtra(Context ctx, int mode) {
        if (mode != MODE_FULL) return "";
        return "|" + clientId(ctx) + "|" + nonce();
    }
}
