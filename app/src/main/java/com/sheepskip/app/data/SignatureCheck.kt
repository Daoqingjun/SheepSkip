package com.sheepskip.app.data

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.security.MessageDigest

/**
 * 安装来源校验：确认当前 APK 是由官方证书签出的，而不是被重新打包分发的改版。
 *
 * 只提高冒充成本，不是防破解手段 —— 改动者可以直接把这段判断一并删掉。
 * 它挡的是「随手拆包改两行就发出去」这类低成本行为，并在日志里留下痕迹。
 *
 * 为什么有两张证书：发布包用 v3.1 分级签名（旧 key → 新 key 的轮换链），
 * 同一个 APK 在不同系统版本上读到的签名者并不相同 ——
 *   Android 13（API 33）及以上：读到新证书；
 *   Android 7.0–12（API 24–32，含鸿蒙 4.x）：读到轮换前的旧证书。
 * 只认其中一张，就会把另一半设备判成「改版」：2026-12-10 的 98 版就是这么翻车的。
 */
object SignatureCheck {

    /**
     * 当前发布证书，keystore/sheepskip-v2.jks（API 33+ 读到的就是它）。
     *
     * 以后旋转签名（换新的 keystore）时必须同步改这里和 [LEGACY_CERT_SHA256]，
     * 否则正版会被判成改版、跳过功能直接停摆。换签名与改这两行是同一件事。
     */
    internal const val CURRENT_CERT_SHA256 =
        "b051516adb0c13b1f8e867dfd87f50fca30c532638962255f5fc0b1d081f8f2a"

    /**
     * 轮换前的旧证书（5919c40e…），v3.1 分级签名在 API 24–32 上给出的就是它。
     *
     * 这张证书的私钥随 Android SDK 公开，所以在这些系统版本上它挡不住有意的伪造 ——
     * 这是分级签名无法避免的代价，不是这段代码的疏漏。
     */
    internal const val LEGACY_CERT_SHA256 =
        "5919c40eb99184be7b65a2be0e9abd19889583163e82bae7d789b4997227eb5b"

    /** apksigner 分级签名的分界点（verify 输出里的 minSdkVersion=33 / 24–32）。 */
    private const val TIER_SPLIT_SDK = 33

    /**
     * 纯判定逻辑，不接触 PackageManager，便于单测锁住。
     *
     * @param current 本机读到的签名者证书指纹
     * @param history 本机读到的签名历史（轮换链），低版本可能只有当前这一张
     */
    internal fun certTrusted(sdkInt: Int, current: Set<String>, history: Set<String>): Boolean =
        if (sdkInt >= TIER_SPLIT_SDK) {
            current.contains(CURRENT_CERT_SHA256) ||
                // 少数 ROM 在 13+ 仍退回分级签名里给低版本的旧证书；
                // 只要轮换链里有新证书，就说明这是官方 lineage，不是随手重签。
                (current.contains(LEGACY_CERT_SHA256) && history.contains(CURRENT_CERT_SHA256))
        } else {
            // 7.0–12 正常只可能读到旧证书；个别机型直接给新证书也放行。
            current.contains(LEGACY_CERT_SHA256) || current.contains(CURRENT_CERT_SHA256)
        }

    fun isOfficial(context: Context): Boolean = try {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signing = info.signingInfo ?: return false
            val current = signing.apkContentsSigners.map { it.sha256Hex() }.toSet()
            val history = signing.signingCertificateHistory?.map { it.sha256Hex() }?.toSet() ?: emptySet()
            certTrusted(Build.VERSION.SDK_INT, current, history)
        } else {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            val current = info.signatures?.map { it.sha256Hex() }?.toSet() ?: emptySet()
            certTrusted(Build.VERSION.SDK_INT, current, emptySet())
        }
    } catch (error: Exception) {
        // 读不到就按不可信处理：宁可少一个跳过功能，也不放行来源不明的包。
        false
    }

    private fun Signature.sha256Hex(): String =
        MessageDigest.getInstance("SHA-256").digest(toByteArray())
            .joinToString("") { "%02x".format(it) }
}
