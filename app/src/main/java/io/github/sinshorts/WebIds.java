package io.github.sinshorts;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Family fork: the {@code webid} rule type, for short-video players inside a web
 * page (for example a YouTube Short opened from Google search, which plays in a
 * Chrome custom tab whose address bar only shows "m.youtube.com").
 *
 * Elements of a web page report their HTML id without the app's "package:id/"
 * prefix, and the system's find-by-id doesn't see them, so the page has to be
 * walked. To keep that cheap the rule names a site, {@code webid:ID@SITE}, and
 * the walk only happens while the address bar shows that site.
 */
final class WebIds {

    private static final int MAX_NODES = 1500;

    private WebIds() {
    }

    /**
     * @param url  the text of the browser's address bar ("" if there is none)
     * @param spec "html-id" or "html-id@site"
     */
    static boolean matches(AccessibilityNodeInfo root, String url, String spec) {
        int at = spec.indexOf('@');
        String id = at < 0 ? spec : spec.substring(0, at);
        if (at >= 0) {
            String site = spec.substring(at + 1).toLowerCase(Locale.ROOT);
            if (url == null || !url.toLowerCase(Locale.ROOT).contains(site)) return false;
        }
        if (id.length() == 0) return false;

        Rect window = new Rect(), box = new Rect();
        root.getBoundsInScreen(window);
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<AccessibilityNodeInfo>();
        queue.add(root);
        int seen = 0;
        while (!queue.isEmpty() && seen < MAX_NODES) {
            AccessibilityNodeInfo n = queue.poll();
            seen++;
            if (id.equals(n.getViewIdResourceName()) && n.isVisibleToUser()) {
                // Same idea as for app views: ignore a sliver peeking in from the edge
                n.getBoundsInScreen(box);
                if (window.width() <= 0 || box.width() >= window.width() * 0.6f) return true;
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) queue.add(c);
            }
        }
        return false;
    }
}
