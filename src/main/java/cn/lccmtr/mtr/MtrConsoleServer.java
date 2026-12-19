package cn.lccmtr.mtr;

import cn.lccmtr.Lccmtr;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.net.URLDecoder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class MtrConsoleServer {
    private record DispatchRequest(String dimension, String train, String platform, String section, String action, String operator, int number, String expected) { }
    private record RouteRequest(String route, java.util.List<MtrOperations.RouteStop> expected, java.util.List<Integer> order, String name, java.util.List<MtrOperations.RouteStop> stops) { }
    private record RuleRequest(String route, String platform, boolean save, MtrTuning.Stop rule) { }
    private record SpeedRequest(String dimension, long rail, int kmh) { }
    private static final Gson JSON = new Gson();
    private static final String ROOT = "/lccmtr/";
    private static final int PORT = 18766;
    private static volatile String token;
    private static HttpServer server;
    private static ThreadPoolExecutor executor;

    private MtrConsoleServer() { }

    static void register() {
        if (Boolean.getBoolean("lccmtr.dispatch.disable")) return;
        ServerLifecycleEvents.SERVER_STARTED.register(minecraft -> {
            boolean dedicated = minecraft.isDedicated();
            boolean enabled = false;
            var directory = ManagedDispatchSite.directory();
            java.util.Properties settings = null;
            try {
                if (dedicated) {
                    settings = ManagedDispatchSite.load(directory);
                    enabled = Boolean.parseBoolean(settings.getProperty("enabled", "true"));
                }
                String secret = System.getenv("LCCMTR_BRIDGE_TOKEN");
                if (secret == null || secret.isBlank()) secret = System.getenv("LCCUC_MTR_BRIDGE_TOKEN");
                if (secret != null && secret.isBlank()) secret = null;
                if (secret == null && enabled) {
                    byte[] bytes = new byte[32];
                    new java.security.SecureRandom().nextBytes(bytes);
                    secret = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                }
                if (secret == null) return;
                if (!secret.matches("[A-Za-z0-9_-]{43,128}")) throw new IllegalArgumentException("Invalid LCCMTR_BRIDGE_TOKEN");
                start(secret);
                if (enabled) ManagedDispatchSite.start(directory, settings, secret, PORT);
            } catch (IOException | IllegalArgumentException error) {
                Lccmtr.LOGGER.error("Could not start MTR dispatch - see {}", directory.resolve("site.log"), error);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(ignored -> {
            ManagedDispatchSite.stop();
            stop();
        });
    }

    static boolean isRunning() { return token != null; }

    private static synchronized void start(String secret) throws IOException {
        HttpServer created = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 16);
        executor = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), runnable -> {
            Thread thread = new Thread(runnable, "lccmtr-bridge");
            thread.setDaemon(true);
            return thread;
        });
        created.setExecutor(executor);
        created.createContext(ROOT, MtrConsoleServer::handle);
        created.createContext("/lccuc-mtr/", MtrConsoleServer::handle);
        token = secret;
        created.start();
        server = created;
        Lccmtr.LOGGER.info("MTR dispatch bridge listening on 127.0.0.1:" + PORT);
    }

    private static synchronized void stop() {
        token = null;
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
        server = null;
        executor = null;
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            String path = exchange.getRequestURI().getPath().substring(exchange.getHttpContext().getPath().length());
            String method = exchange.getRequestMethod();
            String active = token;
            String provided = exchange.getRequestHeaders().getFirst("Authorization");
            if (active == null || provided == null || !MessageDigest.isEqual(("Bearer " + active).getBytes(StandardCharsets.UTF_8), provided.getBytes(StandardCharsets.UTF_8))) {
                json(exchange, 401, Map.of("error", "调度桥接密钥无效"));
                return;
            }
            try {
                if (method.equals("GET") && path.equals("dimensions")) {
                    json(exchange, 200, MtrOperations.dimensions());
                } else if (path.equals("timetable") && (method.equals("GET") || method.equals("POST"))) {
                    String dimension = query(exchange.getRequestURI().getQuery(), "dimension");
                    String depot = query(exchange.getRequestURI().getQuery(), "depot");
                    String payload = null;
                    if (method.equals("POST")) {
                        byte[] data = exchange.getRequestBody().readNBytes(DepotPlan.MAX_BYTES+1);
                        if (data.length > DepotPlan.MAX_BYTES) throw new IllegalArgumentException("请求过长");
                        JsonObject request = JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
                        if (request.has("dimension")) dimension = request.get("dimension").getAsString();
                        if (request.has("depot")) depot = request.get("depot").getAsString();
                        payload = request.toString();
                    }
                    if (dimension == null || dimension.isBlank() || depot == null || depot.isBlank()) {
                        throw new IllegalArgumentException("请选择维度和车厂");
                    }
                    String timetableDimension = dimension;
                    String timetableDepot = depot;
                    String timetablePayload = payload;
                    CompletableFuture<Object> result = new CompletableFuture<>();
                    MtrOperations.submitDetailed(timetableDimension, sim -> {
                        if (result.isDone()) throw new IllegalArgumentException("请求已超时");
                        if (!active.equals(token)) throw new IllegalArgumentException("登录已过期");
                        return TimetableService.handle(sim, timetableDepot, timetablePayload);
                    }, result::complete, result::complete);
                    Object response;
                    try { response = result.get(4, TimeUnit.SECONDS); }
                    catch (java.util.concurrent.TimeoutException e) {
                        result.cancel(false);
                        json(exchange, 503, Map.of("error", "MTR 模拟器响应超时，请刷新确认车厂状态"));
                        return;
                    } catch (InterruptedException e) {
                        result.cancel(false);
                        Thread.currentThread().interrupt();
                        return;
                    } catch (java.util.concurrent.ExecutionException e) { throw new IllegalStateException(e); }
                    if (response instanceof TimetableService.PlanException error) {
                        json(exchange, 400, Map.of("error", error.getMessage(), "issues", error.issues));
                    } else if (response instanceof TimetableService.RevisionConflict error) {
                        json(exchange, 409, Map.of("error", error.getMessage(), "expectedRevision", error.expected, "actualRevision", error.actual));
                    } else if (response instanceof IllegalArgumentException error) {
                        json(exchange, 400, Map.of("error", error.getMessage() == null ? "请求参数无效" : error.getMessage()));
                    } else if (response instanceof RuntimeException error) {
                        json(exchange, 500, Map.of("error", error.getMessage() == null ? "MTR 操作失败，请查阅服务器日志" : error.getMessage()));
                    } else {
                        json(exchange, 200, response);
                    }
                } else if (path.equals("tuning") && (method.equals("GET") || method.equals("POST"))) {
                    MtrTuning.Global update = null;
                    if (method.equals("POST")) {
                        byte[] data = exchange.getRequestBody().readNBytes(1025);
                        if (data.length > 1024 || !active.equals(token)) throw new IllegalArgumentException("请求无效");
                        update = JSON.fromJson(new String(data, StandardCharsets.UTF_8), MtrTuning.Global.class);
                        if (update == null) throw new IllegalArgumentException("缺少运行规则");
                    }
                    json(exchange, 200, MtrTuning.global(update));
                } else if (method.equals("GET") && path.equals("lift")) {
                    json(exchange, 200, MtrLiftSettings.serverProfile());
                } else if (method.equals("POST") && path.equals("lift")) {
                    byte[] data = exchange.getRequestBody().readNBytes(2049);
                    if (data.length > 2048) throw new IllegalArgumentException("请求过长");
                    var profile = JSON.fromJson(new String(data, StandardCharsets.UTF_8), MtrLiftSettings.Profile.class);
                    if (profile == null || !active.equals(token)) throw new IllegalArgumentException("请求已失效");
                    json(exchange, 200, MtrLiftSettings.save(profile));
                } else if (method.equals("POST") && (path.equals("map") || path.equals("trains") || path.equals("dispatch") || path.equals("shunt") || path.equals("route") || path.equals("stop-rule") || path.equals("speed-limit") || path.equals("lifts"))) {
                    int maxRequest = path.equals("route") ? 262_144 : 4096;
                    byte[] data = exchange.getRequestBody().readNBytes(maxRequest + 1);
                    if (data.length > maxRequest) throw new IllegalArgumentException("请求过长");
                    DispatchRequest request = JSON.fromJson(new String(data, StandardCharsets.UTF_8), DispatchRequest.class);
                    if (request == null || request.dimension() == null) throw new IllegalArgumentException("请选择维度");
                    CompletableFuture<Object> result = new CompletableFuture<>();
                    MtrOperations.submit(request.dimension(), sim -> {
                        if (result.isDone()) throw new IllegalArgumentException("请求已超时");
                        if (path.equals("dispatch") || path.equals("shunt")) {
                            if (!active.equals(token)) throw new IllegalArgumentException("登录已过期");
                            long train = Long.parseLong(request.train());
                            if (request.action() != null && request.action().equals("delete")) {
                                return Map.of("message", MtrOperations.deleteTrain(sim, train));
                            }
                            if (request.action() != null && request.action().equals("online")) {
                                return Map.of("message", MtrOperations.setOnline(sim, train));
                            }
                            if (request.action() != null && request.action().equals("offline")) {
                                return Map.of("message", MtrOperations.setOffline(sim, train));
                            }
                            if (path.equals("shunt")) {
                                return switch (request.action() == null ? "enter" : request.action()) {
                                    case "enter" -> Map.of("message", MtrOperations.webShuntEnter(sim, train));
                                    case "choose" -> Map.of("message", MtrOperations.webShuntChoose(sim, train, request.number(), request.section()));
                                    case "reverse" -> Map.of("message", MtrOperations.webShuntReverse(sim, train));
                                    case "branches" -> MtrOperations.webShuntBranches(sim, train);
                                    case "plan" -> MtrOperations.webRoutePlan(sim, train);
                                    case "plan-add" -> MtrOperations.webRoutePlanAdd(sim, train, request.number(), request.section());
                                    case "plan-destination" -> MtrOperations.webRoutePlanDestination(sim, train, request.section());
                                    case "plan-undo" -> MtrOperations.webRoutePlanUndo(sim, train);
                                    case "plan-clear" -> MtrOperations.webRoutePlanClear(sim, train);
                                    case "plan-confirm" -> Map.of("message", MtrOperations.webRoutePlanCommit(sim, train));
                                    default -> throw new IllegalArgumentException("无此调车指令");
                                };
                            }
                            if ("preview-section".equals(request.action())) return MtrOperations.previewSection(sim, train, request.section());
                            String message;
                            if ("manual-dispatch".equals(request.action())) {
                                if (request.section() == null) throw new IllegalArgumentException("请选择轨道区间");
                                message = MtrOperations.dispatchSection(sim, train, request.section());
                            } else if (request.action() == null || request.action().equals("dispatch")) {
                                if (request.platform() == null) throw new IllegalArgumentException("请选择目标站台");
                                message = MtrOperations.dispatch(sim, train, request.platform(), null);
                            } else {
                                message = MtrOperations.control(sim, train, request.action());
                            }
                            MtrOperations.recordOperator(sim, train, request.operator());
                            return Map.of("message", message);
                        }
                        if (path.equals("speed-limit")) {
                            SpeedRequest edit = JSON.fromJson(new String(data, StandardCharsets.UTF_8), SpeedRequest.class);
                            if (edit.rail() <= 0) throw new IllegalArgumentException("轨道编号无效");
                            if (edit.kmh() == 0) MtrOperations.clearSpeedLimit(sim, edit.rail());
                            else MtrOperations.setSpeedLimit(sim, edit.rail(), edit.kmh());
                            return Map.of("message", edit.kmh() == 0 ? "已恢复原生限速" : "已设置自定义限速 " + edit.kmh() + " km/h");
                        }
                        if (path.equals("route")) {
                            if (!active.equals(token)) throw new IllegalArgumentException("登录已过期");
                            RouteRequest edit = JSON.fromJson(new String(data, StandardCharsets.UTF_8), RouteRequest.class);
                            return edit.stops() == null ? MtrOperations.reorder(sim, Long.parseLong(edit.route()), edit.expected(), edit.order())
                                    : MtrOperations.saveRoute(sim, edit.route(), edit.name(), edit.expected(), edit.stops());
                        }
                        if (path.equals("stop-rule")) {
                            RuleRequest edit = JSON.fromJson(new String(data, StandardCharsets.UTF_8), RuleRequest.class);
                            return MtrOperations.stopRule(sim, edit.route(), edit.platform(), edit.save(), edit.rule());
                        }
                        if (path.equals("lifts")) return MtrLiftSettings.handle(sim, new String(data, StandardCharsets.UTF_8));
                        return MtrOperations.snapshot(sim, path.equals("map"));
                    }, result::complete, error -> result.complete(Map.of("error", error)));
                    Object response;
                    try { response = result.get(4, TimeUnit.SECONDS); }
                    catch (java.util.concurrent.TimeoutException e) {
                        result.cancel(false);
                        json(exchange, 503, Map.of("error", "MTR 模拟器响应超时，请刷新确认列车状态"));
                        return;
                    } catch (InterruptedException e) {
                        result.cancel(false);
                        Thread.currentThread().interrupt();
                        return;
                    } catch (java.util.concurrent.ExecutionException e) { throw new IllegalStateException(e); }
                    json(exchange, response instanceof Map<?, ?> map && map.containsKey("error") ? 409 : 200, response);
                } else json(exchange, 404, Map.of("error", "无此操作"));
            } catch (TimetableService.PlanException e) {
                json(exchange, 400, Map.of("error", e.getMessage(), "issues", e.issues));
            } catch (TimetableService.RevisionConflict e) {
                json(exchange, 409, Map.of("error", e.getMessage(), "expectedRevision", e.expected, "actualRevision", e.actual));
            } catch (com.google.gson.JsonParseException | IllegalArgumentException e) {
                json(exchange, 400, Map.of("error", e.getMessage() == null ? "请求参数无效" : e.getMessage()));
            } catch (RuntimeException e) {
                Lccmtr.LOGGER.error("MTR console request failed", e);
                json(exchange, 500, Map.of("error", "控制台请求失败"));
            }
        }
    }

    private static String query(String raw, String key) {
        if (raw == null) return null;
        for (String pair : raw.split("&")) {
            String[] pieces = pair.split("=", 2);
            if (pieces.length == 2 && pieces[0].equals(key)) return URLDecoder.decode(pieces[1], StandardCharsets.UTF_8);
        }
        return null;
    }

    private static void json(HttpExchange exchange, int code, Object value) throws IOException {
        send(exchange, code, "application/json", JSON.toJson(value).getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int code, String mime, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", mime + "; charset=utf-8");
        exchange.sendResponseHeaders(code, body.length);
        exchange.getResponseBody().write(body);
    }
}
