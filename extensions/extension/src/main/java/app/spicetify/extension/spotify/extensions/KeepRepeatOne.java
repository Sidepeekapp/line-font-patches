package app.spicetify.extension.spotify.extensions;

import android.content.Context;
import android.util.Log;

/**
 * Keep repeat one: Spotify turns repeat one off when the user switches songs (next, previous, or
 * tapping another song). While the user wants repeat one, this turns it back on for the new song.
 * <p>
 * It reads the user's wish from the player state: repeat one seen on means wanted. Repeat one seen
 * off on the same song is either the user tapping the repeat button or the first half of a switch,
 * so the decision waits for the next song: one that arrives within {@link #SWITCH_WINDOW_MILLIS}
 * was a switch, and gets repeat one back; one that arrives later played on its own after the user
 * turned repeat one off, and ends the wish. A new song that arrives with repeat one already off
 * and no such wait was a switch too.
 * <p>
 * Threading: {@link #onState} arrives on the player bridge thread, switches on the UI thread;
 * {@link Decider} is the one synchronized gate.
 */
public final class KeepRepeatOne {
    /** How long after repeat one goes off on the same song a switch can still follow. */
    static final long SWITCH_WINDOW_MILLIS = 3000;

    private static final String SET_REPEATING_TRACK = "SetRepeatingTrack";
    private static final Decider DECIDER = new Decider();
    private static final PlayerBridge.StateListener LISTENER = KeepRepeatOne::onState;

    private KeepRepeatOne() {}

    static void register() {
        Extensions.onSwitch(Extensions.KEEP_REPEAT_ONE, KeepRepeatOne::onSwitch);
    }

    private static void onSwitch(Context context, boolean on) {
        if (!on) {
            PlayerBridge.removeStateListener(LISTENER);
            DECIDER.reset();
            workingCommand = -1;
            return;
        }
        if (!Extensions.isOn(context, Extensions.KEEP_REPEAT_ONE)) return; // lost a race with another switch
        PlayerBridge.addStateListener(LISTENER);
        Esperanto.PlayerState state = PlayerBridge.lastState();
        if (state != null) onState(state);
    }

    /** On the player bridge thread. */
    private static void onState(Esperanto.PlayerState state) {
        try {
            Context context = Extensions.appContext();
            if (context == null || !Extensions.isOn(context, Extensions.KEEP_REPEAT_ONE)) return;
            String track = state.trackUid != null ? state.trackUid : state.trackUri;
            if (DECIDER.onState(track, state.repeatingTrack, state.advertisement, System.currentTimeMillis())) {
                restore();
            }
        } catch (Throwable e) {
            Log.w("Spicetify", "Keep repeat one couldn't process a player state", e);
        }
    }

    /**
     * The commands that turn repeat one on, in the order tried: 9.2.4.2644 has {@code SetOptions};
     * {@code SetRepeatingTrack} is the older, single-purpose one. The first that works is remembered.
     */
    static final String[] COMMANDS = {"SetOptions", SET_REPEATING_TRACK};
    private static volatile int workingCommand = -1;

    static byte[] commandBody(int index) {
        return index == 0 ? Esperanto.setOptionsRepeatingTrack(true) : Esperanto.setRepeatingTrack(true);
    }

    private static void restore() {
        int known = workingCommand;
        restore(known >= 0 ? known : 0, known >= 0);
    }

    /** Sends command {@code index}; when it fails and {@code last} is false, tries the next one. */
    private static void restore(int index, boolean last) {
        String command = COMMANDS[index];
        boolean finalTry = last || index == COMMANDS.length - 1;
        PlayerBridge.call(Esperanto.CONTEXT_PLAYER, command, commandBody(index), new PlayerBridge.Result() {
            @Override
            public void done(byte[] body) {
                try {
                    int error = Esperanto.parseResult(body);
                    if (error == Esperanto.OK) {
                        workingCommand = index;
                        Extensions.status(Extensions.KEEP_REPEAT_ONE, "換歌後已重新開啟單曲循環");
                    } else {
                        Extensions.status(Extensions.KEEP_REPEAT_ONE, "Spotify 拒絕開啟單曲循環（" + command + " " + error + "）");
                    }
                } catch (Throwable e) {
                    Log.w("Spicetify", "Keep repeat one couldn't read the result", e);
                }
            }

            @Override
            public void failed(String reason) {
                if (!finalTry) {
                    restore(index + 1, false);
                    return;
                }
                if (workingCommand == index) workingCommand = -1; // try them all again next time
                Extensions.status(Extensions.KEEP_REPEAT_ONE, "無法開啟單曲循環：" + command + " " + reason);
            }
        });
    }

    /** The wish and the decision, apart from Spotify so tests can drive it with a clock. */
    static final class Decider {
        private boolean wanted;
        private String lastTrack;
        /** When repeat one went off on {@link #lastTrack}, or -1. */
        private long offAt = -1;

        /** True when repeat one should be turned back on. */
        synchronized boolean onState(String track, boolean repeatingTrack, boolean advertisement, long now) {
            if (track == null || advertisement) return false;
            if (repeatingTrack) {
                wanted = true;
                offAt = -1;
                lastTrack = track;
                return false;
            }
            if (!wanted) {
                lastTrack = track;
                return false;
            }
            if (track.equals(lastTrack)) {
                if (offAt < 0) offAt = now; // wait for the next song to tell a tap from a switch
                return false;
            }
            lastTrack = track;
            boolean turnedOff = offAt >= 0 && now - offAt > SWITCH_WINDOW_MILLIS;
            offAt = -1;
            if (turnedOff) {
                wanted = false;
                return false;
            }
            return true;
        }

        synchronized void reset() {
            wanted = false;
            lastTrack = null;
            offAt = -1;
        }
    }
}
