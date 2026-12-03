package com.phonecam.cctv;

import com.phonecam.protocol.Protocol;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Answers the viewer's UDP discovery broadcast (docs/PROTOCOL.md section 2b).
 * Pure Java so it can be tested on a desktop JVM.
 */
public final class DiscoveryResponder {

    private final int udpPort;
    private final int httpPort;
    private final boolean passwordSet;
    private final String name;

    private volatile boolean running;
    private volatile DatagramSocket socket;

    public DiscoveryResponder(int httpPort, boolean passwordSet, String name) {
        this(Protocol.DISCOVERY_PORT, httpPort, passwordSet, name);
    }

    public DiscoveryResponder(int udpPort, int httpPort, boolean passwordSet, String name) {
        this.udpPort = udpPort;
        this.httpPort = httpPort;
        this.passwordSet = passwordSet;
        this.name = name == null ? "" : name;
    }

    /** Returns false (and does nothing) if the UDP port could not be bound. */
    public boolean start() {
        try {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(udpPort));
            socket = s;
        } catch (Exception e) {
            return false;
        }
        running = true;
        Thread t = new Thread(this::loop, "discovery-udp");
        t.setDaemon(true);
        t.start();
        return true;
    }

    public void stop() {
        running = false;
        DatagramSocket s = socket;
        if (s != null) s.close();
    }

    private void loop() {
        DatagramSocket s = socket;
        byte[] buf = new byte[256];
        byte[] reply = Protocol.buildDiscoveryReply(httpPort, passwordSet, name)
                .getBytes(StandardCharsets.US_ASCII);
        while (running) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                String text = new String(p.getData(), 0, p.getLength(), StandardCharsets.US_ASCII)
                        .trim();
                if (Protocol.DISCOVERY_REQUEST.equals(text)) {
                    s.send(new DatagramPacket(reply, reply.length, p.getSocketAddress()));
                }
            } catch (Exception e) {
                if (!running) return;
                // transient send/receive problem: keep listening
            }
        }
    }
}
