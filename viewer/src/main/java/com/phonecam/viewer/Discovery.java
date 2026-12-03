package com.phonecam.viewer;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import com.phonecam.protocol.Protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

/** Finds cameras with NSD and UDP broadcast at the same time. Callbacks run on the main thread. */
public class Discovery {
    public interface Listener {
        void onCameraFound(CameraInfo c);

        void onScanFinished();
    }

    static final int SCAN_MS = 3500;
    static final int UDP_LISTEN_MS = 3000;
    static final int UDP_SENDS = 3;
    static final int UDP_SEND_GAP_MS = 500;

    /** Receives UDP replies (called on the scan thread). */
    interface ReplySink {
        void onReply(String host, Protocol.DiscoveryReply reply);
    }

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, CameraInfo> found = new HashMap<String, CameraInfo>();

    private int generation;
    private Listener listener;
    private boolean running;

    private DatagramSocket socket;
    private Thread udpThread;
    private WifiManager.MulticastLock lock;

    private NsdManager nsd;
    private NsdManager.DiscoveryListener nsdListener;
    private final LinkedList<NsdServiceInfo> resolveQueue = new LinkedList<NsdServiceInfo>();
    private boolean resolving;

    private Runnable finishTask;

    public Discovery(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public synchronized void start(Listener l) {
        stop();
        final int gen = ++generation;
        listener = l;
        running = true;
        found.clear();
        startUdp(gen);
        startNsd(gen);
        finishTask = new Runnable() {
            @Override
            public void run() {
                Listener ls;
                synchronized (Discovery.this) {
                    if (gen != generation || !running) return;
                    ls = listener;
                    // The UDP part is done by now; NSD keeps running until stop().
                }
                if (ls != null) ls.onScanFinished();
            }
        };
        main.postDelayed(finishTask, SCAN_MS);
    }

    public synchronized void stop() {
        running = false;
        generation++;
        listener = null;
        if (finishTask != null) {
            main.removeCallbacks(finishTask);
            finishTask = null;
        }
        if (socket != null) {
            socket.close();
            socket = null;
        }
        udpThread = null;
        releaseLock();
        stopNsd();
    }

    // ---- result merging ----

    private void report(final int gen, CameraInfo c) {
        final CameraInfo toSend;
        synchronized (this) {
            if (gen != generation || !running) return;
            CameraInfo old = found.get(c.key());
            if (old != null && (old.authRequired || !c.authRequired)) return;
            found.put(c.key(), c);
            toSend = c.copy();
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener ls;
                synchronized (Discovery.this) {
                    if (gen != generation || !running) return;
                    ls = listener;
                }
                if (ls != null) ls.onCameraFound(toSend);
            }
        });
    }

    // ---- UDP ----

    private void startUdp(final int gen) {
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            final List<InetAddress> targets = new ArrayList<InetAddress>();
            try {
                targets.add(InetAddress.getByName("255.255.255.255"));
            } catch (IOException e) {
                // ignore
            }
            if (wm != null) {
                lock = wm.createMulticastLock("phonecam-discovery");
                lock.setReferenceCounted(false);
                lock.acquire();
                DhcpInfo d = wm.getDhcpInfo();
                if (d != null) {
                    InetAddress b = subnetBroadcast(d.ipAddress, d.netmask);
                    if (b != null && !targets.contains(b)) targets.add(b);
                }
            }
            final DatagramSocket s = new DatagramSocket();
            s.setBroadcast(true);
            socket = s;
            udpThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        udpScan(s, targets, Protocol.DISCOVERY_PORT, new ReplySink() {
                            @Override
                            public void onReply(String host, Protocol.DiscoveryReply r) {
                                CameraInfo c = new CameraInfo(
                                        r.name.length() > 0 ? r.name : host, host, r.port);
                                c.authRequired = r.authRequired;
                                report(gen, c);
                            }
                        });
                    } catch (Exception e) {
                        // socket closed by stop(), or network error: scan just ends
                    } finally {
                        s.close();
                        synchronized (Discovery.this) {
                            if (gen == generation) releaseLock();
                        }
                    }
                }
            }, "phonecam-udp-scan");
            udpThread.setDaemon(true);
            udpThread.start();
        } catch (Exception e) {
            releaseLock();
            if (socket != null) {
                socket.close();
                socket = null;
            }
        }
    }

    private void releaseLock() {
        if (lock != null) {
            try {
                if (lock.isHeld()) lock.release();
            } catch (RuntimeException e) {
                // ignore
            }
            lock = null;
        }
    }

    /** Broadcast address from DhcpInfo ints (little-endian byte order as Android stores them). */
    static InetAddress subnetBroadcast(int ip, int mask) {
        if (ip == 0 || mask == 0) return null;
        int b = (ip & mask) | ~mask;
        byte[] a = new byte[]{(byte) b, (byte) (b >> 8), (byte) (b >> 16), (byte) (b >> 24)};
        try {
            return InetAddress.getByAddress(a);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Sends the request UDP_SENDS times, UDP_SEND_GAP_MS apart, and reports replies until
     * UDP_LISTEN_MS have passed. Returns early with an exception if the socket is closed.
     */
    static void udpScan(DatagramSocket s, List<InetAddress> targets, int port, ReplySink sink)
            throws IOException {
        byte[] req = Protocol.DISCOVERY_REQUEST.getBytes("US-ASCII");
        byte[] buf = new byte[1024];
        long t0 = System.currentTimeMillis();
        int sent = 0;
        while (true) {
            long now = System.currentTimeMillis();
            long elapsed = now - t0;
            if (elapsed >= UDP_LISTEN_MS) break;
            if (sent < UDP_SENDS && elapsed >= (long) sent * UDP_SEND_GAP_MS) {
                for (InetAddress t : targets) {
                    try {
                        s.send(new DatagramPacket(req, req.length, t, port));
                    } catch (IOException e) {
                        if (s.isClosed()) throw e;
                        // e.g. network unreachable for one target: try the others
                    }
                }
                sent++;
                continue;
            }
            long nextEvent = sent < UDP_SENDS ? (long) sent * UDP_SEND_GAP_MS : UDP_LISTEN_MS;
            long wait = Math.max(1, Math.min(nextEvent, UDP_LISTEN_MS) - elapsed);
            s.setSoTimeout((int) wait);
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                s.receive(p);
            } catch (SocketTimeoutException e) {
                continue;
            }
            Protocol.DiscoveryReply r = Protocol.parseDiscoveryReply(
                    new String(p.getData(), 0, p.getLength(), "UTF-8"));
            if (r != null) sink.onReply(p.getAddress().getHostAddress(), r);
        }
    }

    // ---- NSD ----

    private void startNsd(final int gen) {
        try {
            nsd = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            resolveQueue.clear();
            resolving = false;
            nsdListener = new NsdManager.DiscoveryListener() {
                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                }

                @Override
                public void onDiscoveryStarted(String serviceType) {
                }

                @Override
                public void onDiscoveryStopped(String serviceType) {
                }

                @Override
                public void onServiceFound(NsdServiceInfo info) {
                    synchronized (Discovery.this) {
                        if (gen != generation) return;
                        resolveQueue.add(info);
                    }
                    resolveNext(gen);
                }

                @Override
                public void onServiceLost(NsdServiceInfo info) {
                }
            };
            nsd.discoverServices(Protocol.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD,
                    nsdListener);
        } catch (RuntimeException e) {
            nsdListener = null;
        }
    }

    private void resolveNext(final int gen) {
        NsdServiceInfo next;
        NsdManager mgr;
        synchronized (this) {
            if (gen != generation || resolving || resolveQueue.isEmpty() || nsd == null) return;
            next = resolveQueue.removeFirst();
            mgr = nsd;
            resolving = true;
        }
        try {
            mgr.resolveService(next, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                    resolveDone(gen);
                }

                @Override
                public void onServiceResolved(NsdServiceInfo info) {
                    try {
                        InetAddress h = info.getHost();
                        if (h instanceof Inet4Address && info.getPort() > 0) {
                            String name = info.getServiceName();
                            String host = h.getHostAddress();
                            report(gen, new CameraInfo(name != null ? name : host, host,
                                    info.getPort()));
                        }
                    } catch (RuntimeException e) {
                        // ignore this service
                    }
                    resolveDone(gen);
                }
            });
        } catch (RuntimeException e) {
            resolveDone(gen);
        }
    }

    private void resolveDone(int gen) {
        synchronized (this) {
            if (gen != generation) return;
            resolving = false;
        }
        resolveNext(gen);
    }

    private void stopNsd() {
        resolveQueue.clear();
        resolving = false;
        if (nsd != null && nsdListener != null) {
            try {
                nsd.stopServiceDiscovery(nsdListener);
            } catch (RuntimeException e) {
                // not registered / already stopped
            }
        }
        nsd = null;
        nsdListener = null;
    }
}
