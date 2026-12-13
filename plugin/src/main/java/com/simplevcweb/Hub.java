package com.simplevcweb;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Talks to simple-vc-web.com to get this server its own address (like myserver.simple-vc-web.com).
 * The first time, it signs up and saves a key in address.yml. After that, it uses the key to get
 * the tunnel token each time the server starts.
 */
final class Hub {
    record Info(String name, String url, String token, String tag) {}

    private static final Pattern FIELD = Pattern.compile("\"(name|url|token|key|error|tag)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private final Logger log;
    private final String hub;
    private final File file;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    volatile String problem;

    Hub(Logger log, String hubUrl, File dataFolder) {
        this.log = log;
        this.hub = hubUrl.replaceAll("/+$", "");
        this.file = new File(dataFolder, "address.yml");
    }

    /** Turns "My Cool Server!" into "my-cool-server". */
    static String toName(String s) {
        String n = s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (n.length() > 24) n = n.substring(0, 24).replaceAll("-+$", "");
        if (n.length() < 3) n = (n + "-server").replaceAll("^-+", "");
        return n;
    }

    private static String field(String json, String key) {
        Matcher m = FIELD.matcher(json);
        while (m.find()) if (m.group(1).equals(key)) return m.group(2).replace("\\\"", "\"").replace("\\\\", "\\");
        return null;
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(hub + path)).timeout(Duration.ofSeconds(30))
                .header("content-type", "application/json").header("user-agent", "simple-vc-web-plugin")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Gets this server's address and tunnel token. Signs up first if needed. Run this off the main thread. */
    Info connect(String wantedName, int port) {
        problem = null;
        YamlConfiguration saved = file.exists() ? YamlConfiguration.loadConfiguration(file) : new YamlConfiguration();
        String name = saved.getString("name", "");
        String key = saved.getString("key", "");
        try {
            if (!name.isEmpty() && !key.isEmpty()) {
                HttpResponse<String> r = post("/api/start", "{\"name\":" + Json.str(name) + ",\"key\":" + Json.str(key) + ",\"port\":" + port + "}");
                if (r.statusCode() == 200) {
                    String token = field(r.body(), "token"), tag = field(r.body(), "tag");
                    saved.set("token", token);
                    saved.set("tag", tag);
                    saved.save(file);
                    return new Info(name, field(r.body(), "url"), token, tag);
                }
                if (r.statusCode() == 401) {
                    // the address was removed (not used for a long time, or banned). start over.
                    log.warning("The address " + name + " isn't yours anymore. Getting a new one.");
                    saved.set("name", null);
                    saved.set("key", null);
                    saved.set("token", null);
                    saved.set("tag", null);
                    saved.save(file);
                } else {
                    return fallback(saved, name, "simple-vc-web.com answered " + r.statusCode());
                }
            }
            // sign up. if the name is taken, try name-2, name-3...
            String base = toName(wantedName);
            for (int i = 1; i <= 6; i++) {
                String tryName = i == 1 ? base : (base.length() > 21 ? base.substring(0, 21) : base) + "-" + i;
                HttpResponse<String> r = post("/api/register", "{\"name\":" + Json.str(tryName) + ",\"port\":" + port + "}");
                if (r.statusCode() == 200) {
                    String got = field(r.body(), "name"), newKey = field(r.body(), "key"), token = field(r.body(), "token"), url = field(r.body(), "url"), tag = field(r.body(), "tag");
                    saved.set("name", got);
                    saved.set("key", newKey);
                    saved.set("token", token);
                    saved.set("tag", tag);
                    saved.save(file);
                    log.info("Your voice address is " + url);
                    return new Info(got, url, token, tag);
                }
                String err = field(r.body(), "error");
                if (r.statusCode() == 409) continue;   // taken, try the next one
                problem = err == null ? "simple-vc-web.com answered " + r.statusCode() : err;
                log.warning("Couldn't get a voice address: " + problem);
                return null;
            }
            problem = "All the names like " + base + " are taken. Set address.name in config.yml to something else.";
            log.warning(problem);
            return null;
        } catch (Exception e) {
            return fallback(saved, name, "couldn't reach simple-vc-web.com (" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")");
        }
    }

    /** If the hub can't be reached, use the token we saved last time. */
    private Info fallback(YamlConfiguration saved, String name, String why) {
        String token = saved.getString("token", "");
        if (!name.isEmpty() && !token.isEmpty()) {
            log.warning(why + ". Using the saved address.");
            return new Info(name, "https://" + name + "." + hostOf(hub), token, saved.getString("tag"));
        }
        problem = why;
        log.warning("Couldn't get a voice address: " + why);
        return null;
    }

    private static String hostOf(String url) {
        return url.replaceAll("^https?://", "").replaceAll("/.*$", "");
    }
}
