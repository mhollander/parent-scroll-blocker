package io.github.sinshorts;

import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Family fork: looking up views by ID without the checks the {@code id} rule
 * adds (near-full width) — for the {@code idany} rule type and the Snapchat curtain.
 */
final class Nodes {

    /** Nested IDs can sit deep in the screen; views that aren't visible are not descended into. */
    private static final int MAX_WALK = 1200;

    private Nodes() {
    }

    /** Every view with that ID that is visible to the user. */
    static List<AccessibilityNodeInfo> visible(AccessibilityNodeInfo root, String pkg, String value) {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        String full = value.contains(":id/") ? value : pkg + ":id/" + value;
        collect(root.findAccessibilityNodeInfosByViewId(full), out);
        // Some IDs are nested ("parent/child") and the system lookup may not return
        // them. Then: look inside the parent if it can be found, else walk the screen.
        int slash = value.indexOf('/');
        if (out.isEmpty() && slash > 0 && !value.contains(":id/")) {
            String suffix = ":id/" + value;
            List<AccessibilityNodeInfo> parents = root.findAccessibilityNodeInfosByViewId(pkg + ":id/" + value.substring(0, slash));
            if (parents != null && !parents.isEmpty()) {
                for (AccessibilityNodeInfo p : parents) if (p != null) walk(p, suffix, out);
            } else {
                walk(root, suffix, out);
            }
        }
        return out;
    }

    static boolean anyVisible(AccessibilityNodeInfo root, String pkg, String value) {
        return !visible(root, pkg, value).isEmpty();
    }

    private static void collect(List<AccessibilityNodeInfo> nodes, List<AccessibilityNodeInfo> out) {
        if (nodes == null) return;
        for (AccessibilityNodeInfo n : nodes) {
            if (n != null && n.isVisibleToUser()) out.add(n);
        }
    }

    private static void walk(AccessibilityNodeInfo from, String idSuffix, List<AccessibilityNodeInfo> out) {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<AccessibilityNodeInfo>();
        queue.add(from);
        int seen = 0;
        while (!queue.isEmpty() && seen < MAX_WALK) {
            AccessibilityNodeInfo n = queue.poll();
            seen++;
            String id = n.getViewIdResourceName();
            boolean shown = n.isVisibleToUser();
            if (shown && id != null && id.endsWith(idSuffix)) out.add(n);
            if (!shown && n != from) continue;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) queue.add(c);
            }
        }
    }
}
