package de.blinkt.openvpn.core;

/** Limits periodic traffic notifications; connection state changes bypass this policy. */
public final class NotificationUpdatePolicy {
    public static final long INTERACTIVE_INTERVAL_MS = 10_000L;
    public static final long BACKGROUND_INTERVAL_MS = 60_000L;

    private NotificationUpdatePolicy() {}

    public static boolean due(long now, long last, boolean interactive) {
        if (now < 0) return false;
        if (last < 0 || now < last) return true;
        return now - last >= (interactive ? INTERACTIVE_INTERVAL_MS : BACKGROUND_INTERVAL_MS);
    }
}
