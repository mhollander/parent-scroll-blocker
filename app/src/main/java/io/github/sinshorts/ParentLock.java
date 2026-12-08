package io.github.sinshorts;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.util.Base64;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Family fork: a parent PIN in front of everything that loosens the block
 * (pausing, switching a category off, custom rules, diagnostic mode).
 *
 * There is always a PIN. Until a parent chooses one, and again after the app's
 * data is cleared, it is {@link #DEFAULT_PIN}, so wiping the app doesn't open
 * the settings. A chosen PIN is stored only as a salted PBKDF2 hash. Wrong
 * tries lock the prompt for a growing time. A forgotten PIN is reset by
 * clearing the app's data in Android settings, which brings back the default
 * PIN and puts every setting back to "blocking on".
 */
public final class ParentLock {

    public static final int MIN_DIGITS = 6;
    public static final int MAX_DIGITS = 12;
    /**
     * The PIN on a fresh install or after the app's data is cleared. It is public
     * (it's in this repository), so it only keeps out someone who hasn't read the
     * source: change it in the app.
     */
    public static final String DEFAULT_PIN = "8675309";

    private static final String PREFS = "sinshorts_lock";
    private static final String KEY_SALT = "salt";
    private static final String KEY_HASH = "hash";
    private static final String KEY_ITER = "iter";
    private static final String KEY_FAILS = "fails";
    private static final String KEY_LOCK_START = "lock_start";   // elapsedRealtime when the lockout began
    private static final String KEY_LOCK_MS = "lock_ms";         // how long it lasts

    private static final int ITERATIONS = 120_000;
    private static final int FREE_TRIES = 4;
    /** Lockout after the 5th, 6th, 7th, 8th and every later wrong try in a row. */
    private static final long[] LOCK_STEPS_MS = {30_000L, 60_000L, 5 * 60_000L, 15 * 60_000L, 60 * 60_000L};
    /** The longest the custom rules and diagnostics stay open after the PIN is entered (see FamilyApp for when they close sooner). */
    private static final long SECTION_GRACE_MS = 10 * 60_000L;

    private static long sectionsOpenUntil;   // elapsedRealtime; forgotten when the process dies

    /** What happens after the PIN prompt. */
    public interface Callback {
        void onUnlocked();

        void onCancelled();
    }

    private ParentLock() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** True once a parent has chosen a PIN; false while the default one applies. */
    public static boolean hasOwnPin(Context c) {
        return prefs(c).contains(KEY_HASH);
    }

    /** The screen that loosening actions go through: the PIN prompt, in place of upstream's 30-second wait. */
    public static Class<?> gate(Context c) {
        return ParentLockActivity.class;
    }

    /** Upstream's hint under the pause button talks about the 30-second wait; say what applies here. */
    public static void describePause(TextView hint) {
        hint.setText(L.t("Blocking can’t be turned off, only paused. It comes back on by itself, and pausing needs the parent PIN.",
                "El bloqueo no se apaga, solo se pausa. Vuelve solo, y pausarlo requiere el PIN de los padres."));
    }

    // ---------------------------------------------------------------- hash

    private static byte[] hash(String pin, byte[] salt, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec(pin.toCharArray(), salt, iterations, 256);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 is not available on this device", e);
        }
    }

    static boolean validFormat(String pin) {
        if (pin == null || pin.length() < MIN_DIGITS || pin.length() > MAX_DIGITS) return false;
        for (int i = 0; i < pin.length(); i++) {
            char ch = pin.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    /** Slow (PBKDF2): call it off the main thread. */
    static void store(Context c, String pin) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        prefs(c).edit()
                .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(KEY_HASH, Base64.encodeToString(hash(pin, salt, ITERATIONS), Base64.NO_WRAP))
                .putInt(KEY_ITER, ITERATIONS)
                .remove(KEY_FAILS).remove(KEY_LOCK_START).remove(KEY_LOCK_MS)
                .commit();
    }

    /** Slow (PBKDF2): call it off the main thread. */
    private static boolean matches(Context c, String pin) {
        SharedPreferences p = prefs(c);
        String salt = p.getString(KEY_SALT, null), stored = p.getString(KEY_HASH, null);
        if (salt == null || stored == null) {
            return MessageDigest.isEqual(pin.getBytes(), DEFAULT_PIN.getBytes());
        }
        byte[] got = hash(pin, Base64.decode(salt, Base64.NO_WRAP), p.getInt(KEY_ITER, ITERATIONS));
        return MessageDigest.isEqual(got, Base64.decode(stored, Base64.NO_WRAP));
    }

    // ------------------------------------------------------------- lockout

    /**
     * Milliseconds until the PIN can be tried again. Counted on the time since
     * boot, so changing the phone's clock doesn't shorten it; after a reboot the
     * lockout simply starts over.
     */
    static long lockedForMs(Context c) {
        SharedPreferences p = prefs(c);
        long length = p.getLong(KEY_LOCK_MS, 0);
        if (length <= 0) return 0;
        long now = SystemClock.elapsedRealtime(), start = p.getLong(KEY_LOCK_START, 0);
        if (now < start) {
            p.edit().putLong(KEY_LOCK_START, now).commit();
            return length;
        }
        return Math.max(0, length - (now - start));
    }

    /** Counts a try before it is checked, so killing the app mid-check doesn't give a free one. */
    private static void countTry(Context c) {
        SharedPreferences p = prefs(c);
        int fails = p.getInt(KEY_FAILS, 0) + 1;
        SharedPreferences.Editor e = p.edit().putInt(KEY_FAILS, fails);
        if (fails > FREE_TRIES) {
            int step = Math.min(fails - FREE_TRIES - 1, LOCK_STEPS_MS.length - 1);
            e.putLong(KEY_LOCK_START, SystemClock.elapsedRealtime()).putLong(KEY_LOCK_MS, LOCK_STEPS_MS[step]);
        }
        e.commit();
    }

    private static void clearTries(Context c) {
        prefs(c).edit().remove(KEY_FAILS).remove(KEY_LOCK_START).remove(KEY_LOCK_MS).commit();
    }

    private static String waitText(long ms) {
        long secs = (ms + 999) / 1000;
        String t = secs >= 60 ? ((secs + 59) / 60) + " min" : secs + " s";
        return L.t("Too many wrong tries. Try again in " + t + ".", "Demasiados intentos fallidos. Prueba otra vez en " + t + ".");
    }

    // ------------------------------------------------------------- prompts

    private static EditText pinField(Context c, String hint) {
        EditText e = new EditText(c);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_DIGITS)});
        e.setHint(hint);
        return e;
    }

    private static LinearLayout dialogBody(Context c, String message) {
        float d = c.getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Math.round(24 * d), Math.round(8 * d), Math.round(24 * d), 0);
        if (message != null) {
            TextView m = new TextView(c);
            m.setText(message);
            m.setTextSize(15);
            box.addView(m);
        }
        return box;
    }

    private static TextView errorLine(Context c) {
        TextView t = new TextView(c);
        t.setTextSize(13);
        t.setTextColor(0xFFC86F1A);
        return t;
    }

    private static void showWithKeyboard(AlertDialog dialog, EditText focus) {
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        dialog.show();
        focus.requestFocus();
    }

    /**
     * Asks for the PIN. Returns the dialog so the caller can dismiss it when its
     * screen goes away.
     */
    public static AlertDialog ask(final Activity a, String message, final Callback cb) {
        AlertDialog.Builder b = new AlertDialog.Builder(a);
        final Context dc = b.getContext();
        LinearLayout box = dialogBody(dc, message);
        final EditText field = pinField(dc, L.t("Parent PIN", "PIN de los padres"));
        final TextView error = errorLine(dc);
        box.addView(field);
        box.addView(error);
        final boolean[] ok = {false};
        final AlertDialog dialog = b.setTitle(L.t("Parent PIN", "PIN de los padres"))
                .setView(box)
                .setPositiveButton(L.t("Unlock", "Desbloquear"), null)
                .setNegativeButton(L.t("Cancel", "Cancelar"), null)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (!ok[0]) cb.onCancelled();
            }
        });
        showWithKeyboard(dialog, field);
        long locked = lockedForMs(a);
        if (locked > 0) error.setText(waitText(locked));

        final Handler main = new Handler(Looper.getMainLooper());
        final Button go = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        go.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                long wait = lockedForMs(a);
                if (wait > 0) {
                    error.setText(waitText(wait));
                    return;
                }
                final String pin = field.getText().toString();
                if (pin.length() == 0) return;
                go.setEnabled(false);
                field.setEnabled(false);
                final Context app = a.getApplicationContext();
                countTry(app);
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final boolean right = matches(app, pin);
                        if (right) clearTries(app);
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!dialog.isShowing()) return;
                                if (right) {
                                    ok[0] = true;
                                    dialog.dismiss();
                                    cb.onUnlocked();
                                    return;
                                }
                                go.setEnabled(true);
                                field.setEnabled(true);
                                field.setText("");
                                field.requestFocus();
                                long w = lockedForMs(app);
                                error.setText(w > 0 ? waitText(w) : L.t("Wrong PIN.", "PIN incorrecto."));
                            }
                        });
                    }
                }).start();
            }
        });
        return dialog;
    }

    /** Asks twice for a new PIN and stores it. */
    private static void askNew(final Activity a, final Runnable done) {
        AlertDialog.Builder b = new AlertDialog.Builder(a);
        final Context dc = b.getContext();
        LinearLayout box = dialogBody(dc, L.t(
                "Choose a PIN of at least " + MIN_DIGITS + " digits. Keep it to yourself. If you forget it, "
                        + "clearing this app’s data in Android settings brings back the default PIN.",
                "Elige un PIN de al menos " + MIN_DIGITS + " dígitos y no lo compartas. Si lo olvidas, "
                        + "borrar los datos de esta app en los ajustes de Android recupera el PIN por defecto."));
        final EditText first = pinField(dc, L.t("New PIN", "PIN nuevo"));
        final EditText second = pinField(dc, L.t("Repeat the PIN", "Repite el PIN"));
        final TextView error = errorLine(dc);
        box.addView(first);
        box.addView(second);
        box.addView(error);
        final AlertDialog dialog = b.setTitle(L.t("New parent PIN", "PIN nuevo de los padres"))
                .setView(box)
                .setPositiveButton(L.t("Save", "Guardar"), null)
                .setNegativeButton(L.t("Cancel", "Cancelar"), null)
                .create();
        showWithKeyboard(dialog, first);
        final Handler main = new Handler(Looper.getMainLooper());
        final Button save = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final String pin = first.getText().toString();
                if (!validFormat(pin)) {
                    error.setText(L.t("Use " + MIN_DIGITS + " to " + MAX_DIGITS + " digits.",
                            "Usa entre " + MIN_DIGITS + " y " + MAX_DIGITS + " dígitos."));
                    return;
                }
                if (DEFAULT_PIN.equals(pin)) {
                    error.setText(L.t("That’s the default PIN. Choose another one.", "Ese es el PIN por defecto. Elige otro."));
                    return;
                }
                if (!pin.equals(second.getText().toString())) {
                    error.setText(L.t("The two PINs don’t match.", "Los dos PIN no coinciden."));
                    return;
                }
                save.setEnabled(false);
                final Context app = a.getApplicationContext();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        store(app, pin);
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                if (dialog.isShowing()) dialog.dismiss();
                                done.run();
                            }
                        });
                    }
                }).start();
            }
        });
    }

    // ------------------------------------------------------- main screen

    static void lockSections() {
        sectionsOpenUntil = 0;
    }

    private static boolean sectionsOpen() {
        return SystemClock.elapsedRealtime() < sectionsOpenUntil;
    }

    /**
     * Hides what is inside a settings card until the PIN is entered. It locks
     * again when the settings screen is left; while diagnostic mode is on (which
     * needs a trip to another app and back) it stays open for a few minutes instead.
     */
    public static void guard(final Activity a, final Ui ui, final LinearLayout card) {
        final int n = card.getChildCount();
        final View[] content = new View[n];
        final int[] visibility = new int[n];
        for (int i = 0; i < n; i++) {
            content[i] = card.getChildAt(i);
            visibility[i] = content[i].getVisibility();
        }
        final TextView note = ui.text(L.t("Locked with the parent PIN.", "Bloqueado con el PIN de los padres."), 14, ui.fgMuted, false);
        final Button unlock = ui.button(L.t("Unlock", "Desbloquear"));
        card.addView(note);
        card.addView(unlock);
        final Runnable apply = new Runnable() {
            @Override
            public void run() {
                boolean open = sectionsOpen();
                for (int i = 0; i < n; i++) content[i].setVisibility(open ? visibility[i] : View.GONE);
                note.setVisibility(open ? View.GONE : View.VISIBLE);
                unlock.setVisibility(open ? View.GONE : View.VISIBLE);
            }
        };
        apply.run();
        unlock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ask(a, null, new Callback() {
                    @Override
                    public void onUnlocked() {
                        // The other guarded cards follow when the window gets its focus back
                        sectionsOpenUntil = SystemClock.elapsedRealtime() + SECTION_GRACE_MS;
                        apply.run();
                    }

                    @Override
                    public void onCancelled() {
                    }
                });
            }
        });
        card.getViewTreeObserver().addOnWindowFocusChangeListener(new ViewTreeObserver.OnWindowFocusChangeListener() {
            @Override
            public void onWindowFocusChanged(boolean focused) {
                if (focused) apply.run();
            }
        });
    }

    /** The "Parent lock" card on the main screen: change the PIN, lock the guarded cards. */
    public static void addSection(final Activity a, final Ui ui, LinearLayout page) {
        TextView head = ui.text(L.t("Parent lock", "Bloqueo parental").toUpperCase(java.util.Locale.getDefault()), 12, ui.accent, true);
        head.setLetterSpacing(0.08f);
        head.setPadding(ui.dp(4), ui.dp(14), 0, ui.dp(8));
        page.addView(head);
        LinearLayout card = ui.card(page);
        final Runnable rebuild = new Runnable() {
            @Override
            public void run() {
                a.recreate();
            }
        };
        boolean own = hasOwnPin(a);
        card.addView(ui.text(own
                ? L.t("Pausing, switching a category off, custom rules and diagnostic mode ask for your PIN. "
                        + "It can’t stop someone from turning off the accessibility service or uninstalling the app.",
                "Pausar, desactivar una categoría, las reglas personalizadas y el modo diagnóstico piden tu PIN. "
                        + "No puede impedir que alguien desactive el servicio de accesibilidad o desinstale la app.")
                : L.t("Still on the default PIN, which anyone can look up. Change it now.",
                "Sigue el PIN por defecto, que cualquiera puede buscar. Cámbialo ahora."),
                14, own ? ui.fgMuted : ui.warn, false));
        Button change = ui.button(L.t("Change PIN", "Cambiar PIN"));
        card.addView(change);
        change.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ask(a, L.t("Enter the current PIN.", "Introduce el PIN actual."), new Callback() {
                    @Override
                    public void onUnlocked() {
                        askNew(a, rebuild);
                    }

                    @Override
                    public void onCancelled() {
                    }
                });
            }
        });
        {
            Button lock = ui.button(L.t("Lock custom rules and diagnostics now", "Bloquear ya las reglas y el diagnóstico"));
            lock.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    lockSections();
                    rebuild.run();
                }
            });
            card.addView(lock);
        }
    }
}
