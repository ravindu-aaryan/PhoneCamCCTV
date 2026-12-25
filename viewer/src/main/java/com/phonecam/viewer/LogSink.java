package com.phonecam.viewer;

/** Receives session log lines. Must be callable from any thread. */
public interface LogSink {
    void log(String line);
}
