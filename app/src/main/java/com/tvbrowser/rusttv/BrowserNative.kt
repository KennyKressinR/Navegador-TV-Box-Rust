package com.tvbrowser.rusttv

object BrowserNative {
    init { System.loadLibrary("tvbrowser_core") }
    external fun nativeShouldBlock(url: String, sourceUrl: String, resourceType: String, method: String): Boolean
    external fun nativeCosmeticBundle(pageUrl: String): String
    external fun nativeReloadFilters(easylist: String, easyprivacy: String, ublock: String, braveUnbreak: String): Boolean
    external fun nativeSetBlocking(enabled: Boolean)
    external fun nativeIsBlockingEnabled(): Boolean
    external fun nativeBlockedCount(): Long
    external fun nativeResetBlockedCount()
    external fun nativeSetSiteBlocking(host: String, enabled: Boolean)
    external fun nativeIsSiteBlockingEnabled(host: String): Boolean
    external fun nativeHistoryAdd(url: String)
    external fun nativeHistoryClear()
    external fun nativeHistoryCount(): Int
    external fun nativeHistoryAt(index: Int): String
}
