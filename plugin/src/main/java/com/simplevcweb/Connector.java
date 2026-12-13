package com.simplevcweb;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Keeps this server connected to its simple-vc-web.com address.
 * It runs Cloudflare's small "cloudflared" program with the token from simple-vc-web.com.
 * The program is downloaded the first time. If it stops, it gets started again.
 */
final class Connector {
    enum State { OFF, STARTING, CONNECTED, FAILED }


    private final Logger log;
    private final File folder;
    private final Consumer<Boolean> onChange;
    private final String protocol;
    private volatile Process process;
    private volatile String token;
    private volatile State state = State.OFF;
    private volatile boolean stopping;

    private int failures;
    private final Deque<String> recent = new ArrayDeque<>();
    private Thread watchdog;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).connectTimeout(Duration.ofSeconds(15)).build();

    Connector(Logger log, File folder, String protocol, Consumer<Boolean> onChange) {
        this.log = log;
        this.folder = folder;
        this.protocol = protocol == null ? "auto" : protocol.toLowerCase(Locale.ROOT);
        this.onChange = onChange;
    }

    State state() { return state; }
    boolean connected() { return state == State.CONNECTED; }

    List<String> recentOutput() {
        synchronized (recent) { return new ArrayList<>(recent); }
    }

    void start(String token) {
        this.token = token;
        stopping = false;
        state = State.STARTING;
        watchdog = new Thread(this::run, "svw-tunnel");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    void stop() {
        stopping = true;
        Process p = process;
        if (p != null) {
            p.descendants().forEach(ProcessHandle::destroy);
            p.destroy();
            try {
                if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly();
            } catch (InterruptedException ignored) { }
        }
        if (watchdog != null) watchdog.interrupt();
        state = State.OFF;
    }

    /** Stops the program so it gets started again fresh. */
    void restart() {
        Process p = process;
        if (p != null) {
            p.descendants().forEach(ProcessHandle::destroy);
            p.destroy();
        }
    }

    private static String binaryName() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String a = arch.contains("aarch64") || arch.contains("arm64") ? "arm64" : arch.contains("arm") ? "arm" : arch.contains("86") && !arch.contains("64") ? "386" : "amd64";
        if (os.contains("win")) return "cloudflared-windows-" + a + ".exe";
        if (os.contains("mac")) return "cloudflared-darwin-" + a + ".tgz";
        return "cloudflared-linux-" + a;
    }

    private File ensureBinary() throws Exception {
        String name = binaryName();
        if (name.endsWith(".tgz")) throw new IOException("macOS servers need cloudflared installed by hand; set address.public-url instead");
        File bin = new File(folder, name.endsWith(".exe") ? "cloudflared.exe" : "cloudflared");
        if (bin.isFile() && bin.length() > 1_000_000) {
            bin.setExecutable(true);
            return bin;
        }
        log.info("Downloading cloudflared (one time, about 40 MB) to connect your voice address...");
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://github.com/cloudflare/cloudflared/releases/latest/download/" + name))
                .timeout(Duration.ofMinutes(5)).header("User-Agent", "SimpleVCWeb").build();
        File tmp = new File(folder, bin.getName() + ".part");
        HttpResponse<java.nio.file.Path> res = http.send(req, HttpResponse.BodyHandlers.ofFile(tmp.toPath()));
        if (res.statusCode() != 200 || tmp.length() < 1_000_000) {
            tmp.delete();
            throw new IOException("download failed (HTTP " + res.statusCode() + ")");
        }
        Files.move(tmp.toPath(), bin.toPath(), StandardCopyOption.REPLACE_EXISTING);
        if (!bin.setExecutable(true)) log.warning("Couldn't mark cloudflared as runnable. Your host may not allow running programs.");
        return bin;
    }

    private void remember(String line) {
        synchronized (recent) {
            recent.addLast(line);
            while (recent.size() > 30) recent.removeFirst();
        }
    }

    private void run() {
        File bin;
        try {
            bin = ensureBinary();
        } catch (Exception e) {
            log.severe("Couldn't get cloudflared: " + e.getMessage());
            remember("download failed: " + e.getMessage());
            state = State.FAILED;
            return;
        }
        long backoff = 10_000;
        while (!stopping) {
            long started = System.currentTimeMillis();
            try {
                List<String> cmd = new ArrayList<>(List.of(bin.getAbsolutePath(), "tunnel", "--no-autoupdate"));
                if (protocol.equals("http2") || protocol.equals("quic")) { cmd.add("--protocol"); cmd.add(protocol); }
                cmd.add("run");
                ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).directory(folder);
                pb.environment().put("HOME", folder.getAbsolutePath());
                pb.environment().put("TUNNEL_TOKEN", token);   // passed this way so it doesn't show up in the process list
                Process p = pb.start();
                process = p;
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        remember(line);
                        if (line.contains("Registered tunnel connection") && state != State.CONNECTED) {
                            state = State.CONNECTED;
                            failures = 0;
                            log.info("Voice address connected.");
                            onChange.accept(true);
                        }
                    }
                }
                p.waitFor();
            } catch (Exception e) {
                remember("couldn't run cloudflared: " + e.getMessage());
                log.warning("Couldn't run cloudflared: " + e.getMessage());
            }
            if (stopping) break;
            boolean was = state == State.CONNECTED;
            failures++;
            if (System.currentTimeMillis() - started > 120_000) backoff = 10_000;
            state = failures >= 3 && !was ? State.FAILED : State.STARTING;
            log.warning("Voice address disconnected. Trying again in " + backoff / 1000 + "s.");
            if (was) onChange.accept(false);
            try { Thread.sleep(backoff); } catch (InterruptedException e) { break; }
            backoff = Math.min(300_000, backoff * 2);
        }
    }

    /** True if the voice address answers. Run this off the main thread. */
    boolean healthy(String url) {
        if (url == null) return false;
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url + "/health")).timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 && r.body().startsWith("ok");
        } catch (Exception e) {
            return false;
        }
    }
}
