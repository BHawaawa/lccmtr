package cn.lccmtr.mtr;

import cn.lccmtr.Lccmtr;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

final class ManagedDispatchSite {
    private static final String RESOURCE = "/lccmtr-dispatch/";
    private static final Map<String, String> OPTIONS = Map.of(
            "direct", "DISPATCH_DIRECT", "bind", "DISPATCH_BIND", "port", "DISPATCH_PORT", "origin", "DISPATCH_ORIGIN",
            "tlsCert", "DISPATCH_TLS_CERT", "tlsKey", "DISPATCH_TLS_KEY",
            "dataDir", "DISPATCH_DATA_DIR", "admin", "DISPATCH_BOOTSTRAP_USER");
    private static Process process;
    private static String origin;

    private ManagedDispatchSite() { }

    static Properties load(Path directory) throws IOException {
        Files.createDirectories(directory);
        Path file = directory.resolve("site.properties");
        if (Files.notExists(file)) {
            Files.writeString(file, """
                    enabled=true
                    bind=127.0.0.1
                    direct=false
                    # port=14100
                    # origin=http://127.0.0.1:14100
                    # TCP 端口映射时，可填写浏览器使用的 http://公网IP:公网端口
                    # tlsCert=fullchain.pem
                    # tlsKey=privkey.pem
                    # dataDir=data
                    # admin=user
                    # node=/usr/bin/node
                    """, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW);
        }
        var properties = new Properties();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) { properties.load(reader); }
        return properties;
    }

    static Path directory() { return ConfigPaths.DISPATCH.toAbsolutePath(); }

    static synchronized void start(Path directory, Properties config, String token, int bridgePort) throws IOException {
        if (process != null && process.isAlive()) return;
        // Release-specific files stay separate from credentials and existing SQLite data.
        String version = FabricLoader.getInstance().getModContainer(Lccmtr.MOD_ID).orElseThrow().getMetadata().getVersion().getFriendlyString();
        Path app = directory.resolve("app-" + version.replaceAll("[^A-Za-z0-9._-]", "_"));
        for (String file : new String[]{"server.mjs", "public/index.html", "public/login.html", "public/accounts.html",
                "public/password.html", "public/map.css", "public/map.js", "public/auth.js"}) extract(file, app.resolve(file), true);
        var builder = new ProcessBuilder(node(app, directory, config), app.resolve("server.mjs").toString(), "managed");
        builder.directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(directory.resolve("site.log").toFile()));
        Map<String, String> env = builder.environment();
        for (var option : OPTIONS.entrySet()) {
            String value = config.getProperty(option.getKey());
            if (value == null || value.isBlank()) continue;
            if (option.getKey().startsWith("tls") || option.getKey().equals("dataDir")) value = directory.resolve(value).normalize().toString();
            env.put(option.getValue(), value);
        }
        // Environment paths are relative to the Minecraft server directory, as in the standalone launch.
        for (String name : new String[]{"DISPATCH_DATA_DIR", "DISPATCH_TLS_CERT", "DISPATCH_TLS_KEY"}) {
            if (env.containsKey(name)) env.computeIfPresent(name, (ignored, value) -> Path.of(value).toAbsolutePath().toString());
        }
        env.putIfAbsent("DISPATCH_DATA_DIR", directory.resolve("data").toString());
        env.put("DISPATCH_BOOTSTRAP_FILE", directory.resolve("bootstrap-password.txt").toString());
        env.put("DISPATCH_BRIDGE_URL", "http://127.0.0.1:" + bridgePort + "/lccmtr/");
        env.put("LCCMTR_BRIDGE_TOKEN", token);
        // Preserve existing site.properties defaults; new sites explicitly opt out above.
        env.putIfAbsent("DISPATCH_DIRECT", "true");
        origin = env.getOrDefault("DISPATCH_ORIGIN", "http://127.0.0.1:" + env.getOrDefault("DISPATCH_PORT", "14100"));
        launch(builder, directory, 0);
    }

    private static void launch(ProcessBuilder builder, Path directory, int retries) throws IOException {
        Process child = builder.start();
        long started = System.nanoTime();
        process = child;
        child.onExit().thenAccept(exited -> {
            synchronized (ManagedDispatchSite.class) {
                if (process == exited) {
                    int failures = System.nanoTime() - started >= TimeUnit.MINUTES.toNanos(5) ? 0 : retries;
                    Lccmtr.LOGGER.warn("MTR dispatch website exited ({}) - see {}", exited.exitValue(), directory.resolve("site.log"));
                    if (failures >= 3) {
                        process = null;
                        Lccmtr.LOGGER.error("MTR dispatch website restart limit reached");
                        return;
                    }
                    int delay = 2 << failures;
                    Lccmtr.LOGGER.info("Restarting MTR dispatch website in {}s", delay);
                    CompletableFuture.delayedExecutor(delay, TimeUnit.SECONDS).execute(() -> {
                        synchronized (ManagedDispatchSite.class) {
                            // stop() or another start() invalidates pending retries.
                            if (process != exited) return;
                            try { launch(builder, directory, failures + 1); }
                            catch (IOException error) {
                                process = null;
                                Lccmtr.LOGGER.error("Could not restart MTR dispatch website", error);
                            }
                        }
                    });
                }
            }
        });
        Lccmtr.LOGGER.info("Starting MTR dispatch website at {} - see {}", origin, directory.resolve("site.log"));
    }

    static synchronized String runningOrigin() { return process != null && process.isAlive() ? origin : null; }

    static synchronized void stop() {
        Process child = process;
        process = null;
        origin = null;
        if (child == null) return;
        try {
            child.getOutputStream().close();
            if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly();
        } catch (IOException error) {
            child.destroyForcibly();
        } catch (InterruptedException error) {
            child.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static String node(Path app, Path directory, Properties config) throws IOException {
        String configured = config.getProperty("node");
        if (configured != null && !configured.isBlank()) return directory.resolve(configured).normalize().toString();
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        if (!arch.equals("amd64") && !arch.equals("x86_64")) return "node";
        String resource = os.startsWith("windows") ? "windows-x64/node.exe" : os.equals("linux") ? "linux-x64/bin/node" : null;
        if (resource == null) return "node";
        // Windows development builds may not include a separately supplied Node runtime.
        if (ManagedDispatchSite.class.getResource(RESOURCE + resource) == null) return "node";
        Path executable = app.resolve(resource);
        extract(resource, executable, false);
        extract(resource.substring(0, resource.indexOf('/')) + "/LICENSE", executable.resolveSibling("LICENSE"), false);
        if (os.equals("linux") && !Files.isExecutable(executable) && !executable.toFile().setExecutable(true, true)) {
            throw new IOException("无法设置 Node 执行权限：" + executable);
        }
        return executable.toString();
    }

    private static void extract(String file, Path target, boolean overwrite) throws IOException {
        if (!overwrite && Files.isRegularFile(target)) return;
        try (var stream = ManagedDispatchSite.class.getResourceAsStream(RESOURCE + file)) {
            if (stream == null) throw new IOException("缺少内置调度资源：" + file);
            Files.createDirectories(target.getParent());
            Path temporary = Files.createTempFile(target.getParent(), "dispatch-", ".tmp");
            try {
                Files.copy(stream, temporary, StandardCopyOption.REPLACE_EXISTING);
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temporary); }
        }
    }
}
