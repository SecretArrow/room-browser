package com.roombrowser.engine.webview

import android.webkit.WebView
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The hit-test routing the link context menu is built on.
 *
 * THE BUG THIS LOCKS OUT: the three constants look interchangeable in a
 * `when` and are not. WebView's `hitTestResult.extra` carries the ANCHOR
 * target for SRC_ANCHOR_TYPE but the IMAGE src for IMAGE_TYPE and
 * SRC_IMAGE_ANCHOR_TYPE — a routing that handed every extra to the menu as
 * the "link" opened the picture wherever the user long-pressed a linked
 * picture (the shipped defect).
 */
class WebViewHitTestRoutingTest {

    @Test
    fun `a text link's extra is the anchor target — no resolution needed`() {
        assertThat(WebViewHitTestRouting.kind(WebView.HitTestResult.SRC_ANCHOR_TYPE))
            .isEqualTo(WebViewHitTestRouting.Kind.LINK)
    }

    @Test
    fun `a bare image's extra is the asset itself`() {
        assertThat(WebViewHitTestRouting.kind(WebView.HitTestResult.IMAGE_TYPE))
            .isEqualTo(WebViewHitTestRouting.Kind.IMAGE)
    }

    @Test
    fun `a linked picture's extra is the IMAGE src — the link resolves asynchronously`() {
        assertThat(WebViewHitTestRouting.kind(WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE))
            .isEqualTo(WebViewHitTestRouting.Kind.LINKED_IMAGE)
    }

    @Test
    fun `plain text, editable fields and unknown types pass through — no menu`() {
        assertThat(WebViewHitTestRouting.kind(WebView.HitTestResult.EDIT_TEXT_TYPE))
            .isEqualTo(WebViewHitTestRouting.Kind.PASS)
        assertThat(WebViewHitTestRouting.kind(WebView.HitTestResult.UNKNOWN_TYPE))
            .isEqualTo(WebViewHitTestRouting.Kind.PASS)
        assertThat(WebViewHitTestRouting.kind(-1))
            .isEqualTo(WebViewHitTestRouting.Kind.PASS)
    }

    @Test
    fun `the legacy IMAGE_ANCHOR alias also passes — it never carries a resolvable anchor`() {
        // IMAGE_ANCHOR_TYPE is the pre-SRC variant: WebView reports it with
        // no reliable extra either way, so claiming it would raise a menu on
        // an unresolvable target. PASS is the honest answer.
        assertThat(WebViewHitTestRouting.kind(WebView.HitTestResult.IMAGE_ANCHOR_TYPE))
            .isEqualTo(WebViewHitTestRouting.Kind.PASS)
    }
}
