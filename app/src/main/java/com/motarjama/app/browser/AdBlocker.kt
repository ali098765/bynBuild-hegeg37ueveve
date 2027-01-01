package com.motarjama.app.browser

import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Lightweight on-device ad, tracker, and popup blocker for the built-in browser.
 */
object AdBlocker {
    private val blockedHosts = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "adsense.google.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "exoclick.com",
        "syndication.exoclick.com",
        "adsterra.com",
        "highperformanceformat.com",
        "topcreativeformat.com",
        "profitableratecpm.com",
        "hilltopads.net",
        "trafficjunky.net",
        "juicyads.com",
        "clickadu.com",
        "admaven.com",
        "taboola.com",
        "outbrain.com",
        "mgid.com",
        "revcontent.com",
        "criteo.com",
        "criteo.net",
        "adnxs.com",
        "rubiconproject.com",
        "pubmatic.com",
        "openx.net",
        "scorecardresearch.com",
        "quantserve.com",
        "hotjar.com",
        "yandex.ru",
        "an.yandex.ru",
        "mc.yandex.ru",
        "adsystem.com",
        "amazon-adsystem.com",
        "unityads.unity3d.com",
        "applovin.com",
        "inmobi.com",
        "adcolony.com",
        "vungle.com",
        "onclickalgo.com",
        "acscdn.com",
        "alwingulla.com",
        "d3ward.github.io"
    )

    private val blockedKeywords = listOf(
        "/ads/",
        "/adserver",
        "/pagead/",
        "/popunder",
        "/popup",
        "doubleclick",
        "googlesyndication",
        "adservice",
        "banner_ad",
        "preroll",
        "vast.xml",
        "ima3.js"
    )

    fun shouldBlock(url: String): Boolean {
        val lower = url.lowercase()
        val host = try {
            Uri.parse(lower).host.orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (host.isNotEmpty()) {
            for (blocked in blockedHosts) {
                if (host == blocked || host.endsWith(".$blocked")) {
                    return true
                }
            }
        }
        for (keyword in blockedKeywords) {
            if (lower.contains(keyword)) {
                return true
            }
        }
        return false
    }

    fun emptyResponse(): WebResourceResponse {
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    }

    /**
     * Injected into every page to block popup redirects, hide empty ad boxes,
     * and strip invisible click-jack overlays sitting above video players.
     */
    const val COSMETIC_CLEANUP_JS = """
        (function() {
            if (window.__motarjamaAdBlockApplied) return;
            window.__motarjamaAdBlockApplied = true;
            try {
                window.open = function() { return null; };
            } catch (e) {}

            var style = document.createElement('style');
            style.type = 'text/css';
            style.textContent =
                'iframe[src*="ads"], iframe[src*="doubleclick"], iframe[src*="pop"], ' +
                '.adsbygoogle, [id^="div-gpt-ad"], [class*="ad-banner"], [class*="ad-container"], ' +
                '[class*="popup-overlay"], [id*="ad_overlay"], .ytp-ad-module, .ytp-ad-overlay-container ' +
                '{ display: none !important; visibility: hidden !important; pointer-events: none !important; }';
            (document.head || document.documentElement).appendChild(style);
        })();
    """
}
