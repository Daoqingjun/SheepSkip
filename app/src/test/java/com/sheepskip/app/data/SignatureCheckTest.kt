package com.sheepskip.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 安装来源校验的判定矩阵。
 *
 * 2026-12-10 的 98 版只认新证书，Android 7–12（含鸿蒙 4.x）读到的是分级签名里
 * 的旧证书，于是整批用户被自己的应用判成「非官方」。这里把那次的形状钉住。
 */
class SignatureCheckTest {

    private val current = SignatureCheck.CURRENT_CERT_SHA256
    private val legacy = SignatureCheck.LEGACY_CERT_SHA256
    private val attacker = "deadbeef".repeat(8)

    @Test fun android13AndAboveAcceptsCurrentCert() {
        assertTrue(SignatureCheck.certTrusted(35, setOf(current), setOf(current, legacy)))
        assertTrue(SignatureCheck.certTrusted(33, setOf(current), emptySet()))
    }

    @Test fun android7To12AcceptsLegacyCert() {
        // 98 版误判的那条路径：鸿蒙 4.3 是 Android 12（API 31），读到的是旧证书。
        assertTrue(SignatureCheck.certTrusted(31, setOf(legacy), setOf(legacy)))
        assertTrue(SignatureCheck.certTrusted(24, setOf(legacy), emptySet()))
    }

    @Test fun reSignedPackageIsRejectedOnEveryTier() {
        assertFalse(SignatureCheck.certTrusted(35, setOf(attacker), setOf(attacker)))
        assertFalse(SignatureCheck.certTrusted(31, setOf(attacker), emptySet()))
    }

    @Test fun legacyCertWithoutLineageIsNotEnoughOnAndroid13() {
        // 旧 key 的私钥是公开的：13+ 上只认轮换链，不认「看起来像旧证书」。
        assertFalse(SignatureCheck.certTrusted(35, setOf(legacy), setOf(legacy)))
    }

    @Test fun romFallingBackToLegacyCertStillPassesWithLineage() {
        // 少数 13+ ROM 退回旧证书，但轮换链里带着新证书，属于官方 lineage。
        assertTrue(SignatureCheck.certTrusted(35, setOf(legacy), setOf(legacy, current)))
    }
}
