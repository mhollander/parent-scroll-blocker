package io.github.sinshorts;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

/**
 * Family fork: where the curtain over Snapchat's Discover grid goes.
 *
 * On the Stories tab the friends' stories sit in a row at the top and the
 * Discover tiles fill the rest. The curtain covers from the "Discover" heading
 * down to the navigation bar, and follows the grid as the page scrolls.
 */
final class SnapCurtain {

    static final String PKG = "com.snapchat.android";

    private static final String[] NAV = {
            "ngs_map_icon_container", "ngs_chat_icon_container", "ngs_camera_icon_container",
            "ngs_community_icon_container", "ngs_spotlight_icon_container",
    };
    private static final String[] HEADER = {"neon_header_avatar", "hova_header_search_icon"};
    /** The section heading has no view ID, only its text. */
    private static final String[] HEADINGS = {"Discover", "Descubrir", "Descubre"};

    private SnapCurtain() {
    }

    /**
     * The screen area to cover, or null if there is nothing to cover (another
     * tab, or a story or Spotlight video is open).
     *
     * @param headingRoom space to leave above the first tile for the heading when it can't be found
     */
    static Rect area(AccessibilityNodeInfo root, int headingRoom) {
        // Any full-screen viewer: never cover it
        if (Nodes.anyVisible(root, PKG, "opera_viewer")) return null;
        List<AccessibilityNodeInfo> tiles = Nodes.visible(root, PKG, "df_large_story");
        if (tiles.isEmpty()) return null;

        Rect win = bounds(root);
        int firstTile = Integer.MAX_VALUE;
        for (AccessibilityNodeInfo t : tiles) firstTile = Math.min(firstTile, bounds(t).top);

        int bottom = win.bottom;
        for (String id : NAV) {
            for (AccessibilityNodeInfo n : Nodes.visible(root, PKG, id)) {
                int t = bounds(n).top;
                if (t > win.top) bottom = Math.min(bottom, t);
            }
        }

        int top = headingTop(root, firstTile);
        if (top == Integer.MIN_VALUE) top = firstTile - headingRoom;

        // Never over the header row or the friends' stories
        for (String id : HEADER) {
            for (AccessibilityNodeInfo n : Nodes.visible(root, PKG, id)) top = Math.max(top, bounds(n).bottom);
        }
        for (AccessibilityNodeInfo n : Nodes.visible(root, PKG, "friend_card_frame")) {
            Rect b = bounds(n);
            if (b.top < firstTile) top = Math.max(top, Math.min(b.bottom, firstTile));
        }
        top = Math.max(top, win.top);
        if (bottom <= top) return null;
        return new Rect(win.left, top, win.right, bottom);
    }

    /** Top of the visible "Discover" heading just above the first tile, or MIN_VALUE. */
    private static int headingTop(AccessibilityNodeInfo root, int firstTile) {
        int best = Integer.MIN_VALUE;
        for (String label : HEADINGS) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(label);
            if (nodes == null) continue;
            for (AccessibilityNodeInfo n : nodes) {
                if (n == null || !n.isVisibleToUser()) continue;
                CharSequence text = n.getText();
                if (text == null || !label.equalsIgnoreCase(text.toString().trim())) continue;
                Rect b = bounds(n);
                if (b.top < firstTile && b.top > best) best = b.top;
            }
        }
        return best;
    }

    private static Rect bounds(AccessibilityNodeInfo n) {
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        return r;
    }
}
