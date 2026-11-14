package dev.tvlink.injector;

import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * Long-lived input injector started on the TV by the phone app:
 * {@code CLASSPATH=/data/local/tmp/tvlink-injector.dex app_process / dev.tvlink.injector.Injector}
 *
 * It runs as the shell user, which holds INJECT_EVENTS, so it can call the hidden
 * InputManager#injectInputEvent directly. That avoids starting a new `input` process (a whole VM)
 * for every key press, which is what makes `adb shell input keyevent` feel laggy on slow TVs.
 *
 * Protocol, one command per line on stdin:
 *   p           -> replies "pong" (keep-alive / liveness)
 *   k CODE      -> key press (down + up)
 *   l CODE      -> long press
 *   t TEXT      -> type text that maps to the virtual keyboard (ASCII); replies "ERR text" otherwise
 * Prints "READY" once initialized, or "FAIL ..." and exits.
 * Exits when stdin closes, so the process never outlives the phone's connection.
 */
public final class Injector {
    // Same mode as the `input` command: wait until the focused app has handled each event.
    // ASYNC drops keys when focus moves mid-burst (e.g. the first typed letter pops up the IME).
    private static final int INJECT_MODE_WAIT_FOR_FINISH = 2;
    private static final long LONG_PRESS_MS = 700;
    private static final long TICK_MS = 5_000;

    private static Object inputManager;
    private static Method injectInputEvent;
    private static KeyCharacterMap charMap;

    public static void main(String[] args) {
        try {
            init();
        } catch (Throwable t) {
            reply("FAIL " + t);
            System.exit(1);
        }
        reply("READY");
        startTicking();
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
            String line;
            while ((line = in.readLine()) != null) {
                try {
                    handle(line);
                } catch (Throwable t) {
                    reply("ERR " + t);
                }
            }
        } catch (Throwable t) {
            reply("FAIL " + t);
        }
        System.exit(0);
    }

    private static void init() throws Exception {
        try {
            Looper.prepareMainLooper();
        } catch (Throwable ignored) {
            // Already prepared, or not needed on this Android version.
        }
        Object manager;
        try {
            // Android 14+: injectInputEvent moved to InputManagerGlobal.
            Class<?> global = Class.forName("android.hardware.input.InputManagerGlobal");
            manager = global.getMethod("getInstance").invoke(null);
        } catch (ClassNotFoundException e) {
            Class<?> legacy = Class.forName("android.hardware.input.InputManager");
            manager = legacy.getDeclaredMethod("getInstance").invoke(null);
        }
        inputManager = manager;
        injectInputEvent = manager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
        charMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
    }

    /**
     * Writes "tick" every few seconds. If the phone vanished without closing the connection (its
     * system killed the app's network), the old TV's adbd keeps that connection as alive and ignores
     * every new handshake. Sending data is what makes the TV notice: the phone answers with a reset,
     * and adbd drops the dead connection, so the phone can connect again within seconds.
     */
    private static void startTicking() {
        Thread ticker = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(TICK_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    reply("tick");
                }
            }
        }, "tick");
        ticker.setDaemon(true);
        ticker.start();
    }

    private static void handle(String line) throws Exception {
        if (line.isEmpty()) return;
        char op = line.charAt(0);
        String arg = line.length() > 2 ? line.substring(2) : "";
        switch (op) {
            case 'p':
                reply("pong");
                break;
            case 'k':
                press(Integer.parseInt(arg.trim()));
                break;
            case 'l':
                longPress(Integer.parseInt(arg.trim()));
                break;
            case 't':
                type(arg);
                break;
            default:
                reply("ERR unknown " + line);
        }
    }

    private static void press(int code) throws Exception {
        long now = SystemClock.uptimeMillis();
        inject(key(now, now, KeyEvent.ACTION_DOWN, code, 0, 0));
        inject(key(now, now, KeyEvent.ACTION_UP, code, 0, 0));
    }

    private static void longPress(int code) throws Exception {
        long down = SystemClock.uptimeMillis();
        inject(key(down, down, KeyEvent.ACTION_DOWN, code, 0, 0));
        Thread.sleep(LONG_PRESS_MS);
        long now = SystemClock.uptimeMillis();
        inject(key(down, now, KeyEvent.ACTION_DOWN, code, 1, KeyEvent.FLAG_LONG_PRESS));
        inject(key(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0));
    }

    private static void type(String text) throws Exception {
        KeyEvent[] events = charMap.getEvents(text.toCharArray());
        if (events == null) {
            reply("ERR text");
            return;
        }
        for (KeyEvent e : events) {
            KeyEvent stamped = KeyEvent.changeTimeRepeat(e, SystemClock.uptimeMillis(), 0);
            stamped.setSource(InputDevice.SOURCE_KEYBOARD);
            inject(stamped);
        }
    }

    private static KeyEvent key(long downTime, long eventTime, int action, int code, int repeat, int flags) {
        return new KeyEvent(downTime, eventTime, action, code, repeat, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD);
    }

    private static void inject(InputEvent event) throws Exception {
        Object ok = injectInputEvent.invoke(inputManager, event, INJECT_MODE_WAIT_FOR_FINISH);
        if (Boolean.FALSE.equals(ok)) reply("ERR inject");
    }

    private static synchronized void reply(String s) {
        System.out.println(s);
        System.out.flush();
    }
}
