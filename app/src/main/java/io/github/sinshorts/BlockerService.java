package io.github.sinshorts;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Servicio de accesibilidad que vigila las apps configuradas y, cuando reconoce
 * una sección de vídeos cortos, pulsa "Atrás" por ti. Si la app insiste en volver
 * a mostrarla, te manda a la pantalla de inicio.
 *
 * En Instagram además puede tapar el feed de inicio (sugerencias sin fin) y
 * Explorar con una «cortina», dejando libres historias, mensajes y búsqueda.
 */
public class BlockerService extends AccessibilityService
        implements SharedPreferences.OnSharedPreferenceChangeListener, Curtain.Actions {

    private static final long SCAN_DELAY_STATE = 120;    // ms tras cambiar de pantalla
    private static final long SCAN_DELAY_CONTENT = 300;  // ms de margen mientras hay cambios
    private static final long ACTION_COOLDOWN = 700;     // ms mínimos entre dos "Atrás"
    private static final long RETRY_WINDOW = 4000;       // ventana para contar reintentos
    private static final int BACKS_BEFORE_HOME = 3;
    private static final long DIAG_INTERVAL = 1000;
    private static final int DIAG_MAX_NODES = 2500;

    private static final String IG = Rules.INSTAGRAM;
    private static final String IG_ID = IG + ":id/";

    /** Cómo se llama el feed de seguidos en el menú del logo, según el idioma. */
    private static final String[] FOLLOWING_LABELS = {
            "Siguiendo", "Following", "Seguindo", "Abonnements", "Gefolgt", "Seguiti", "Persone che segui", "Volgend",
    };

    /** La otra opción del mismo menú: si se ve junto a «Siguiendo», el menú está abierto. */
    private static final String[] FAVORITES_LABELS = {
            "Favoritos", "Favorites", "Favoris", "Favoriten", "Preferiti", "Favorieten",
    };

    private static final String[] URL_BAR_IDS = {
            "url_bar",                          // Chrome, Brave, Edge
            "mozac_browser_toolbar_url_view",   // Firefox
            "omnibarTextInput",                 // DuckDuckGo
            "location_bar_edit_text",
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private Curtain curtain;
    private Notice notice;

    private volatile List<Rules.Rule> rules;
    private volatile Set<String> watched = new HashSet<String>();
    private volatile boolean enabled, toast, diag, igFollowing, igExplore, allowShared;
    private volatile boolean snapCurtain, snapStoriesTab;   // family fork: Snapchat Discover curtain
    private static final String SNAP = SnapCurtain.PKG;
    private String curtainOwner = IG;                       // the app the curtain is over
    private volatile long pausedUntil;      // pausa temporal (hora del reloj, ms)

    // --- Vídeos que te mandan: se permite ese, y solo ese
    private static final long SHARED_ENTRY_WINDOW = 4000; // abrir desde otra app: hasta 4 s
    private static final long SHARED_GRACE = 1200;        // primeros ms: los desplazamientos no cuentan
    private String prevFgPkg = "";
    private long fgEnteredAt;
    private boolean igLastScreenWasChat;
    private String passPkg;
    private String passUrl;
    private long passGrantedAt;
    private boolean passRevoked;

    /** Fin de la pausa: el bloqueo vuelve solo. */
    private final Runnable pauseOver = new Runnable() {
        @Override
        public void run() {
            if (active() && watched.contains(foregroundPkg)) {
                notice.show(L.t("Sin Shorts: blocking is back on", "Sin Shorts: el bloqueo vuelve a estar activo"), 2200);
                scan();
            }
        }
    };

    private boolean scanPending;
    private long lastAction, retryStart;
    private int retries;
    private long curtainPausedUntil;


    private long lastDiag;
    private final Set<String> ignoredForDiag = new HashSet<String>();
    private final Set<String> launcherPkgs = new HashSet<String>();

    /** Al volver a Instagram, esperar a que acabe su animación de apertura antes de tapar. */
    private static final long ENTER_ANIMATION = 330;
    private long igEnteredAt;
    private String foregroundPkg = "";
    private long lastAnchorFix;
    private int anchorSteps;
    private long overlaysFrozenUntil;
    private int trayMarkX = Integer.MIN_VALUE; // posición de la primera historia al tocar la fila
    private int restHeaderTop = -1;          // posición de la cabecera con el feed arriba del todo
    private long lastScrollScan;
    private boolean sawScrollSinceTouch;     // tras tocar la fila de historias, ¿empezaste a deslizar?
    private static final long STORY_GUESS = 180, WATCHDOG = 1500;

    /** Tocaste fuera de la cortina y no deslizaste: era un toque en una historia. */
    private final Runnable storyGuess = new Runnable() {
        @Override
        public void run() {
            if (sawScrollSinceTouch || curtain.mode() != Curtain.HOME_FEED) return;
            // ¿Se ha movido la fila de historias desde que pusiste el dedo? Entonces es un deslizamiento
            int now = trayMark();
            if (trayMarkX != Integer.MIN_VALUE && now != Integer.MIN_VALUE && Math.abs(now - trayMarkX) > dp(4)) return;
            pauseCurtain(700);
        }
    };

    /** Mientras Instagram está delante, comprobar de vez en cuando que la cortina sigue donde debe. */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!IG.equals(foregroundPkg) || !active()) return;
            if (curtain.mode() == Curtain.NONE && SystemClock.uptimeMillis() >= curtainPausedUntil) scan();
            handler.postDelayed(this, WATCHDOG);
        }
    };

    /** Tras un toque fuera de la cortina: vigilar Instagram muy seguido durante un instante. */
    private static final long OUTSIDE_WATCH = 700, OUTSIDE_TICK = 50;
    private long outsideWatchUntil;
    private final Runnable outsideTick = new Runnable() {
        @Override
        public void run() {
            outsideCheck();
        }
    };

    /** Tras un cambio en Instagram, volver a mirar unas veces aunque no lleguen más eventos. */
    private int settleRuns;
    private final Runnable settleTask = new Runnable() {
        @Override
        public void run() {
            scan();
        }
    };

    private final Runnable scanTask = new Runnable() {
        @Override
        public void run() {
            scanPending = false;
            scan();
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        prefs = getSharedPreferences(Rules.PREFS, MODE_PRIVATE);
        prefs.registerOnSharedPreferenceChangeListener(this);
        curtain = new Curtain(this, this);
        notice = new Notice(this);
        reload();

        ignoredForDiag.add(getPackageName());
        ignoredForDiag.add("com.android.systemui");
        ignoredForDiag.add("com.android.settings");
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            for (ResolveInfo ri : getPackageManager().queryIntentActivities(home, 0)) {
                ignoredForDiag.add(ri.activityInfo.packageName);
                launcherPkgs.add(ri.activityInfo.packageName);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (Rules.KEY_COUNT.equals(key) || Rules.KEY_TOTAL.equals(key) || Rules.KEY_COUNT_DAY.equals(key)) {
            return;
        }
        reload();
    }

    private void reload() {
        L.init(this);
        List<Rules.Rule> r = Rules.load(prefs);
        Set<String> pk = new HashSet<String>();
        for (Rules.Rule rule : r) pk.addAll(rule.packages);
        igFollowing = prefs.getBoolean(Rules.KEY_IG_FOLLOWING, true);
        igExplore = prefs.getBoolean(Rules.KEY_IG_EXPLORE, true);
        if (igFollowing || igExplore) pk.add(IG);
        snapStoriesTab = prefs.getBoolean(Rules.KEY_SNAP_STORIES_TAB, false);
        snapCurtain = prefs.getBoolean(Rules.KEY_SNAP_CURTAIN, false);
        if (snapCurtain) pk.add(SNAP);
        rules = r;
        watched = pk;
        enabled = prefs.getBoolean(Rules.KEY_ENABLED, true);
        pausedUntil = prefs.getLong(Pause.KEY_UNTIL, 0);
        allowShared = prefs.getBoolean(Rules.KEY_SHARED, true);
        handler.removeCallbacks(pauseOver);
        long left = pausedUntil - System.currentTimeMillis();
        if (left > 0) handler.postDelayed(pauseOver, left + 200);
        toast = prefs.getBoolean(Rules.KEY_TOAST, true);
        diag = prefs.getBoolean(Rules.KEY_DIAG, false);
        if (curtain != null && (!active() || (!igFollowing && !igExplore && !snapCurtain))) curtain.hide();
    }

    /** Bloqueo en marcha: no está en pausa. */
    private boolean active() {
        return enabled && System.currentTimeMillis() >= pausedUntil;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        // La lista de ventanas cambió: si aparece el escritorio (gesto de salir), quitar la cortina ya
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (curtain != null && curtain.mode() != Curtain.NONE && launcherVisible()) curtain.hide();
            return;
        }
        if (event.getPackageName() == null) return;
        String pkg = event.getPackageName().toString();

        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !isTransient(pkg)
                && !pkg.equals(foregroundPkg)) {
            prevFgPkg = foregroundPkg;
            fgEnteredAt = SystemClock.uptimeMillis();
            if (passPkg != null && !passPkg.equals(pkg)) passPkg = null; // saliste: se acabó el permiso
            if (!pkg.equals(IG)) igLastScreenWasChat = false;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !isTransient(pkg)) {
            if (pkg.equals(IG) && !IG.equals(foregroundPkg)) {
                igEnteredAt = SystemClock.uptimeMillis();
                handler.removeCallbacks(watchdog);
                handler.postDelayed(watchdog, WATCHDOG);
            }
            if (!pkg.equals(IG)) restHeaderTop = -1;
            foregroundPkg = pkg;
        }

        // Si cambias a otra app, quitar la cortina. Las notificaciones emergentes y el teclado
        // no cuentan (por eso desaparecía estando quieto); bajar la persiana de notificaciones
        // empieza con un toque fuera de la cortina, que ya la retira
        if (curtain != null && curtain.mode() != Curtain.NONE
                && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && !pkg.equals(curtainOwner) && !isTransient(pkg)) {
            curtain.hide();
        }

        if (diag && !ignoredForDiag.contains(pkg)) {
            long now = SystemClock.uptimeMillis();
            if (now - lastDiag > DIAG_INTERVAL) {
                lastDiag = now;
                captureDiagnostics();
            }
        }

        if (!active() || !watched.contains(pkg)) return;

        // Vídeo compartido: deslizar al siguiente acaba el permiso
        if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_SCROLLED && pkg.equals(passPkg)
                && passUrl == null && !passRevoked
                && SystemClock.uptimeMillis() - passGrantedAt > SHARED_GRACE && isNextVideoSwipe(pkg, event)) {
            passRevoked = true;
            handler.removeCallbacks(scanTask);
            scanPending = true;
            handler.postDelayed(scanTask, 150);
            return;
        }

        if (pkg.equals(IG)) {
            settleRuns = 0;
            if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_SCROLLED && curtain.mode() == Curtain.HOME_FEED) {
                sawScrollSinceTouch = true;
                // Algo se ha desplazado: si es el feed (no la fila de historias), devolverlo arriba
                long now = SystemClock.uptimeMillis();
                if (now - lastScrollScan > 80) {
                    lastScrollScan = now;
                    handler.removeCallbacks(anchorTask);
                    handler.post(anchorTask);
                }
            }
            // Justo después de un toque fuera: comprobar en el acto, sin esperas
            if (SystemClock.uptimeMillis() < outsideWatchUntil) {
                handler.removeCallbacks(outsideTick);
                handler.post(outsideTick);
            }
            if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                String clicked = clickedId(event);
                if (clicked.endsWith(":id/search_tab")) {
                    // Entrar en Explorar: comprobar casi al instante para taparlo antes de que se vea
                    if (curtain.mode() == Curtain.HOME_FEED) curtain.hide();
                    curtainPausedUntil = 0;
                    fastScans();
                    return;
                }
                if (curtain.mode() != Curtain.NONE) {
                    if (clicked.endsWith(":id/feed_tab")) {
                        // Tocar «Inicio» te deja en el inicio: la cortina se queda, solo se recoloca
                        handler.removeCallbacks(scanTask);
                        scanPending = true;
                        handler.postDelayed(scanTask, 80);
                    } else {
                        // Mensajes, otra pestaña…: retirarla mientras dura la transición, sin que reaparezca a mitad
                        softHideSince = 0;
                        pauseCurtain(350);
                    }
                    return;
                }
            }
        }

        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            handler.removeCallbacks(scanTask);
            scanPending = true;
            handler.postDelayed(scanTask, pkg.equals(IG) ? 60 : SCAN_DELAY_STATE);
        } else if (!scanPending) {
            scanPending = true;
            // The Snapchat curtain follows the grid as the page scrolls
            handler.postDelayed(scanTask, curtain.mode() == Curtain.SNAP_DISCOVER ? 100 : SCAN_DELAY_CONTENT);
        }
    }

    private void scan() {
        AccessibilityNodeInfo root;
        try {
            root = getRootInActiveWindow();
        } catch (Exception e) {
            return;
        }
        if (root == null) return;
        try {
            CharSequence cs = root.getPackageName();
            if (cs == null) return;
            String pkg = cs.toString();
            if (!active()) {
                curtain.hide();
                return;
            }
            if (!watched.contains(pkg)) {
                // Una notificación o el teclado por encima de Instagram: no es salir de la app
                if ((IG.equals(foregroundPkg) || (snapCurtain && SNAP.equals(foregroundPkg))) && isTransient(pkg)) return;
                // Puede ser un instante de una animación: confirmar antes de quitarla
                if (!pkg.equals(getPackageName())) softHide();
                return;
            }

            if (pkg.equals(IG)) {
                // ¿Estás en una conversación? (para dejar ver el Reel que te mandan ahí)
                if (dmThreadVisible(root)) igLastScreenWasChat = true;
                else if (visible(root, "clips_viewer_view_pager") == null && visible(root, "clips_viewer") == null)
                    igLastScreenWasChat = false; // cualquier otra pantalla que no sea el Reel abierto

            }

            List<Rules.Rule> current = rules;
            for (Rules.Rule rule : current) {
                if (!rule.packages.contains(pkg)) continue;
                if (matches(root, pkg, rule)) {
                    curtain.hide();
                    if (sharedPass(root, pkg, rule)) return;
                    block(rule);
                    return;
                }
            }
            // Ya no estás en el vídeo compartido: el permiso no sirve para el próximo
            if (pkg.equals(passPkg)) passPkg = null;

            if (pkg.equals(IG)) updateCurtain(root);
            else if (pkg.equals(SNAP) && snapCurtain && !snapStoriesTab) updateSnapCurtain(root);
            else curtain.hide();
        } catch (Exception ignored) {
            // La pantalla cambió mientras la leíamos; el siguiente evento lo reintentará.
        }
    }

    private boolean matches(AccessibilityNodeInfo root, String pkg, Rules.Rule rule) {
        switch (rule.type) {
            case Rules.APP:
                return true;

            case Rules.ID:
            case Rules.ID_SEL: {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(fullId(pkg, rule.value));
                if (nodes == null) return false;
                for (AccessibilityNodeInfo n : nodes) {
                    if (n == null || !n.isVisibleToUser()) continue;
                    if (rule.type == Rules.ID_SEL ? isSelected(n) : dominant(root, n)) return true;
                }
                return false;
            }

            case Rules.TEXT:
            case Rules.TEXT_SEL: {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(rule.value);
                if (nodes == null) return false;
                for (AccessibilityNodeInfo n : nodes) {
                    if (n == null || !n.isVisibleToUser()) continue;
                    if (rule.type == Rules.TEXT || isSelected(n)) return true;
                }
                return false;
            }

            case Rules.ID_ANY:
                return Nodes.anyVisible(root, pkg, rule.value);

            case Rules.WEB_ID:
                return WebIds.matches(root, currentUrl(root, pkg), rule.value);

            case Rules.URL: {
                for (String id : URL_BAR_IDS) {
                    List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(pkg + ":id/" + id);
                    if (nodes == null) continue;
                    for (AccessibilityNodeInfo n : nodes) {
                        if (n == null || n.isFocused()) continue; // no molestar mientras escribes
                        CharSequence t = n.getText();
                        if (t != null && t.toString().toLowerCase(Locale.ROOT).contains(rule.value)) return true;
                    }
                }
                return false;
            }
        }
        return false;
    }

    /**
     * La vista ocupa la mayor parte del ancho de la pantalla. Evita actuar sobre un trozo de
     * Reels o Shorts que asoma por el borde durante una animación de deslizamiento (eso
     * provocaba dos «Atrás» seguidos y cerraba Instagram).
     */
    private static boolean dominant(AccessibilityNodeInfo root, AccessibilityNodeInfo n) {
        Rect w = boundsOf(root), b = boundsOf(n);
        return w.width() <= 0 || b.width() >= w.width() * 0.6f;
    }

    private static String clickedId(AccessibilityEvent event) {
        try {
            AccessibilityNodeInfo src = event.getSource();
            for (int i = 0; i < 3 && src != null; i++) {
                String id = src.getViewIdResourceName();
                if (id != null && (id.endsWith(":id/feed_tab") || id.endsWith(":id/search_tab"))) return id;
                src = src.getParent();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /**
     * ¿Es un vídeo que te han mandado? Se permite si lo abres desde una conversación de
     * Instagram o desde otra app (WhatsApp, Telegram, un enlace…), y solo ese: al deslizar al
     * siguiente, o si en el navegador cambia la dirección, se bloquea como siempre.
     */
    private boolean sharedPass(AccessibilityNodeInfo root, String pkg, Rules.Rule rule) {
        if (!allowShared) return false;
        // Las pestañas (Reels, Spotlight) nunca: solo un vídeo abierto directamente
        if (rule.type == Rules.ID_SEL || rule.type == Rules.TEXT_SEL || rule.type == Rules.TEXT || rule.type == Rules.ID_ANY) return false;
        if (rule.type == Rules.WEB_ID) return false; // family fork: reached from a search, not sent by someone
        String url = rule.type == Rules.URL ? currentUrl(root, pkg) : null;

        if (pkg.equals(passPkg)) {
            if (passRevoked) return false;
            if (passUrl != null) return passUrl.equals(url);
            return true;
        }
        long now = SystemClock.uptimeMillis();
        boolean fromOtherApp = pkg.equals(foregroundPkg) && now - fgEnteredAt < SHARED_ENTRY_WINDOW
                && prevFgPkg.length() > 0 && !launcherPkgs.contains(prevFgPkg)
                && !prevFgPkg.equals(getPackageName()) && !isTransient(prevFgPkg);
        boolean fromIgChat = pkg.equals(IG) && igLastScreenWasChat;
        if (!fromOtherApp && !fromIgChat) return false;

        passPkg = pkg;
        passUrl = url;
        passGrantedAt = now;
        passRevoked = false;
        if (toast) {
            notice.show(L.t("Sin Shorts: video someone sent you, allowed. Swiping to the next one is blocked.",
                    "Sin Shorts: vídeo que te han mandado, permitido. Pasar al siguiente está bloqueado."), 2600);
        }
        return true;
    }

    /** ¿Este desplazamiento es pasar al siguiente vídeo (y no, por ejemplo, abrir los comentarios)? */
    private static boolean isNextVideoSwipe(String pkg, AccessibilityEvent event) {
        String id = null;
        try {
            AccessibilityNodeInfo src = event.getSource();
            if (src != null) id = src.getViewIdResourceName();
        } catch (Exception ignored) {
        }
        if (pkg.equals(IG)) return id != null && id.contains("clips");
        if (pkg.equals("com.google.android.youtube")) return id != null && id.contains("reel");
        return true; // TikTok y otras: cualquier deslizamiento es pasar al siguiente
    }

    /** Conversación abierta en Instagram: el cuadro para escribir un mensaje está a la vista. */
    private boolean dmThreadVisible(AccessibilityNodeInfo root) {
        if (visible(root, "tab_bar") != null) return false; // en una conversación no hay barra de pestañas
        for (String id : new String[]{"row_thread_composer_edittext", "row_thread_composer_container"}) {
            if (visible(root, id) != null) return true;
        }
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen < 400) {
            AccessibilityNodeInfo n = q.poll();
            seen++;
            String id = n.getViewIdResourceName();
            if (id != null && n.isVisibleToUser() && (id.contains("thread_composer") || id.contains("direct_thread"))) return true;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
        }
        return false;
    }

    private static String currentUrl(AccessibilityNodeInfo root, String pkg) {
        for (String id : URL_BAR_IDS) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(pkg + ":id/" + id);
            if (nodes == null) continue;
            for (AccessibilityNodeInfo n : nodes) {
                if (n != null && n.getText() != null) return n.getText().toString();
            }
        }
        return "";
    }

    private static String fullId(String pkg, String value) {
        return value.contains(":id/") ? value : pkg + ":id/" + value;
    }

    /** Una pestaña suele marcar como seleccionado el propio nodo, su contenedor o un hijo. */
    private static boolean isSelected(AccessibilityNodeInfo n) {
        if (n.isSelected()) return true;
        AccessibilityNodeInfo parent = n.getParent();
        if (parent != null && parent.isSelected()) return true;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null) continue;
            if (c.isSelected()) return true;
            for (int j = 0; j < c.getChildCount(); j++) {
                AccessibilityNodeInfo g = c.getChild(j);
                if (g != null && g.isSelected()) return true;
            }
        }
        return false;
    }

    private void block(Rules.Rule rule) {
        long now = SystemClock.uptimeMillis();
        if (now - lastAction < ACTION_COOLDOWN) {
            scheduleRecheck();
            return;
        }
        if (now - retryStart > RETRY_WINDOW) {
            retryStart = now;
            retries = 0;
        }
        retries++;
        lastAction = now;

        boolean goHome = rule.type == Rules.APP || retries >= BACKS_BEFORE_HOME;
        performGlobalAction(goHome ? GLOBAL_ACTION_HOME : GLOBAL_ACTION_BACK);
        if (goHome) retries = 0;

        countBlock();
        if (toast) {
            notice.show(goHome && rule.type == Rules.APP
                    ? L.t("Sin Shorts: app blocked", "Sin Shorts: app bloqueada")
                    : L.t("Sin Shorts: short video blocked", "Sin Shorts: vídeo corto bloqueado"), 1800);
        }
        scheduleRecheck();
    }

    /** Comprobar otra vez poco después por si "Atrás" no bastó. */
    private void scheduleRecheck() {
        handler.removeCallbacks(scanTask);
        scanPending = true;
        handler.postDelayed(scanTask, ACTION_COOLDOWN + 100);
    }

    private void countBlock() {
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
        int count = today.equals(prefs.getString(Rules.KEY_COUNT_DAY, "")) ? prefs.getInt(Rules.KEY_COUNT, 0) : 0;
        prefs.edit()
                .putString(Rules.KEY_COUNT_DAY, today)
                .putInt(Rules.KEY_COUNT, count + 1)
                .putInt(Rules.KEY_TOTAL, prefs.getInt(Rules.KEY_TOTAL, 0) + 1)
                .apply();
    }

    // ------------------------------------------------------- Instagram: cortinas

    private void updateCurtain(AccessibilityNodeInfo root) {
        if (settleRuns < 3) {
            settleRuns++;
            handler.removeCallbacks(settleTask);
            handler.postDelayed(settleTask, settleRuns == 1 ? 250 : 500);
        }
        updateCurtainNow(root);
    }

    private void updateCurtainNow(AccessibilityNodeInfo root) {
        if (SystemClock.uptimeMillis() < curtainPausedUntil) {
            // Si tienes el dedo sobre perfil/mensajes, conservar esa zona hasta que lo levantes
            curtain.hideKeepingHotspots();
            return;
        }
        // Con el menú del logo abierto (Siguiendo / Favoritos), no taparlo
        if (igFollowing && menuOpen()) {
            curtain.hide();
            return;
        }
        Rect win = new Rect();
        root.getBoundsInScreen(win);

        // Visor de historias abierto: nunca taparlo
        if (storyViewerOpen()) {
            curtain.hide();
            return;
        }
        // Con la cortina del inicio puesta, si desaparece la barra de pestañas es que se está
        // abriendo algo a pantalla completa (una historia): quitarla ya, sin esperar al visor
        if (curtain.mode() == Curtain.HOME_FEED && visible(root, "tab_bar") == null && visible(root, "feed_tab") == null) {
            curtain.hide();
            return;
        }

        // Una pantalla con botón «Atrás» (feed Siguiendo, un post, mensajes…) nunca se tapa
        if (visible(root, "action_bar_button_back") != null) {
            curtain.hide();
            softHideSince = 0;
            return;
        }
        AccessibilityNodeInfo tabBar = visible(root, "tab_bar");
        int bottom = tabBar != null ? boundsOf(tabBar).top : win.bottom;

        if (igFollowing && selected(root, "feed_tab")) {
            AccessibilityNodeInfo header = visible(root, "main_feed_action_bar");
            AccessibilityNodeInfo stories = visible(root, "reels_tray_container");
            boolean feedVisible = header != null || stories != null || visible(root, "row_feed_profile_header") != null;
            if (feedVisible) {
                int top = topLimit(win);
                if (header != null) top = Math.max(top, boundsOf(header).bottom);
                if (stories != null) top = Math.max(top, boundsOf(stories).bottom);
                if (showCurtain(Curtain.HOME_FEED, new Rect(win.left, top, win.right, bottom))) {
                    // Solo las pestañas de abajo llevan zona de salida instantánea. La cabecera
                    // (+, corazón, mensajes, logo) queda libre: un toque y entras
                    if (SystemClock.uptimeMillis() >= overlaysFrozenUntil) {
                        curtain.removeGuards();
                        // Escudo sobre cabecera e historias: con él y la cortina, nada del inicio
                        // se puede deslizar; los toques se convierten en pulsaciones directas
                        curtain.setShield(new Rect(win.left, topLimit(win), win.right, top));
                        curtain.setHotspots(exitButtons(root, null));
                    }
                }
                return;
            }
        }

        if (igExplore && selected(root, "search_tab")) {
            AccessibilityNodeInfo field = visible(root, "action_bar_search_edit_text");
            boolean typing = field != null && (field.isFocused() || hasTypedText(field));
            AccessibilityNodeInfo bar = visible(root, "explore_action_bar");
            boolean grid = visible(root, "grid_card_layout_container") != null;
            // Tapar en cuanto aparece la cabecera de Explorar (sin esperar a que cargue la
            // cuadrícula) y mantenerla puesta mientras sigas ahí sin escribir: sin parpadeos
            if (!typing && (grid || bar != null || curtain.mode() == Curtain.EXPLORE)) {
                int top = topLimit(win);
                if (bar != null) top = Math.max(top, boundsOf(bar).bottom);
                else if (field != null) top = Math.max(top, boundsOf(field).bottom);
                showCurtain(Curtain.EXPLORE, new Rect(win.left, top, win.right, bottom));
                return;
            }
        }
        // Ni Inicio ni Explorar (historias, mensajes, otra pestaña…): quitarla al instante
        curtain.hide();
        softHideSince = 0;
    }

    /** El buscador tiene texto escrito (no solo el texto de ayuda «Buscar»). */
    private static boolean hasTypedText(AccessibilityNodeInfo field) {
        CharSequence t = field.getText();
        if (t == null || t.length() == 0) return false;
        return !(android.os.Build.VERSION.SDK_INT >= 26 && field.isShowingHintText());
    }

    private boolean showCurtain(int mode, Rect r) {
        return showCurtain(IG, igEnteredAt, mode, r);
    }

    /** Family fork: Snapchat's Discover grid (see SnapCurtain). */
    private void updateSnapCurtain(AccessibilityNodeInfo root) {
        Rect r = SnapCurtain.area(root, dp(56));
        if (r == null) {
            curtain.hide();
            softHideSince = 0;
            return;
        }
        showCurtain(SNAP, fgEnteredAt, Curtain.SNAP_DISCOVER, r);
    }

    /** @param owner the app being covered; @param enteredAt when it came to the front */
    private boolean showCurtain(String owner, long enteredAt, int mode, Rect r) {
        if (r.height() < dp(120)) {
            curtain.hide();
            return false;
        }
        // Saliendo de Instagram: sigue enviando avisos un rato desde el fondo; no tapar el escritorio
        if ((!foregroundPkg.isEmpty() && !owner.equals(foregroundPkg))
                || (curtain.mode() == Curtain.NONE && launcherVisible())) {
            curtain.hide();
            return false;
        }
        // Acabas de volver a Instagram: no tapar encima de su animación de zoom
        long sinceEnter = SystemClock.uptimeMillis() - enteredAt;
        if (curtain.mode() == Curtain.NONE && sinceEnter < ENTER_ANIMATION) {
            handler.removeCallbacks(settleTask);
            handler.postDelayed(settleTask, ENTER_ANIMATION - sinceEnter + 20);
            return false;
        }
        softHideSince = 0;
        curtainOwner = owner;
        curtain.show(mode, r);
        return true;
    }

    /** Pestañas de abajo (menos Inicio) e iconos de la cabecera (menos el logo). */
    private List<Rect> exitButtons(AccessibilityNodeInfo root, AccessibilityNodeInfo header) {
        List<Rect> out = new ArrayList<Rect>();
        for (String id : new String[]{"search_tab", "clips_tab", "creation_tab", "direct_tab", "profile_tab"}) {
            AccessibilityNodeInfo n = visible(root, id);
            if (n != null) out.add(boundsOf(n));
        }
        if (header != null) {
            Rect hb = boundsOf(header);
            AccessibilityNodeInfo logo = findLogo(header);
            Rect lb = logo != null ? boundsOf(logo) : new Rect();
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
            q.add(header);
            int seen = 0;
            while (!q.isEmpty() && seen < 120) {
                AccessibilityNodeInfo n = q.poll();
                seen++;
                if (n != header && n.isClickable() && n.isVisibleToUser()) {
                    Rect b = boundsOf(n);
                    // botones pequeños de la cabecera (mensajes, notificaciones, crear), no el logo
                    if (b.width() < hb.width() * 0.3f && !Rect.intersects(b, lb)) {
                        out.add(b);
                        continue;
                    }
                }
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo ch = n.getChild(i);
                    if (ch != null) q.add(ch);
                }
            }
        }
        return out;
    }

    /** Dedo sobre perfil, mensajes…: quitar la cortina en ese mismo instante. */
    @Override
    public void onHotspotDown() {
        handler.removeCallbacks(settleTask);
        curtainPausedUntil = Math.max(curtainPausedUntil, SystemClock.uptimeMillis() + 2000);
        curtain.hideKeepingHotspots();
    }

    /** Dedo levantado: repetir el toque (con la misma duración) en Instagram. */
    @Override
    public void onHotspotUp(final float x, final float y, long pressMs) {
        curtain.removeHotspots();
        curtain.removeGuards();
        final long d = Math.max(40, Math.min(1500, pressMs));
        overlaysFrozenUntil = SystemClock.uptimeMillis() + d + 350;
        // Pulsar directamente la pestaña que hay bajo el dedo (el toque repetido con un
        // dedo virtual a veces se perdía y había que tocar dos veces)
        boolean longPress = pressMs >= 500;
        AccessibilityNodeInfo node = nodeAt(x, y, longPress);
        boolean done = node != null && node.performAction(longPress
                ? AccessibilityNodeInfo.ACTION_LONG_CLICK : AccessibilityNodeInfo.ACTION_CLICK);
        if (!done) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    tapAt(x, y, d);
                }
            }, 40);
        }
        String id = node != null ? node.getViewIdResourceName() : null;
        if (id != null && id.endsWith(":id/search_tab")) {
            // La lupa: aquí sí queremos la cortina de Explorar cuanto antes, sin pausa
            curtainPausedUntil = 0;
            overlaysFrozenUntil = 0;
            fastScans();
            return;
        }
        // La cortina no vuelve hasta que Instagram haya cambiado de pantalla
        curtainPausedUntil = SystemClock.uptimeMillis() + d + 450;
        handler.removeCallbacks(scanTask);
        scanPending = true;
        handler.postDelayed(scanTask, d + 550);
    }

    /** Comprobar la pantalla varias veces seguidas (para tapar Explorar en cuanto aparece). */
    private void fastScans() {
        settleRuns = 0;
        for (long t : new long[]{40, 100, 170, 260, 380}) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    scan();
                }
            }, t);
        }
    }

    /** Paquetes que aparecen por encima sin que hayas cambiado de app. */
    private boolean isTransient(String pkg) {
        return pkg.equals(getPackageName()) || pkg.equals("com.android.systemui")
                || pkg.contains("inputmethod") || pkg.contains("keyboard");
    }

    /**
     * Quitar la cortina solo si la situación dudosa (mitad de una animación, la
     * pantalla aún sin dibujar…) dura más de un instante. Evita que parpadee.
     */
    private long softHideSince;
    private static final long SOFT_HIDE_CONFIRM = 300;

    private void softHide() {
        if (curtain.mode() == Curtain.NONE) {
            softHideSince = 0;
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (softHideSince == 0) {
            softHideSince = now;
            handler.removeCallbacks(settleTask);
            handler.postDelayed(settleTask, SOFT_HIDE_CONFIRM + 20);
        } else if (now - softHideSince >= SOFT_HIDE_CONFIRM) {
            softHideSince = 0;
            curtain.hide();
        }
    }

    /** IDs del visor de historias de Instagram (internamente las historias se llaman «reel»). */
    private static final String[] STORY_VIEWER_IDS = {
            "reel_viewer_root", "reel_viewer_media_container", "story_viewer_container", "reel_viewer_progress_bar",
    };

    private boolean storyViewerOpen() {
        for (AccessibilityNodeInfo r : instagramRoots()) {
            for (String id : STORY_VIEWER_IDS) {
                if (visible(r, id) != null) return true;
            }
        }
        return false;
    }

    /** Tocaste fuera de la cortina: quitarla en ese mismo instante y comprobar poco después. */
    @Override
    public void onOutsideTouch() {
        if (curtain.mode() == Curtain.SNAP_DISCOVER) {
            // Snapchat: a tap on a friend's story or another tab. Just look again shortly
            handler.removeCallbacks(scanTask);
            scanPending = true;
            handler.postDelayed(scanTask, 80);
            handler.removeCallbacks(settleTask);
            handler.postDelayed(settleTask, 350);
            return;
        }
        // No quitar la cortina por un toque: solo si Instagram cambia de pantalla de verdad
        settleRuns = 0;
        outsideWatchUntil = SystemClock.uptimeMillis() + OUTSIDE_WATCH;
        handler.removeCallbacks(outsideTick);
        handler.post(outsideTick);
        // En el inicio, lo único sin tapar es la fila de historias: si no empiezas a deslizar
        // enseguida, has tocado una historia → quitar la cortina sin esperar al visor
    }

    // ------------------------------------------- escudo de la parte de arriba del inicio

    /** El elemento pulsable más pequeño bajo el punto (x, y) en Instagram. */
    private AccessibilityNodeInfo nodeAt(float x, float y, boolean longClick) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        AccessibilityNodeInfo best = null;
        long bestArea = Long.MAX_VALUE;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen < 1500) {
            AccessibilityNodeInfo n = q.poll();
            seen++;
            Rect b = boundsOf(n);
            if (!b.contains((int) x, (int) y)) continue; // ni este ni sus hijos
            if (n.isVisibleToUser() && (longClick ? n.isLongClickable() : n.isClickable())) {
                long area = (long) b.width() * b.height();
                if (area < bestArea) {
                    best = n;
                    bestArea = area;
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
        }
        return best;
    }

    /**
     * Toque en la cabecera o las historias: quitar la cortina en el acto y pulsar
     * directamente ese botón (sin repetir el toque con un dedo virtual).
     */
    @Override
    public void onShieldTap(float x, float y) {
        AccessibilityNodeInfo node = nodeAt(x, y, false);
        if (node == null) return; // zona vacía: no hacer nada
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityNodeInfo header = root != null ? visible(root, "main_feed_action_bar") : null;
        AccessibilityNodeInfo logo = header != null ? findLogo(header) : null;
        boolean isLogo = logo != null && Rect.intersects(boundsOf(logo), boundsOf(node));
        // Retirar cortina y escudo ya: vas a otra pantalla (o al menú del logo)
        pauseCurtain(isLogo ? 700 : 1500);
        if (isLogo || !node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            // El logo no responde a la pulsación directa: toque real (el escudo ya no está)
            final float fx = x, fy = y;
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    tapAt(fx, fy, 60);
                }
            }, 40);
        }
    }

    @Override
    public void onShieldLongPress(float x, float y) {
        AccessibilityNodeInfo node = nodeAt(x, y, true);
        if (node == null) return;
        pauseCurtain(1500);
        node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK);
    }

    /** Deslizar a los lados sobre las historias: avanzar o retroceder la fila. */
    @Override
    public void onShieldSwipe(float x0, float y0, float dx) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        AccessibilityNodeInfo tray = visible(root, "reels_tray_container");
        if (tray == null || !boundsOf(tray).contains((int) x0, (int) y0)) return; // en la cabecera: nada
        AccessibilityNodeInfo list = horizontalList(tray);
        if (list != null) {
            list.performAction(dx < 0 ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
        }
    }

    /** La lista horizontal de historias (la propia fila o un hijo desplazable). */
    private static AccessibilityNodeInfo horizontalList(AccessibilityNodeInfo tray) {
        if (tray.isScrollable()) return tray;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(tray);
        int seen = 0;
        while (!q.isEmpty() && seen < 40) {
            AccessibilityNodeInfo n = q.poll();
            seen++;
            if (n != tray && n.isScrollable()) return n;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
        }
        return null;
    }

    /**
     * Comprobación rápida tras un toque fuera de la cortina. scan() quita la cortina si ya
     * no estás en el inicio o en Explorar (historia, mensajes, otra pestaña, menú del logo)
     * y la deja quieta si nada ha cambiado (toque accidental, deslizar las historias).
     */
    private void outsideCheck() {
        handler.removeCallbacks(outsideTick);
        if (curtain.mode() == Curtain.NONE) return;
        if (launcherVisible()) {
            curtain.hide();
            return;
        }
        scan();
        if (curtain.mode() != Curtain.NONE && SystemClock.uptimeMillis() < outsideWatchUntil) {
            handler.postDelayed(outsideTick, OUTSIDE_TICK);
        }
    }

    /** Toque sobre la cabecera o «Inicio»: repetirlo en Instagram sin quitar la cortina. */
    @Override
    public void onGuardTap(final float x, final float y, long pressMs) {
        curtain.removeGuards();
        curtain.removeHotspots();
        final long d = Math.max(40, Math.min(1000, pressMs));
        // Hasta que Instagram reciba el toque repetido, no volver a poner zonas encima
        overlaysFrozenUntil = SystemClock.uptimeMillis() + d + 350;
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                tapAt(x, y, d);
            }
        }, 30);
        // Volver a poner las zonas protegidas cuando Instagram haya respondido al toque
        handler.removeCallbacks(scanTask);
        scanPending = true;
        handler.postDelayed(scanTask, d + 300);
    }

    private void tapAt(float x, float y, long d) {
        try {
            android.graphics.Path path = new android.graphics.Path();
            path.moveTo(x, y);
            dispatchGesture(new android.accessibilityservice.GestureDescription.Builder()
                    .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, d))
                    .build(), null, null);
        } catch (Exception ignored) {
        }
    }

    /**
     * Ancla sin recargar: si el feed del inicio puede desplazarse hacia arriba (es decir, no
     * está arriba del todo), lo desplaza hacia arriba como haría tu dedo. Tocar «Inicio» lo
     * hacía recargar, y eso es lo que provocaba las recargas continuas.
     */
    private final Runnable anchorTask = new Runnable() {
        @Override
        public void run() {
            if (curtain.mode() != Curtain.HOME_FEED) return;
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return;
            AccessibilityNodeInfo list = feedList(root);
            if (list != null && canScrollBack(list) && anchorSteps < 4) {
                anchorSteps++;
                list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
                // por si hace falta más de un paso (como mucho 4)
                handler.postDelayed(this, 250);
            } else {
                anchorSteps = 0;
            }
        }
    };

    /** La lista vertical del feed: primer antepasado desplazable y alto de las historias o de un post. */
    private AccessibilityNodeInfo feedList(AccessibilityNodeInfo root) {
        Rect w = boundsOf(root);
        for (String id : new String[]{"reels_tray_container", "row_feed_profile_header"}) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(IG_ID + id);
            if (nodes == null || nodes.isEmpty()) continue;
            AccessibilityNodeInfo cur = nodes.get(0).getParent();
            for (int i = 0; i < 8 && cur != null; i++) {
                String vid = cur.getViewIdResourceName();
                CharSequence cls = cur.getClassName();
                // Nunca el carrusel horizontal de pantallas (cámara / inicio / mensajes)
                boolean pager = (vid != null && vid.toLowerCase(Locale.ROOT).contains("pager"))
                        || (cls != null && cls.toString().contains("ViewPager"));
                if (pager) return null;
                if (cur.isScrollable() && boundsOf(cur).height() > w.height() * 0.4f) return cur;
                cur = cur.getParent();
            }
        }
        return null;
    }

    private static boolean canScrollBack(AccessibilityNodeInfo n) {
        for (AccessibilityNodeInfo.AccessibilityAction a : n.getActionList()) {
            if (a.getId() == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) return true;
        }
        return false;
    }

    /** Posición horizontal del primer elemento visible de la fila de historias. */
    private int trayMark() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return Integer.MIN_VALUE;
            AccessibilityNodeInfo tray = visible(root, "reels_tray_container");
            if (tray == null) return Integer.MIN_VALUE;
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
            q.add(tray);
            int seen = 0;
            Rect tb = boundsOf(tray);
            while (!q.isEmpty() && seen < 60) {
                AccessibilityNodeInfo n = q.poll();
                seen++;
                if (n != tray && n.isVisibleToUser()) {
                    Rect b = boundsOf(n);
                    // un elemento de la fila (más estrecho que la fila entera)
                    if (b.width() > 0 && b.width() < tb.width() / 2) return b.left;
                }
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null) q.add(c);
                }
            }
        } catch (Exception ignored) {
        }
        return Integer.MIN_VALUE;
    }

    /** ¿Se ve el escritorio o la vista de apps recientes? (gesto de salir de Instagram) */
    private boolean launcherVisible() {
        if (launcherPkgs.isEmpty()) return false;
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null && launcherPkgs.contains(r.getPackageName().toString())) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static boolean isHomeTabClick(AccessibilityEvent event) {
        try {
            AccessibilityNodeInfo src = event.getSource();
            if (src == null) return false;
            for (int i = 0; i < 3 && src != null; i++) {
                String id = src.getViewIdResourceName();
                if (id != null && id.endsWith(":id/feed_tab")) return true;
                src = src.getParent();
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** No tapar nunca la barra de estado. */
    private int topLimit(Rect win) {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        int status = id > 0 ? getResources().getDimensionPixelSize(id) : dp(24);
        return Math.max(win.top, status);
    }

    private AccessibilityNodeInfo visible(AccessibilityNodeInfo root, String id) {
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(IG_ID + id);
        if (nodes == null) return null;
        for (AccessibilityNodeInfo n : nodes) {
            if (n != null && n.isVisibleToUser()) return n;
        }
        return null;
    }

    private boolean selected(AccessibilityNodeInfo root, String id) {
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(IG_ID + id);
        if (nodes == null) return false;
        for (AccessibilityNodeInfo n : nodes) {
            if (n != null && n.isVisibleToUser() && isSelected(n)) return true;
        }
        return false;
    }

    private static Rect boundsOf(AccessibilityNodeInfo n) {
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        return r;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** Botón «Abrir Siguiendo»: toca el logo de Instagram y luego «Siguiendo» en el menú. */
    @Override
    public void openFollowingFeed() {
        // Quitar la cortina primero: el menú del logo se abre justo encima del feed
        pauseCurtain(4500);
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                tapLogo(true);
            }
        }, 50);
    }

    private void tapLogo(boolean firstTry) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        AccessibilityNodeInfo header = visible(root, "main_feed_action_bar");
        if (header == null) {
            // La cabecera se esconde al bajar: tocar «Inicio» vuelve arriba y la muestra
            AccessibilityNodeInfo homeTab = visible(root, "feed_tab");
            if (firstTry && homeTab != null && tapNode(homeTab)) {
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        tapLogo(false);
                    }
                }, 700);
                return;
            }
            recordDebug(L.t("Header main_feed_action_bar not found.\n", "No se encontró la cabecera main_feed_action_bar.\n") + describe(root, 60));
            manualFollowingHint();
            return;
        }
        AccessibilityNodeInfo logo = findLogo(header);
        if (logo == null) {
            recordDebug(L.t("Logo not found in the header.\n", "No se encontró el logo en la cabecera.\n") + describe(header, 40));
            manualFollowingHint();
            return;
        }
        // Lo que ya pone «Siguiendo» antes de tocar el logo NO es el menú: nunca se toca
        final Set<String> before = followingMatches();
        if (!tapNode(logo)) {
            manualFollowingHint();
            return;
        }
        final String headerInfo = L.t("Logo tapped: ", "Logo tocado: ") + nodeLine(logo) + "\n" + describe(header, 30);
        MenuAttempt m = new MenuAttempt();
        m.deadline = SystemClock.uptimeMillis() + 3200;
        m.started = SystemClock.uptimeMillis();
        m.before = before;
        m.headerInfo = headerInfo;
        m.logo = boundsOf(logo);
        pollFollowingOption(m, MENU_FIRST_CHECK);
    }

    private static final long MENU_FIRST_CHECK = 120;  // ms: lo antes que suele empezar a verse el menú
    private static final long MENU_CHECK_EVERY = 70;   // ms entre comprobaciones
    private static final long TAP_RESULT_WAIT = 350;   // ms para ver si el toque cerró el menú
    private static final long LOGO_RETRY_AFTER = 1100; // ms sin menú → volver a tocar el logo

    /** Estado de un intento de abrir «Siguiendo». */
    private static final class MenuAttempt {
        long deadline, started, lastTapAt;
        Set<String> before;
        String headerInfo;
        Rect logo;
        String lastBounds;  // posición de «Siguiendo» en la lectura anterior
        int taps;
        boolean logoRetried;
    }

    /**
     * Espera a que el menú del logo esté abierto y QUIETO (misma posición en dos
     * lecturas seguidas: la animación de apertura ya terminó), toca «Siguiendo»
     * y comprueba que el menú se cerró; si no, lo reintenta.
     */
    private void pollFollowingOption(final MenuAttempt m, long delay) {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                long now = SystemClock.uptimeMillis();

                if (m.taps > 0) {
                    // Ya se tocó: ¿se cerró el menú?
                    if (!menuOpen()) {
                        pauseCurtain(1500);
                        return;
                    }
                    if (now - m.lastTapAt < TAP_RESULT_WAIT) {
                        retry();
                        return;
                    }
                }

                AccessibilityNodeInfo option = m.taps == 0 ? findFollowingOption(m.before) : firstFollowingLabel();
                if (option != null) {
                    String bounds = boundsOf(option).flattenToString();
                    if (bounds.equals(m.lastBounds) && m.taps < 3) {
                        // Primer intento: toque como un dedo. Siguientes: acción de accesibilidad.
                        boolean ok = m.taps == 0 ? tapNode(option) : (click(option) || tapNode(option));
                        if (ok) {
                            m.taps++;
                            m.lastTapAt = now;
                        }
                    }
                    m.lastBounds = bounds;
                } else if (m.taps == 0 && !m.logoRetried && now - m.started > LOGO_RETRY_AFTER) {
                    // El menú no llegó a abrirse: tocar el logo otra vez
                    m.logoRetried = true;
                    tapAt(m.logo);
                }

                if (now < m.deadline) {
                    retry();
                    return;
                }
                recordDebug(L.t("“Following” didn’t open after tapping the logo (taps on the option: ",
                        "No se abrió «Siguiendo» tras tocar el logo (toques en la opción: ") + m.taps + ").\n"
                        + m.headerInfo + L.t("\nWindows:\n", "\nVentanas:\n") + describeWindows());
                manualFollowingHint();
            }

            private void retry() {
                pollFollowingOption(m, MENU_CHECK_EVERY);
            }
        }, delay);
    }

    /** «Siguiendo» del menú ya abierto (para reintentar el toque). */
    private AccessibilityNodeInfo firstFollowingLabel() {
        List<AccessibilityNodeInfo> nodes = labelNodes(FOLLOWING_LABELS);
        return nodes.isEmpty() ? null : nodes.get(0);
    }

    private boolean tapAt(Rect b) {
        if (b == null || b.isEmpty() || android.os.Build.VERSION.SDK_INT < 24) return false;
        try {
            android.graphics.Path path = new android.graphics.Path();
            path.moveTo(b.centerX(), b.centerY());
            return dispatchGesture(new android.accessibilityservice.GestureDescription.Builder()
                    .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 60))
                    .build(), null, null);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * El logo de la cabecera: primero lo que se describe como «Instagram» o tiene «logo»
     * en su ID; si no, el elemento más ancho que no sea la cabecera entera (el logotipo
     * es bastante más ancho que los iconos de corazón o mensajes).
     */
    private AccessibilityNodeInfo findLogo(AccessibilityNodeInfo header) {
        Rect hb = boundsOf(header);
        AccessibilityNodeInfo byName = null, byId = null, widest = null;
        int widestW = 0;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(header);
        int seen = 0;
        while (!q.isEmpty() && seen < 200) {
            AccessibilityNodeInfo n = q.poll();
            seen++;
            if (n != header && n.isVisibleToUser()) {
                CharSequence d = n.getContentDescription();
                CharSequence t = n.getText();
                String s = ((d != null ? d : "") + " " + (t != null ? t : "")).toLowerCase(Locale.ROOT);
                String id = n.getViewIdResourceName();
                Rect b = boundsOf(n);
                if (byName == null && s.contains("instagram")) byName = n;
                if (byId == null && id != null && id.contains("logo")) byId = n;
                int w = b.width();
                if (w > widestW && w >= hb.width() * 0.15 && w <= hb.width() * 0.75 && b.height() <= hb.height()) {
                    widest = n;
                    widestW = w;
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
        }
        if (byName != null) return byName;
        if (byId != null) return byId;
        return widest;
    }

    /** Ventanas de Instagram en pantalla (el menú del logo puede ser una ventana aparte). */
    private List<AccessibilityNodeInfo> instagramRoots() {
        List<AccessibilityNodeInfo> roots = new ArrayList<AccessibilityNodeInfo>();
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null && active.getPackageName() != null && IG.equals(active.getPackageName().toString())) {
            roots.add(active);
        }
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r == null || r.getPackageName() == null || !IG.equals(r.getPackageName().toString())) continue;
                if (active != null && r.equals(active)) continue;
                roots.add(r);
            }
        } catch (Exception ignored) {
        }
        return roots;
    }

    /** Nodos visibles cuyo texto es una de las etiquetas («Siguiendo» a secas, no «Siguiendo a…»). */
    private List<AccessibilityNodeInfo> labelNodes(String[] labels) {
        List<AccessibilityNodeInfo> out = new ArrayList<AccessibilityNodeInfo>();
        for (AccessibilityNodeInfo r : instagramRoots()) {
            for (String label : labels) {
                List<AccessibilityNodeInfo> nodes = r.findAccessibilityNodeInfosByText(label);
                if (nodes == null) continue;
                String want = label.toLowerCase(Locale.ROOT);
                for (AccessibilityNodeInfo n : nodes) {
                    if (n == null || !n.isVisibleToUser()) continue;
                    CharSequence t = n.getText() != null ? n.getText() : n.getContentDescription();
                    if (t == null) continue;
                    String s = t.toString().trim().toLowerCase(Locale.ROOT);
                    if (s.equals(want) || s.startsWith(want + ",")) out.add(n);
                }
            }
        }
        return out;
    }

    private Set<String> followingMatches() {
        Set<String> out = new HashSet<String>();
        for (AccessibilityNodeInfo n : labelNodes(FOLLOWING_LABELS)) out.add(boundsOf(n).flattenToString());
        return out;
    }

    /** «Siguiendo» que ha aparecido después de tocar el logo (el del menú). */
    private AccessibilityNodeInfo findFollowingOption(Set<String> before) {
        List<AccessibilityNodeInfo> nodes = labelNodes(FOLLOWING_LABELS);
        if (nodes.isEmpty()) return null;
        for (AccessibilityNodeInfo n : nodes) {
            if (!before.contains(boundsOf(n).flattenToString())) return n;
        }
        // Instagram puede reutilizar el menú de otra vez: si se ve también «Favoritos», es el menú
        if (!labelNodes(FAVORITES_LABELS).isEmpty()) return nodes.get(0);
        return null;
    }

    /** El menú del logo está abierto: se ven a la vez «Siguiendo» y «Favoritos». */
    private boolean menuOpen() {
        return !labelNodes(FOLLOWING_LABELS).isEmpty() && !labelNodes(FAVORITES_LABELS).isEmpty();
    }

    /** Toca un elemento como lo haría un dedo; si no se puede, usa la acción de accesibilidad. */
    private boolean tapNode(AccessibilityNodeInfo n) {
        Rect b = boundsOf(n);
        if (!b.isEmpty() && android.os.Build.VERSION.SDK_INT >= 24) {
            try {
                android.graphics.Path path = new android.graphics.Path();
                path.moveTo(b.centerX(), b.centerY());
                android.accessibilityservice.GestureDescription g = new android.accessibilityservice.GestureDescription.Builder()
                        .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 60))
                        .build();
                if (dispatchGesture(g, null, null)) return true;
            } catch (Exception ignored) {
            }
        }
        return click(n);
    }

    /** Pulsa el nodo o, si no es pulsable, el primer contenedor que lo sea. */
    private static boolean click(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo cur = n;
        for (int i = 0; i < 5 && cur != null; i++) {
            if (cur.isClickable()) return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            cur = cur.getParent();
        }
        return false;
    }

    // ------------------------------------------- registro para poder arreglar fallos

    private static String nodeLine(AccessibilityNodeInfo n) {
        String id = n.getViewIdResourceName();
        if (id != null && id.contains(":id/")) id = id.substring(id.indexOf(":id/") + 4);
        CharSequence cls = n.getClassName();
        String c = cls == null ? "?" : cls.toString().substring(cls.toString().lastIndexOf('.') + 1);
        Rect b = boundsOf(n);
        StringBuilder sb = new StringBuilder();
        sb.append(id != null ? id : "-").append(" [").append(c).append("] ");
        if (n.getContentDescription() != null) sb.append("desc«").append(n.getContentDescription()).append("» ");
        if (n.getText() != null) sb.append("text«").append(n.getText()).append("» ");
        if (n.isClickable()) sb.append("clic ");
        if (n.isSelected()) sb.append("sel ");
        sb.append(b.left).append(',').append(b.top).append('-').append(b.right).append(',').append(b.bottom);
        return sb.toString();
    }

    private static String describe(AccessibilityNodeInfo root, int max) {
        StringBuilder sb = new StringBuilder();
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        int n = 0;
        while (!q.isEmpty() && n < max) {
            AccessibilityNodeInfo x = q.poll();
            if (x.isVisibleToUser()) {
                sb.append("  ").append(nodeLine(x)).append('\n');
                n++;
            }
            for (int i = 0; i < x.getChildCount(); i++) {
                AccessibilityNodeInfo c = x.getChild(i);
                if (c != null) q.add(c);
            }
        }
        return sb.toString();
    }

    private String describeWindows() {
        StringBuilder sb = new StringBuilder();
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo r = w.getRoot();
                sb.append(L.t("· window type ", "· ventana tipo ")).append(w.getType()).append(' ')
                        .append(r != null && r.getPackageName() != null ? r.getPackageName() : "?").append('\n');
                if (r != null && r.getPackageName() != null && IG.equals(r.getPackageName().toString())) {
                    sb.append(describe(r, 25));
                }
            }
        } catch (Exception e) {
            sb.append(L.t("(couldn’t read the windows)\n", "(no se pudieron leer las ventanas)\n"));
        }
        return sb.toString();
    }

    /** Guarda el intento fallido para verlo en el modo diagnóstico (no sale del teléfono). */
    private void recordDebug(String text) {
        String stamp = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date());
        getSharedPreferences(Diagnostics.PREFS, MODE_PRIVATE).edit()
                .putString(Diagnostics.FOLLOWING_DEBUG, stamp + "\n" + text)
                .putLong(Diagnostics.FOLLOWING_DEBUG + Diagnostics.TIME_SUFFIX, System.currentTimeMillis())
                .apply();
    }

    /** Quita la cortina un momento y vuelve a comprobar la pantalla al terminar. */
    private void pauseCurtain(long ms) {
        // Nunca acortar una pausa más larga que ya esté en marcha (p. ej. la del botón)
        curtainPausedUntil = Math.max(curtainPausedUntil, SystemClock.uptimeMillis() + ms);
        curtain.hide();
        handler.removeCallbacks(scanTask);
        scanPending = true;
        handler.postDelayed(scanTask, ms + 100);
    }

    private void manualFollowingHint() {
        notice.show(L.t("Tap the Instagram logo at the top and choose “Following”",
                "Toca el logo de Instagram arriba y elige «Siguiendo»"), 3500);
    }

    /** Botón «Buscar» de la cortina de Explorar: abre la barra de búsqueda. */
    @Override
    public void openSearch() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        AccessibilityNodeInfo field = visible(root, "action_bar_search_edit_text");
        if (field == null) field = visible(root, "explore_action_bar");
        pauseCurtain(1500);
        if (field == null || !click(field)) {
            notice.show(L.t("Tap the search bar at the top", "Toca la barra de búsqueda de arriba"), 2500);
        }
    }

    // ---------------------------------------------------------------- diagnóstico

    /**
     * Guarda los IDs de vista de la pantalla actual para que puedas crear reglas
     * nuevas cuando una app cambie su diseño. Solo se ejecuta con el modo
     * diagnóstico activado y se queda en el teléfono.
     */
    private void captureDiagnostics() {
        AccessibilityNodeInfo root;
        try {
            root = getRootInActiveWindow();
        } catch (Exception e) {
            return;
        }
        if (root == null || root.getPackageName() == null) return;
        String pkg = root.getPackageName().toString();
        if (ignoredForDiag.contains(pkg)) return;

        Set<String> ids = new LinkedHashSet<String>();
        Set<String> selected = new LinkedHashSet<String>();
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<AccessibilityNodeInfo>();
        queue.add(root);
        int seen = 0;
        try {
            while (!queue.isEmpty() && seen < DIAG_MAX_NODES) {
                AccessibilityNodeInfo n = queue.poll();
                seen++;
                String id = n.getViewIdResourceName();
                String shortId = null;
                if (id != null) {
                    int k = id.indexOf(":id/");
                    shortId = k >= 0 ? id.substring(k + 4) : id;
                    if (n.isVisibleToUser()) ids.add(shortId);
                }
                if (n.isSelected()) {
                    CharSequence d = n.getContentDescription();
                    CharSequence t = n.getText();
                    String label = d != null ? d.toString() : (t != null ? t.toString() : "");
                    if (label.length() > 40) label = label.substring(0, 40) + "…";
                    selected.add((shortId != null ? shortId : L.t("(no id)", "(sin id)")) + (label.length() > 0 ? "  «" + label + "»" : ""));
                }
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null) queue.add(c);
                }
            }
        } catch (Exception ignored) {
        }

        StringBuilder sb = new StringBuilder();
        sb.append(new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()))
                .append("  ·  ").append(ids.size()).append(" IDs\n");
        if (!selected.isEmpty()) {
            sb.append(L.t("Selected (active tab):\n", "Seleccionado (pestaña activa):\n"));
            for (String s : selected) sb.append("  ").append(s).append('\n');
        }
        sb.append(L.t("Visible IDs:\n", "IDs visibles:\n"));
        for (String s : ids) sb.append("  ").append(s).append('\n');

        getSharedPreferences(Diagnostics.PREFS, MODE_PRIVATE).edit()
                .putString(pkg, sb.toString())
                .putLong(pkg + Diagnostics.TIME_SUFFIX, System.currentTimeMillis())
                .apply();
    }

    @Override
    public void onInterrupt() {
        if (curtain != null) curtain.hide();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (curtain != null) curtain.hide();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (curtain != null) curtain.hide();
        if (notice != null) notice.destroy();
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(this);
        super.onDestroy();
    }
}
