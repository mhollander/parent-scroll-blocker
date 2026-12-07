package io.github.sinshorts;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Family fork: stands in for {@link PauseActivity} when a parent PIN is set.
 * Same extras, same effect, but the PIN replaces the 30-second wait.
 */
public class ParentLockActivity extends Activity {

    private AlertDialog dialog;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        L.init(this);
        Ui ui = new Ui(this);
        final String key = getIntent().getStringExtra(PauseActivity.EXTRA_KEY);
        final boolean value = getIntent().getBooleanExtra(PauseActivity.EXTRA_VALUE, false);
        String label = getIntent().getStringExtra(PauseActivity.EXTRA_LABEL);
        final int minutes = Pause.minutes(this);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        ui.edgeToEdge(page, page, ui.dp(28), ui.dp(56), ui.dp(28), ui.dp(28));
        setContentView(page);

        TextView eyebrow = ui.text("SIN SHORTS", 12, ui.accent, true);
        eyebrow.setLetterSpacing(0.1f);
        page.addView(eyebrow);
        TextView title = ui.text(L.t("Ask a parent", "Pídeselo a un adulto"), 28, ui.fg, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, ui.dp(10), 0, ui.dp(10));
        page.addView(title);

        String what = key == null
                ? L.t("Pause blocking for " + minutes + " minutes", "Pausar el bloqueo " + minutes + " minutos")
                : value
                ? L.t("Turn on “" + label + "”", "Activar «" + label + "»")
                : L.t("Turn off “" + label + "”", "Desactivar «" + label + "»");
        TextView body = ui.text(what + L.t(": this needs the parent PIN.", ": hace falta el PIN de los padres."), 16, ui.fgMuted, false);
        body.setGravity(Gravity.CENTER);
        page.addView(body);

        dialog = ParentLock.ask(this, what + ".", new ParentLock.Callback() {
            @Override
            public void onUnlocked() {
                if (key == null) {
                    Pause.start(ParentLockActivity.this, minutes);
                } else {
                    getSharedPreferences(Rules.PREFS, MODE_PRIVATE).edit().putBoolean(key, value).apply();
                }
                setResult(RESULT_OK);
                finish();
            }

            @Override
            public void onCancelled() {
                if (!isChangingConfigurations() && !isFinishing()) finish();
            }
        });
    }

    @Override
    protected void onDestroy() {
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        super.onDestroy();
    }
}
