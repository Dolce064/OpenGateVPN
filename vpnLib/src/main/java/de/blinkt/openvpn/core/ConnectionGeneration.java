package de.blinkt.openvpn.core;

/** Process-local ownership token; a missing token never authorizes an engine event. */
public final class ConnectionGeneration {
    private String current;
    public synchronized void begin(String id) {
        if (id == null || id.isEmpty()) throw new IllegalArgumentException("Missing generation");
        current = id;
    }
    public synchronized String current() { return current; }
    public synchronized boolean accepts(String origin) {
        return origin != null && origin.equals(current);
    }
    public synchronized void invalidate() { current = null; }
}
