package com.phonecam.viewer;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** The last {@value #MAX_LINES} timestamped lines, for support. Thread safe, pure Java. */
final class SessionLog implements LogSink {

    static final int MAX_LINES = 200;

    private final ArrayDeque<String> lines = new ArrayDeque<String>();
    private final SimpleDateFormat time = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    @Override
    public synchronized void log(String line) {
        lines.addLast(time.format(new Date()) + "  " + line);
        while (lines.size() > MAX_LINES) lines.removeFirst();
    }

    synchronized boolean isEmpty() {
        return lines.isEmpty();
    }

    synchronized String text() {
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        return sb.toString();
    }
}
