package io.github.sinshorts;

import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Family fork: looking up views by ID without the checks the {@code id} rule
 * adds (near-full width) — for the {@code idany} rule type and the Snapchat curtain.
 */
final class Nodes {

    private Nodes() {
    }

    /** Every view with that ID that is visible to the user. */
    static List<AccessibilityNodeInfo> visible(AccessibilityNodeInfo root, String pkg, String value) {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        String full = value.contains(":id/") ? value : pkg + ":id/" + value;
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(full);
        if (nodes == null) return out;
        for (AccessibilityNodeInfo n : nodes) {
            if (n != null && n.isVisibleToUser()) out.add(n);
        }
        return out;
    }

    static boolean anyVisible(AccessibilityNodeInfo root, String pkg, String value) {
        return !visible(root, pkg, value).isEmpty();
    }
}
