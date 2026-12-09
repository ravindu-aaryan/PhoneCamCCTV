package com.phonecam.protocol;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Tests FirebaseRest against in-process fake servers (test sources only; not shipped). */
public final class FirebaseRestTest {

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static String body(HttpExchange ex) throws IOException {
        InputStream in = ex.getRequestBody();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[1024];
        int n;
        while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void reply(HttpExchange ex, int code, String text) throws IOException {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
        if (b.length > 0) {
            OutputStream os = ex.getResponseBody();
            os.write(b);
            os.close();
        }
        ex.close();
    }

    private static HttpServer server(HttpHandler h) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", h);
        s.setExecutor(Executors.newCachedThreadPool(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r);
                t.setDaemon(true);
                return t;
            }
        }));
        s.start();
        return s;
    }

    private static String url(HttpServer s) {
        return "http://127.0.0.1:" + s.getAddress().getPort();
    }

    /** Collects stream callbacks as "event|path|data" strings. */
    private static final class Collector implements FirebaseRest.Listener {
        final LinkedBlockingQueue<String> events = new LinkedBlockingQueue<String>();
        final List<Exception> errors = new CopyOnWriteArrayList<Exception>();

        @Override
        public void onEvent(String event, String path, String dataJson) {
            events.add(event + "|" + path + "|" + dataJson);
        }

        @Override
        public void onError(Exception e) {
            errors.add(e);
        }

        String next(long ms) throws InterruptedException {
            return events.poll(ms, TimeUnit.MILLISECONDS);
        }
    }

    public static void run() {
        try {
            crud();
            errorsAndRedirect();
            envelope();
            sse();
            sseReconnect();
            sseCancelAndRedirect();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError("FirebaseRestTest: " + e, e);
        }
    }

    // ------------------------------------------------------------------ CRUD

    private static void crud() throws Exception {
        final Map<String, String> tree = new ConcurrentHashMap<String, String>();
        final List<String> log = new CopyOnWriteArrayList<String>();
        HttpServer s = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                String m = ex.getRequestMethod();
                String override = ex.getRequestHeaders().getFirst("X-HTTP-Method-Override");
                if (override != null) m = override;
                String p = ex.getRequestURI().getPath();
                log.add(m + " " + ex.getRequestURI());
                String b = body(ex);
                if (!p.endsWith(".json")) {
                    reply(ex, 404, "no");
                    return;
                }
                String key = p.substring(0, p.length() - 5);
                if (m.equals("PUT")) {
                    tree.put(key, b);
                    reply(ex, 200, b);
                } else if (m.equals("PATCH")) {
                    tree.put(key + "#patch", b);
                    reply(ex, 200, b);
                } else if (m.equals("DELETE")) {
                    tree.remove(key);
                    reply(ex, 200, "null");
                } else {
                    String v = tree.get(key);
                    reply(ex, 200, v == null ? "null" : v);
                }
            }
        });
        try {
            FirebaseRest fb = new FirebaseRest(url(s) + "/");
            check(fb.get("/p/t/cam").equals("null"), "get empty");
            String json = "{\"online\":1,\"name\":" + FirebaseRest.jsonString("Café \"x\"") + "}";
            fb.put("/p/t/cam", json);
            check(fb.get("/p/t/cam").equals(json), "get after put");
            check(tree.get("/p/t/cam").equals(json), "server stored utf-8 intact");
            fb.patch("/p/t/cam", "{\"online\":2}");
            check("{\"online\":2}".equals(tree.get("/p/t/cam#patch")), "patch body");
            check(log.contains("POST /p/t/cam.json") || log.contains("PUT /p/t/cam.json"), "log " + log);
            fb.delete("/p/t/cam");
            check(fb.get("/p/t/cam").equals("null"), "get after delete");
            fb.put("/", "{\"a\":1}");
            check(fb.get("/").equals("{\"a\":1}"), "root path");
            fb.put("no/leading/slash", "1");
            check(fb.get("/no/leading/slash").equals("1"), "path without slash");
            check(FirebaseRest.jsonString("a\"b\\c\n\u0001").equals("\"a\\\"b\\\\c\\n\\u0001\""), "jsonString");
        } finally {
            s.stop(0);
        }
    }

    // ------------------------------------------------------------------ errors, redirects

    private static void errorsAndRedirect() throws Exception {
        final StringBuilder big = new StringBuilder();
        for (int i = 0; i < 500; i++) big.append('x');
        HttpServer denied = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                body(ex);
                reply(ex, ex.getRequestURI().getPath().startsWith("/big") ? 500 : 401,
                        ex.getRequestURI().getPath().startsWith("/big")
                                ? big.toString() : "{\"error\":\"Permission denied\"}");
            }
        });
        try {
            FirebaseRest fb = new FirebaseRest(url(denied));
            try {
                fb.get("/p/t");
                throw new AssertionError("expected 401");
            } catch (FirebaseException e) {
                check(e.httpCode == 401, "code " + e.httpCode);
                check(e.getMessage().contains("Permission denied"), "message " + e.getMessage());
            }
            try {
                fb.put("/p/t", "1");
                throw new AssertionError("expected 401 on put");
            } catch (FirebaseException e) {
                check(e.httpCode == 401, "put code");
            }
            try {
                fb.delete("/big");
                throw new AssertionError("expected 500");
            } catch (FirebaseException e) {
                check(e.httpCode == 500 && e.getMessage().length() < 260, "truncated " + e.getMessage().length());
            }
        } finally {
            denied.stop(0);
        }

        final AtomicInteger hits = new AtomicInteger();
        final List<String> got = new CopyOnWriteArrayList<String>();
        final HttpServer target = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                String b = body(ex);
                hits.incrementAndGet();
                got.add(ex.getRequestMethod() + " " + ex.getRequestURI() + " " + b);
                reply(ex, 200, "\"ok\"");
            }
        });
        HttpServer redir = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                body(ex);
                ex.getResponseHeaders().add("Location", url(target) + ex.getRequestURI());
                ex.sendResponseHeaders(307, -1);
                ex.close();
            }
        });
        try {
            FirebaseRest fb = new FirebaseRest(url(redir));
            check(fb.get("/x/y").equals("\"ok\""), "get via 307");
            fb.put("/x/y", "{\"k\":1}");
            check(got.contains("GET /x/y.json "), "got " + got);
            check(got.contains("PUT /x/y.json {\"k\":1}"), "put body kept across 307: " + got);
        } finally {
            redir.stop(0);
            target.stop(0);
        }

        // redirect loop gives up after 3 hops
        final AtomicInteger loops = new AtomicInteger();
        HttpServer loop = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                loops.incrementAndGet();
                ex.getResponseHeaders().add("Location", ex.getRequestURI().toString());
                ex.sendResponseHeaders(307, -1);
                ex.close();
            }
        });
        try {
            try {
                new FirebaseRest(url(loop)).get("/a");
                throw new AssertionError("loop should fail");
            } catch (FirebaseException e) {
                check(e.httpCode == 307, "loop code");
                check(loops.get() == 4, "hops " + loops.get());
            }
        } finally {
            loop.stop(0);
        }
    }

    // ------------------------------------------------------------------ envelope

    private static void envelope() throws Exception {
        String[] r = FirebaseRest.parseEnvelope("{\"path\":\"/\",\"data\":null}");
        check("/".equals(r[0]) && "null".equals(r[1]), "null data");
        r = FirebaseRest.parseEnvelope("{\"data\":{\"a\":[1,{\"b\":\"}\\\"\"}],\"c\":\"\\\\\"},\"path\":\"/a\\/b\"}");
        check("/a/b".equals(r[0]), "path order " + r[0]);
        check(r[1].equals("{\"a\":[1,{\"b\":\"}\\\"\"}],\"c\":\"\\\\\"}"), "nested " + r[1]);
        r = FirebaseRest.parseEnvelope("{\"path\":\"/s\",\"data\":\"he said \\\"}\\\"\"}");
        check(r[1].equals("\"he said \\\"}\\\"\""), "string " + r[1]);
        r = FirebaseRest.parseEnvelope("{\"path\":\"/n\",\"data\":-12.5e3}");
        check(r[1].equals("-12.5e3"), "number " + r[1]);
        r = FirebaseRest.parseEnvelope(" { \"path\" : \"/t\" , \"data\" : true } ");
        check(r[1].equals("true"), "bool " + r[1]);
        try {
            FirebaseRest.parseEnvelope("{\"path\":\"/x\"}");
            throw new AssertionError("no data");
        } catch (java.io.IOException ok) {
            // expected
        }
    }

    // ------------------------------------------------------------------ SSE

    private static final String NESTED = "{\"x\":\"a\\\"}b\",\"y\":{\"z\":[\"}\",\"{\"]},\"w\":\"\\\\\"}";

    private static void sse() throws Exception {
        final AtomicInteger conns = new AtomicInteger();
        final String script =
                ": comment line\n\n"
                + "event: put\ndata: {\"path\":\"/\",\"data\":{\"cam\":1}}\n\n"
                + "event: keep-alive\ndata: null\n\n"
                + ":another comment\n"
                + "event: put\r\ndata: {\"path\":\"/abc\",\"data\":" + NESTED + "}\r\n\r\n"
                + "event: patch\ndata:{\"path\":\"/abc\",\"data\":{\"k\":\"v\"}}\n\n"
                + "event: put\ndata: {\"path\":\"/m\",\ndata: \"data\":\n"
                + "data: 7}\n\n";
        final java.util.concurrent.atomic.AtomicBoolean accept = new java.util.concurrent.atomic.AtomicBoolean();
        HttpServer s = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                conns.incrementAndGet();
                String a = ex.getRequestHeaders().getFirst("Accept");
                if ("text/event-stream".equals(a) && ex.getRequestURI().getPath().equals("/p/t/res/s1.json")) {
                    accept.set(true);
                }
                ex.getResponseHeaders().add("Content-Type", "text/event-stream");
                ex.sendResponseHeaders(200, 0);
                OutputStream os = ex.getResponseBody();
                try {
                    os.write(script.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    // hold open; keep writing until the client goes away (max ~10 s)
                    for (int i = 0; i < 200; i++) {
                        Thread.sleep(50);
                        os.write("event: put\ndata: {\"path\":\"/late\",\"data\":1}\n\n".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                } catch (IOException | InterruptedException e) {
                    // client closed
                }
                ex.close();
            }
        });
        try {
            FirebaseRest fb = new FirebaseRest(url(s));
            Collector c = new Collector();
            FirebaseRest.Stream st = fb.stream("/p/t/res/s1", c);
            check("put|/|{\"cam\":1}".equals(c.next(3000)), "initial put");
            String e2 = c.next(3000);
            check(("put|/abc|" + NESTED).equals(e2), "nested put: " + e2);
            String e3 = c.next(3000);
            check("patch|/abc|{\"k\":\"v\"}".equals(e3), "patch: " + e3);
            String e4 = c.next(3000);
            check("put|/m|\n7".equals(e4) || "put|/m|7".equals(e4), "multiline: " + e4);
            // multi-line data joined with \n gives {"path":"/m",\n"data":\n7} -> data raw "7"
            check("put|/m|7".equals(e4), "multiline raw data: " + e4);
            String e5 = c.next(3000);
            check("put|/late|1".equals(e5), "live: " + e5);
            check(accept.get(), "Accept header + path");
            check(c.errors.isEmpty(), "no errors " + c.errors);
            long t0 = System.nanoTime();
            st.close();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            check(ms < 500, "close took " + ms + " ms");
            c.events.clear();
            Thread.sleep(400);
            check(c.events.isEmpty(), "no callbacks after close: " + c.events);
            check(c.errors.isEmpty(), "no errors after close " + c.errors);
            check(conns.get() == 1, "single connection " + conns.get());
            st.close(); // idempotent
        } finally {
            s.stop(0);
        }
    }

    private static void sseReconnect() throws Exception {
        final AtomicInteger conns = new AtomicInteger();
        HttpServer s = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                int n = conns.incrementAndGet();
                ex.sendResponseHeaders(200, 0);
                OutputStream os = ex.getResponseBody();
                os.write(("event: put\ndata: {\"path\":\"/\",\"data\":{\"gen\":" + n + "}}\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                os.flush();
                if (n == 1) {
                    ex.close(); // server ends the stream
                    return;
                }
                try {
                    for (int i = 0; i < 200; i++) {
                        Thread.sleep(50);
                        os.write(": hb\n\n".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                } catch (IOException | InterruptedException e) {
                    // closed
                }
                ex.close();
            }
        });
        try {
            Collector c = new Collector();
            FirebaseRest.Stream st = new FirebaseRest(url(s)).stream("/p/t/req", c);
            check("put|/|{\"gen\":1}".equals(c.next(3000)), "gen 1");
            long t0 = System.nanoTime();
            String second = c.next(5000);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            check("put|/|{\"gen\":2}".equals(second), "gen 2: " + second);
            check(ms >= 800 && ms < 3000, "reconnect back-off ~1 s, was " + ms);
            st.close();
        } finally {
            s.stop(0);
        }

        // HTTP error on stream: onError, keeps retrying, close stops it
        final AtomicInteger errConns = new AtomicInteger();
        HttpServer e = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                errConns.incrementAndGet();
                reply(ex, 401, "Permission denied");
            }
        });
        try {
            Collector c = new Collector();
            FirebaseRest.Stream st = new FirebaseRest(url(e)).stream("/p/t", c);
            long end = System.currentTimeMillis() + 3000;
            while (c.errors.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(20);
            check(!c.errors.isEmpty(), "error delivered");
            check(c.errors.get(0) instanceof FirebaseException
                    && ((FirebaseException) c.errors.get(0)).httpCode == 401, "401 error");
            long t0 = System.nanoTime();
            st.close(); // interrupts the back-off sleep
            check((System.nanoTime() - t0) / 1_000_000 < 500, "close during back-off");
            int n = errConns.get();
            Thread.sleep(1500);
            check(errConns.get() == n, "no reconnect after close");
        } finally {
            e.stop(0);
        }
    }

    private static void sseCancelAndRedirect() throws Exception {
        final AtomicInteger conns = new AtomicInteger();
        final HttpServer target = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                conns.incrementAndGet();
                ex.sendResponseHeaders(200, 0);
                OutputStream os = ex.getResponseBody();
                os.write(("event: put\ndata: {\"path\":\"/\",\"data\":\"hi\"}\n\n"
                        + "event: cancel\ndata: \"Permission denied\"\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                os.flush();
                ex.close();
            }
        });
        HttpServer redir = server(new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws IOException {
                ex.getResponseHeaders().add("Location", url(target) + ex.getRequestURI());
                ex.sendResponseHeaders(307, -1);
                ex.close();
            }
        });
        try {
            Collector c = new Collector();
            FirebaseRest.Stream st = new FirebaseRest(url(redir)).stream("/p/t/req", c);
            check("put|/|\"hi\"".equals(c.next(3000)), "put via redirect");
            check("cancel|null|\"Permission denied\"".equals(c.next(3000)), "cancel delivered");
            Thread.sleep(1500);
            check(conns.get() == 1, "cancel stops the stream, conns=" + conns.get());
            check(c.events.isEmpty(), "nothing more");
            st.close();
        } finally {
            redir.stop(0);
            target.stop(0);
        }
    }
}
