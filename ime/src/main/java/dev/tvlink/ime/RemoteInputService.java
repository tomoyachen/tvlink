package dev.tvlink.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.PackageManager;
import android.inputmethodservice.AbstractInputMethodService.AbstractInputMethodImpl;
import android.inputmethodservice.InputMethodService;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.text.InputType;
import android.util.Base64;
import android.util.Log;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.List;

/**
 * "TVLink 远程输入": the TV's keyboard while the phone is connected. It has no keyboard of its own;
 * it tells the phone when a text field gains focus and writes what the phone types into that field.
 *
 * The phone connects over adb to localabstract:tvlink_ime. Line protocol, UTF-8, text in base64:
 *   phone -> TV:  PREV <ime id>   the TV's own keyboard, restored when the phone goes away
 *                 SET <b64>       replace the focused field's text
 *                 ENTER           the field's action (search / go / done) or Enter
 *                 BYE             switch back to the TV's own keyboard now
 *                 APPS <id>       list installed apps (see sendApps)
 *   TV -> phone:  FOCUS <inputType> <imeOptions> <b64 current text>
 *                 BLUR
 *
 * If the phone disconnects without BYE (Wi-Fi drop, app killed), the TV's own keyboard comes back
 * after RESTORE_DELAY_MS so the TV is never left without a working keyboard.
 */
public final class RemoteInputService extends InputMethodService {
    private static final String TAG = "TVLinkIme";
    private static final String SOCKET_NAME = "tvlink_ime";
    private static final long RESTORE_DELAY_MS = 15_000;
    private static final long BIND_RETRY_MS = 500;
    private static final int UID_ROOT = 0;
    private static final int UID_SHELL = 2000;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable restoreIfAlone = new Runnable() {
        @Override
        public void run() {
            if (out == null) switchToPrevious();
        }
    };

    private volatile LocalServerSocket server;
    private volatile LocalSocket client;
    private volatile boolean destroyed;
    private volatile OutputStream out;
    /**
     * The token from the system's latest attachToken. On Android < 9 a service instance that the
     * system unbinds and rebinds keeps its first token internally, so switching back to the TV's
     * keyboard with that stale token is ignored ("Ignoring setInputMethod ... token").
     */
    private volatile IBinder latestToken;
    private EditorInfo editor;
    private SharedPreferences prefs;

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("ime", Context.MODE_PRIVATE);
        Thread acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "tvlink-ime-server");
        acceptor.setDaemon(true);
        acceptor.start();
        // Active without a phone (e.g. the TV rebooted): hand the keyboard back.
        main.postDelayed(restoreIfAlone, RESTORE_DELAY_MS);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        // Release the socket name right away. On older Android, close() alone does not wake a thread
        // blocked in accept(), so the name stays bound and the next instance gets "Address already in use".
        LocalServerSocket s = server;
        if (s != null) {
            try {
                Os.shutdown(s.getFileDescriptor(), OsConstants.SHUT_RDWR);
            } catch (Exception ignored) {
            }
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        LocalSocket c = client;
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
        super.onDestroy();
    }

    @Override
    public AbstractInputMethodImpl onCreateInputMethodInterface() {
        return new TokenTrackingImpl();
    }

    private final class TokenTrackingImpl extends InputMethodImpl {
        @Override
        public void attachToken(IBinder token) {
            latestToken = token;
            super.attachToken(token);
        }
    }

    // ---- focus tracking -------------------------------------------------------------------

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        boolean isText = attribute != null && (attribute.inputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_NULL;
        editor = isText ? attribute : null;
        if (isText) sendFocus(attribute);
    }

    /** FOCUS for [field]; a password field's existing text is not sent off the TV. */
    private void sendFocus(EditorInfo field) {
        CharSequence text = isPassword(field.inputType) ? "" : currentText();
        send("FOCUS " + field.inputType + " " + field.imeOptions + " " + b64(text));
    }

    private static boolean isPassword(int inputType) {
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        switch (inputType & InputType.TYPE_MASK_CLASS) {
            case InputType.TYPE_CLASS_TEXT:
                return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                        || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                        || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
            case InputType.TYPE_CLASS_NUMBER:
                return variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
            default:
                return false;
        }
    }

    @Override
    public void onFinishInput() {
        if (editor != null) send("BLUR");
        editor = null;
        super.onFinishInput();
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        return false;
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;
    }

    // ---- commands from the phone (main thread) -------------------------------------------

    private void handle(String line) {
        int space = line.indexOf(' ');
        String command = space < 0 ? line : line.substring(0, space);
        String arg = space < 0 ? "" : line.substring(space + 1);
        if ("PREV".equals(command)) {
            prefs.edit().putString("previous", arg).apply();
        } else if ("SET".equals(command)) {
            replaceText(new String(Base64.decode(arg, Base64.NO_WRAP), UTF8));
        } else if ("ENTER".equals(command)) {
            enter();
        } else if ("BYE".equals(command)) {
            switchToPrevious();
        } else if ("APPS".equals(command)) {
            final String id = arg;
            Thread lister = new Thread(new Runnable() {
                @Override
                public void run() {
                    sendApps(id);
                }
            }, "tvlink-ime-apps");
            lister.setDaemon(true);
            lister.start();
        }
    }

    /** The launcher the Home key opens, or null if none is set as default (the system would ask). */
    private static String defaultHome(PackageManager pm) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo info = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (info == null || info.activityInfo == null) return null;
            String pkg = info.activityInfo.packageName;
            return "android".equals(pkg) ? null : pkg; // "android" = the chooser, i.e. no default
        } catch (RuntimeException e) {
            return null;
        }
    }

    private final Object appsLock = new Object();

    /**
     * Lists installed apps with their real labels for the phone's app manager (adb alone cannot read
     * labels on old Android): APPS_BEGIN <id>, then one line per app
     * APP <package> <system 0|1> <enabled 0|1> <b64 label>, then HOME <package> for the default
     * launcher (if any), then APPS_END <id>. The id lets the phone ignore the late reply to a request
     * it gave up on; replies never interleave.
     */
    private void sendApps(String id) {
        synchronized (appsLock) {
            send("APPS_BEGIN " + id);
            listApps();
            send("APPS_END " + id);
        }
    }

    private void listApps() {
        PackageManager pm = getPackageManager();
        int matchDisabled = 0x200; // GET_DISABLED_COMPONENTS / MATCH_DISABLED_COMPONENTS
        List<ApplicationInfo> apps;
        try {
            apps = pm.getInstalledApplications(matchDisabled);
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot list apps", e);
            return;
        }
        for (ApplicationInfo app : apps) {
            boolean system = (app.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
            CharSequence label;
            try {
                label = app.loadLabel(pm);
            } catch (RuntimeException e) {
                label = app.packageName;
            }
            send("APP " + app.packageName + " " + (system ? 1 : 0) + " " + (app.enabled ? 1 : 0) + " " + b64(label));
        }
        String home = defaultHome(pm);
        if (home != null) send("HOME " + home);
    }

    private CharSequence currentText() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return "";
        CharSequence before = ic.getTextBeforeCursor(4096, 0);
        CharSequence after = ic.getTextAfterCursor(4096, 0);
        return (before == null ? "" : before.toString()) + (after == null ? "" : after.toString());
    }

    private void replaceText(String text) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || editor == null) return;
        ic.beginBatchEdit();
        CharSequence before = ic.getTextBeforeCursor(4096, 0);
        CharSequence after = ic.getTextAfterCursor(4096, 0);
        ic.deleteSurroundingText(before == null ? 0 : before.length(), after == null ? 0 : after.length());
        ic.commitText(text, 1);
        ic.endBatchEdit();
    }

    private void enter() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        int action = editor == null ? EditorInfo.IME_ACTION_NONE : editor.imeOptions & EditorInfo.IME_MASK_ACTION;
        boolean hasAction = action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED
                && (editor.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0;
        if (hasAction) {
            ic.performEditorAction(action);
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER);
        }
    }

    /** Gives the TV its own keyboard back: the one the phone reported, else the last one used. */
    private void switchToPrevious() {
        String previous = prefs.getString("previous", null);
        IBinder token = latestToken != null ? latestToken : getWindow().getWindow().getAttributes().token;
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (previous != null && !previous.isEmpty()) {
            try {
                if (Build.VERSION.SDK_INT >= 28) {
                    switchInputMethod(previous);
                } else {
                    //noinspection deprecation
                    imm.setInputMethod(token, previous);
                }
                return;
            } catch (RuntimeException e) {
                Log.w(TAG, "could not switch back to " + previous, e);
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                switchToPreviousInputMethod();
            } else {
                //noinspection deprecation
                imm.switchToLastInputMethod(token);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "could not switch to the last input method", e);
        }
    }

    // ---- socket ---------------------------------------------------------------------------

    private void acceptLoop() {
        // The previous instance may still hold the name for a moment; keep trying until it is free.
        boolean warned = false;
        while (!destroyed) {
            try {
                server = new LocalServerSocket(SOCKET_NAME);
                if (warned) Log.i(TAG, "listening on " + SOCKET_NAME + " after retrying");
                break;
            } catch (IOException e) {
                if (!warned) Log.w(TAG, "cannot listen on " + SOCKET_NAME + " yet, retrying", e);
                warned = true;
                try {
                    Thread.sleep(BIND_RETRY_MS);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
        if (destroyed) {
            closeQuietly(server);
            return;
        }
        while (!destroyed) {
            LocalSocket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                return; // server closed in onDestroy
            }
            serve(socket);
        }
    }

    private void serve(LocalSocket socket) {
        client = socket;
        try {
            int uid = socket.getPeerCredentials().getUid();
            if (uid != UID_SHELL && uid != UID_ROOT) {
                Log.w(TAG, "rejected connection from uid " + uid);
                socket.close();
                return;
            }
            out = socket.getOutputStream();
            main.removeCallbacks(restoreIfAlone);
            main.post(new Runnable() {
                @Override
                public void run() {
                    // A field may already be focused when the phone (re)connects.
                    if (editor != null) sendFocus(editor);
                }
            });
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF8));
            String line;
            while ((line = in.readLine()) != null) {
                final String command = line;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        handle(command);
                    }
                });
            }
        } catch (IOException e) {
            Log.d(TAG, "phone disconnected", e);
        } finally {
            client = null;
            out = null;
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            main.postDelayed(restoreIfAlone, RESTORE_DELAY_MS);
        }
    }

    private void send(String line) {
        OutputStream stream = out;
        if (stream == null) return;
        try {
            synchronized (this) {
                stream.write((line + "\n").getBytes(UTF8));
                stream.flush();
            }
        } catch (IOException e) {
            Log.d(TAG, "send failed", e);
        }
    }

    private static void closeQuietly(LocalServerSocket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private static String b64(CharSequence text) {
        return Base64.encodeToString(text.toString().getBytes(UTF8), Base64.NO_WRAP);
    }
}
