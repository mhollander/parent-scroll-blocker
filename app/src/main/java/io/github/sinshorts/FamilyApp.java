package io.github.sinshorts;

import android.app.Activity;
import android.app.Application;
import android.content.SharedPreferences;
import android.os.Bundle;

/**
 * Family fork: things that differ from upstream without editing upstream's files.
 * Runs before any screen or the blocking service starts.
 */
public class FamilyApp extends Application implements Application.ActivityLifecycleCallbacks {

    @Override
    public void onCreate() {
        super.onCreate();
        // Upstream allows "videos people send you" unless switched off. Here it is
        // off unless a parent switches it on (which needs the PIN).
        SharedPreferences p = getSharedPreferences(Rules.PREFS, MODE_PRIVATE);
        if (!p.contains(Rules.KEY_SHARED)) p.edit().putBoolean(Rules.KEY_SHARED, false).commit();
        registerActivityLifecycleCallbacks(this);
    }

    /**
     * Leaving the settings screen locks the custom rules and diagnostics again.
     * The exception is diagnostic mode: capturing needs a trip to another app
     * and back, so while it is on the cards stay open (for a limited time).
     */
    @Override
    public void onActivityStopped(Activity a) {
        if (!(a instanceof MainActivity) || a.isChangingConfigurations()) return;
        boolean capturing = getSharedPreferences(Rules.PREFS, MODE_PRIVATE).getBoolean(Rules.KEY_DIAG, false);
        if (!capturing) ParentLock.lockSections();
    }

    @Override
    public void onActivityCreated(Activity a, Bundle state) {
    }

    @Override
    public void onActivityStarted(Activity a) {
    }

    @Override
    public void onActivityResumed(Activity a) {
    }

    @Override
    public void onActivityPaused(Activity a) {
    }

    @Override
    public void onActivitySaveInstanceState(Activity a, Bundle out) {
    }

    @Override
    public void onActivityDestroyed(Activity a) {
    }
}
