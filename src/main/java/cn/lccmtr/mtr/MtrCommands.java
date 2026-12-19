package cn.lccmtr.mtr;

import cn.lccmtr.Lccmtr;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

public final class MtrCommands {
    public static final Identifier ROUTE_OK = Lccmtr.id("driver_route_ok");
    public static final Identifier HUD = Lccmtr.id("mtr_driver_hud");
    public static final Identifier SHUNT = Lccmtr.id("mtr_shunt_options_v2");
    public static final Identifier SIDING = Lccmtr.id("mtr_siding_driving");
    public static final Identifier DEPOT_PLAN = Lccmtr.id("depot_plan_v1");
    public static final Identifier SERVICE = Lccmtr.id("mtr_service");
    public static final Identifier CAB = Lccmtr.id("phone_cab");
    public static final Identifier DRIVE = Lccmtr.id("mtr_drive_controls");
    public static final Identifier ROUTE_PLAN = Lccmtr.id("mtr_route_plan_v1");
    private record PlanUpload(long id,long token,String world,java.io.ByteArrayOutputStream data) {}
    private record SidingSettings(boolean shunt, boolean ignoreOneWay) { }
    record DriverFrame(MtrOperations.Train train, boolean canControl, java.util.List<MtrOperations.Branch> choices, java.util.List<MtrOperations.SignalBlock> signals, int[] telemetry, boolean ato, java.util.List<MtrOperations.GuidePoint> guide, MtrOperations.RoutePlanView routePlan, ManualTrainPhysics.Sample motion) { }
    private MtrCommands() { }

    // The phone adds P8 and P9 beyond MTR's keyboard range. EB remains -8.
    public static boolean validCabNotch(int value) {
        return value >= -8 && value <= 9;
    }

    public static void register() {
        if (!MtrOperations.supported()) return;
        MtrConsoleServer.register();
        MtrLiftSettings.register();
        RailSpeedLimitNetworking.register();
        RailSuperelevationNetworking.register();
        registerControls();
        ServerTickEvents.END_SERVER_TICK.register(MtrTuning::flushBroadcasts);
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            try { MtrTuning.load(); } catch (IllegalArgumentException ignored) { }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, environment) -> {
            // Advertise the syntax for tab completion. Only the local client can authorize a phone.
            com.mojang.brigadier.Command<ServerCommandSource> localOnly = context -> {
                context.getSource().sendError(Text.literal("请在安装同版本 LCCMTR 的游戏客户端中操作手机驾驶台"));
                return 0;
            };
            var root = dispatcher.register(literal("lccmtr")
                .then(literal("config").then(literal("display")
                        .then(argument("enabled", com.mojang.brigadier.arguments.BoolArgumentType.bool()).executes(context -> {
                            context.getSource().sendError(Text.literal("请在安装同版本 LCCMTR 的游戏客户端中设置驾驶面板显示"));
                            return 0;
                        }))))
                .then(literal("bind").then(argument("绑定码", StringArgumentType.word()).executes(localOnly)))
                .then(literal("unbind").executes(localOnly))
                .then(literal("shunt").executes(context -> {
                    var source = context.getSource();
                    var player = source.getPlayerOrThrow().getUuid();
                    submit(source, sim -> MtrOperations.branches(sim, player), options -> {
                        if (options.isEmpty()) source.sendError(Text.literal("前方没有可接续的轨道"));
                        for (var option : options) {
                            String command = "/lccmtr shunt " + option.index() + " " + option.destination();
                            source.sendFeedback(() -> Text.literal(String.format("[%d] → %s · %.1f m", option.index(), option.destination(), option.length()))
                                    .styled(style -> style.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command))), false);
                        }
                    });
                    return 1;
                }).then(argument("branch", IntegerArgumentType.integer(1)).then(argument("endpoint", StringArgumentType.greedyString()).executes(context -> {
                    var source = context.getSource();
                    var player = source.getPlayerOrThrow().getUuid();
                    submit(source, sim -> MtrOperations.choose(sim, player, IntegerArgumentType.getInteger(context, "branch"), StringArgumentType.getString(context, "endpoint")), message -> feedback(source, message));
                    return 1;
                }))))
                .then(literal("lift").requires(source -> source.hasPermissionLevel(2)).executes(context -> {
                    var source = context.getSource();
                    var player = source.getPlayerOrThrow();
                    var position = player.getBlockPos();
                    submit(source, sim -> MtrLiftSettings.nearest(sim, position.getX(), position.getY(), position.getZ()),
                            entry -> MtrLiftSettings.openEditor(player, entry));
                    return 1;
                }))
                .then(literal("drive-mode")
                        .then(literal("route").executes(context -> setDrivingMode(context.getSource(), false)))
                        .then(literal("shunt").executes(context -> setDrivingMode(context.getSource(), true))))
                .then(literal("toggle").executes(context -> {
                    var source = context.getSource();
                    UUID driver = source.getPlayerOrThrow().getUuid();
                    submit(source, sim -> MtrOperations.toggleShunt(sim, driver), message -> feedback(source, message));
                    return 1;
                }))
                .then(literal("reverse").executes(context -> {
                    var source = context.getSource();
                    UUID driver = source.getPlayerOrThrow().getUuid();
                    submit(source, sim -> MtrOperations.reverseShunt(sim, driver), message -> feedback(source, message));
                    return 1;
                }))
                .then(literal("shunt-one-way").requires(source -> source.hasPermissionLevel(2))
                        .then(argument("depot", LongArgumentType.longArg())
                        .then(argument("ignore", com.mojang.brigadier.arguments.BoolArgumentType.bool()).executes(context -> {
                            var source = context.getSource();
                            long depot = LongArgumentType.getLong(context, "depot");
                            boolean ignore = com.mojang.brigadier.arguments.BoolArgumentType.getBool(context, "ignore");
                            submit(source, sim -> {
                                if (!((java.util.Map<?, ?>) MtrAccess.get(sim, "depotIdMap")).containsKey(depot)) throw new IllegalArgumentException("当前维度没有该车厂");
                                MtrTuning.setIgnoreOneWay(dimension(source.getWorld().getRegistryKey().getValue()), depot, ignore);
                                return ignore ? "该车厂调车允许逆向使用单向轨道" : "该车厂调车遵守单向轨道限制";
                            }, message -> feedback(source, message));
                            return 1;
                        }))))
                .then(literal("reload").requires(source -> source.hasPermissionLevel(2)).executes(context -> {
                    try {
                        MtrTuning.load();
                        feedback(context.getSource(), "已重新加载 MTR 设置");
                        return 1;
                    } catch (IllegalArgumentException e) {
                        context.getSource().sendError(Text.literal(e.getMessage()));
                        return 0;
                    }
                }))
                .then(literal("dispatch").requires(source -> source.hasPermissionLevel(2))
                        .then(argument("train", LongArgumentType.longArg()).then(argument("platform", LongArgumentType.longArg()).executes(context -> {
                            var source = context.getSource();
                            submit(source, sim -> MtrOperations.dispatch(sim, LongArgumentType.getLong(context, "train"), LongArgumentType.getLong(context, "platform")), message -> feedback(source, message));
                            return 1;
                        }))))
                .then(literal("console").requires(source -> source.hasPermissionLevel(2)).executes(context -> {
                    boolean running = MtrConsoleServer.isRunning();
                    String origin = ManagedDispatchSite.runningOrigin();
                    if (origin != null) feedback(context.getSource(), "调度网站：" + origin);
                    else feedback(context.getSource(), running ? "调度桥接已启动。内置网站状态见 " + ConfigPaths.DISPATCH.resolve("site.log")
                            : "调度桥接未启动，请检查服务端配置与日志");
                    return running ? 1 : 0;
                })));
            dispatcher.register(literal("lccuc_mtr").redirect(root));
        });
        Set<UUID> pending = new HashSet<>();
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTicks() % 5 != 0) return;
            for (var player : server.getPlayerManager().getPlayerList()) {
                UUID uuid = player.getUuid();
                if (!ServerPlayNetworking.canSend(player, HUD) || !pending.add(uuid)) continue;
                String dimension = dimension(player.getServerWorld().getRegistryKey().getValue());
                MtrOperations.submit(dimension, sim -> driverFrame(sim, uuid), frame -> server.execute(() -> {
                    var train = frame.train();
                    pending.remove(uuid);
                    if (server.getPlayerManager().getPlayer(uuid) != player || !ServerPlayNetworking.canSend(player, HUD)) return;
                    var buffer = PacketByteBufs.create();
                    buffer.writeBoolean(train != null);
                    if (train != null) {
                        buffer.writeDouble(train.speed());
                        buffer.writeDouble(train.meters());
                        buffer.writeInt(train.power());
                        buffer.writeString(train.destination().isEmpty() ? train.next() : train.destination());
                        buffer.writeString(train.secondaryDestination());
                        buffer.writeString(frame.ato() ? "ATO运行" : train.mode());
                        buffer.writeString(train.routeName());
                        buffer.writeString(train.currentStation());
                        buffer.writeString(train.nextStation());
                        // Optional control permission follows the legacy error string.
                        buffer.writeString("");
                        buffer.writeBoolean(frame.canControl());
                    }
                    ServerPlayNetworking.send(player, HUD, buffer);
                    if (ServerPlayNetworking.canSend(player, SHUNT)) {
                        var menu = PacketByteBufs.create();
                        menu.writeVarInt(frame.choices().size());
                        for (var option : frame.choices()) {
                            menu.writeString(option.junction() + "|" + option.destination());
                            menu.writeDouble(option.angle()); menu.writeVarInt(option.kmh()); menu.writeDouble(option.remaining()); menu.writeByte(option.signal());
                        }
                        if (train == null) {
                            menu.writeVarInt(120); menu.writeVarInt(0); menu.writeVarInt(0); menu.writeVarInt(0);
                        } else for (int value : frame.telemetry()) menu.writeVarInt(value);
                        menu.writeVarInt(frame.signals().size());
                        for (var signal : frame.signals()) {
                            menu.writeDouble(signal.distance());
                            menu.writeByte(signal.state());
                            menu.writeString(signal.label());
                        }
                        menu.writeVarInt(frame.guide().size());
                        for (var point : frame.guide()) {
                            menu.writeDouble(point.x()); menu.writeDouble(point.y()); menu.writeDouble(point.z());
                        }
                        // Optional trailer after the existing guide points.
                        if (train != null) {
                            menu.writeString(train.id());
                            for (var signal : frame.signals()) {
                                menu.writeLong(signal.from()).writeLong(signal.to());
                                menu.writeVarInt(signal.limit()).writeByte(signal.flags());
                            }
                            if (frame.motion() != null) {
                                var motion = frame.motion();
                                // Retain the original grade and tractive kN/t prefix for older HUDs.
                                menu.writeFloat(motion.permille()).writeFloat(motion.effort());
                                menu.writeFloat(motion.tonnes()).writeFloat(motion.force());
                                menu.writeFloat(motion.curve()).writeFloat(motion.acceleration());
                            }
                        }
                        ServerPlayNetworking.send(player, SHUNT, menu);
                    }
                    if (ServerPlayNetworking.canSend(player, ROUTE_PLAN)) {
                        var route = PacketByteBufs.create();
                        MtrOperations.RoutePlanView plan = frame.routePlan();
                        route.writeBoolean(plan.committed());
                        route.writeString(plan.destination(), 120);
                        route.writeString(plan.junction(), 256);
                        route.writeVarInt(plan.steps().size());
                        for (var step : plan.steps()) {
                            route.writeString(step.junction(), 256).writeString(step.destination(), 256);
                            route.writeDouble(step.angle()); route.writeVarInt(step.kmh());
                        }
                        route.writeVarInt(plan.choices().size());
                        for (var option : plan.choices()) {
                            route.writeString(option.destination(), 256).writeString(option.junction(), 256);
                            route.writeDouble(option.angle()); route.writeVarInt(option.kmh());
                            route.writeDouble(option.remaining()).writeByte(option.signal());
                        }
                        ServerPlayNetworking.send(player, ROUTE_PLAN, route);
                    }
                }), error -> server.execute(() -> { pending.remove(uuid); sendDriverError(player, "信号数据异常"); }));
            }
        });
    }

    static DriverFrame driverFrame(Object sim, UUID uuid) {
        Object train = MtrOperations.hudTrain(sim, uuid);
        if (train == null) return new DriverFrame(null, false, java.util.List.of(), java.util.List.of(), new int[0],
                false, java.util.List.of(), MtrOperations.emptyRoutePlan(), null);
        var reading = MtrOperations.train(train);
        boolean canControl = MtrOperations.allowsDriverControl(train);
        boolean shunting = canControl && reading.mode().equals("手动调车");
        double previewRange = Math.max(1000, Math.min(5000, reading.speed() * 50));
        var choices = shunting ? MtrOperations.branches(sim, uuid).stream()
                .filter(option -> option.remaining() <= previewRange).toList() : java.util.List.<MtrOperations.Branch>of();
        return new DriverFrame(reading, canControl, choices, MtrOperations.signalPreview(sim, train, previewRange),
                MtrOperations.driverTelemetry(train), MtrOperations.atoActive(train),
                shunting ? MtrOperations.routeGuide(train) : java.util.List.of(),
                shunting ? MtrOperations.routePlan(sim, uuid) : MtrOperations.emptyRoutePlan(), ManualTrainPhysics.sample(train));
    }

    /** Sends a driver HUD frame without fresh train data so the client can show the fault text. */
    private static void sendDriverError(net.minecraft.server.network.ServerPlayerEntity player, String message) {
        if (!ServerPlayNetworking.canSend(player, HUD)) return;
        var buffer = PacketByteBufs.create();
        buffer.writeBoolean(false);
        buffer.writeString(message, 64);
        ServerPlayNetworking.send(player, HUD, buffer);
    }

    private static void cabReply(net.minecraft.server.network.ServerPlayerEntity player, boolean success, String text) {
        if (!ServerPlayNetworking.canSend(player, CAB)) return;
        var packet = PacketByteBufs.create();
        packet.writeBoolean(success);
        packet.writeString(text == null ? "驾驶操作失败" : text);
        ServerPlayNetworking.send(player, CAB, packet);
    }

    private static void registerControls() {
        ServerPlayNetworking.registerGlobalReceiver(CAB, (server, player, handler, buffer, sender) -> {
            String trainId = buffer.readString(24), action = buffer.readString(12);
            int value = buffer.readInt();
            String route = buffer.readString(200);
            if (buffer.isReadable()) return;
            long sent = System.nanoTime();
            server.execute(() -> {
                if (server.getPlayerManager().getPlayer(player.getUuid()) != player) return;
                String world = dimension(player.getServerWorld().getRegistryKey().getValue());
                MtrOperations.submit(world, sim -> {
                    if (System.nanoTime() - sent > 1_000_000_000L) throw new IllegalArgumentException("驾驶指令已过期");
                    return MtrOperations.cabControl(sim, player.getUuid(), trainId, action, value, route);
                }, message -> server.execute(() -> {
                    if (!message.isEmpty()) cabReply(player, true, message);
                    if (action.equals("confirm") && ServerPlayNetworking.canSend(player, ROUTE_OK))
                        ServerPlayNetworking.send(player, ROUTE_OK, PacketByteBufs.create());
                }), error -> server.execute(() -> cabReply(player, false, error)));
            });
        });
        // C2S custom payloads have a 32 KiB limit. Accept one bounded upload per connection.
        var uploads = new java.util.WeakHashMap<net.minecraft.server.network.ServerPlayerEntity,PlanUpload>();
        ServerPlayNetworking.registerGlobalReceiver(DEPOT_PLAN,(server,player,handler,buffer,sender) -> {
            long id = buffer.readLong(), token = buffer.readLong();
            int offset = buffer.readVarInt();
            boolean last = buffer.readBoolean();
            byte[] bytes = buffer.readByteArray(30000);
            if (buffer.isReadable()) return;
            server.execute(() -> {
                if (!player.hasPermissionLevel(2)) return;
                var world = dimension(player.getWorld().getRegistryKey().getValue());
                var upload = offset == 0 ? new PlanUpload(id,token,world,new java.io.ByteArrayOutputStream()) : uploads.remove(player);
                if (upload == null || upload.id != id || upload.token != token || !upload.world.equals(world)
                        || offset != upload.data.size() || offset + bytes.length > DepotPlan.MAX_BYTES) return;
                upload.data.writeBytes(bytes);
                if (!last) { uploads.put(player,upload); return; }
                uploads.remove(player);
                var payload = upload.data.toString(java.nio.charset.StandardCharsets.UTF_8);
                java.util.function.BiConsumer<Boolean,String> send = (ok,value) -> server.execute(() -> {
                    if (!ServerPlayNetworking.canSend(player,DEPOT_PLAN)) return;
                    var reply = PacketByteBufs.create();
                    reply.writeLong(token);
                    byte[] data = String.valueOf(value).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    if (data.length > 1000000) {
                        reply.writeBoolean(false); reply.writeByteArray("车厂计划过大，请使用调度网站".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    } else { reply.writeBoolean(ok); reply.writeByteArray(data); }
                    ServerPlayNetworking.send(player,DEPOT_PLAN,reply);
                });
                MtrOperations.submit(world,sim -> SplitService.JSON.toJson(TimetableService.handle(sim,Long.toString(id),payload)),
                        result -> send.accept(true,result),error -> send.accept(false,error));
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(SERVICE, (server, player, handler, buffer, sender) -> {
            long id = buffer.readLong();
            boolean siding = buffer.readBoolean(), save = buffer.readBoolean();
            String front = save && siding ? buffer.readString(24) : null;
            String rear = save && siding ? buffer.readString(24) : null;
            SplitPlan plan = save && !siding ? new SplitPlan(buffer.readBoolean(), buffer.readBoolean(), buffer.readLong(),
                    buffer.readLong(), buffer.readLong(), buffer.readLong(), buffer.readBoolean()) : null;
            if (buffer.isReadable()) return;
            server.execute(() -> {
                if (!player.hasPermissionLevel(2)) return;
                var send = (Consumer<String>)value -> {
                    var reply = PacketByteBufs.create();
                    reply.writeLong(id).writeBoolean(siding).writeBoolean(save); reply.writeString(value, 500000);
                    ServerPlayNetworking.send(player,SERVICE,reply);
                };
                var world = dimension(player.getWorld().getRegistryKey().getValue());
                MtrOperations.submit(world, sim -> SplitService.JSON.toJson(SplitService.edit(sim,id,siding,plan,front,rear)),
                        result -> server.execute(() -> send.accept(result)), error -> server.execute(() -> send.accept(error)));
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(SIDING, (server, player, handler, buffer, sender) -> {
            long id = buffer.readLong();
            int action = buffer.readUnsignedByte();
            boolean value = action == 0 ? false : buffer.readBoolean();
            if (action > 2 || buffer.isReadable()) return;
            server.execute(() -> {
                var source = player.getCommandSource();
                if (!source.hasPermissionLevel(2)) {
                    player.sendMessage(Text.literal("需要管理员权限才能编辑侧线驾驶设置"), true);
                    return;
                }
                String world = dimension(source.getWorld().getRegistryKey().getValue());
                submit(source, sim -> {
                    Object siding = ((java.util.Map<?, ?>) MtrAccess.get(sim, "sidingIdMap")).get(id);
                    if (siding == null) throw new IllegalArgumentException("找不到侧线");
                    Object depot = MtrAccess.get(siding, "area");
                    if (depot == null) throw new IllegalArgumentException("请先将侧线划入车厂");
                    long depotId = MtrAccess.id(depot);
                    if (action == 1) MtrTuning.setSidingShunt(world + "/" + id, value);
                    if (action == 2) MtrTuning.setIgnoreOneWay(world, depotId, value);
                    return new SidingSettings(Boolean.TRUE.equals(MtrTuning.sidingShunt(world + "/" + id)),
                            MtrTuning.ignoreOneWay(world, depotId));
                }, settings -> {
                    var reply = PacketByteBufs.create();
                    reply.writeLong(id).writeBoolean(settings.shunt()).writeBoolean(settings.ignoreOneWay());
                    ServerPlayNetworking.send(player, SIDING, reply);
                });
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(ROUTE_PLAN, (server, player, handler, buffer, sender) -> {
            int action = buffer.readUnsignedByte();
            int value = buffer.readVarInt();
            String text = buffer.readString(256);
            if (buffer.isReadable() || action > 4 || value < 0 || value > 64) return;
            server.execute(() -> submit(player.getCommandSource(), sim -> switch (action) {
                case 0 -> MtrOperations.routePlanClear(sim, player.getUuid());
                case 1 -> MtrOperations.routePlanAdd(sim, player.getUuid(), value + 1, text);
                case 2 -> MtrOperations.routePlanDestination(sim, player.getUuid(), text);
                case 3 -> MtrOperations.routePlanUndo(sim, player.getUuid());
                default -> MtrOperations.routePlanCommit(sim, player.getUuid());
            }, result -> {
                if (result instanceof String message) player.sendMessage(Text.literal(message), true);
            }));
        });
        ServerPlayNetworking.registerGlobalReceiver(DRIVE, (server, player, handler, buffer, sender) -> {
            int action = buffer.readUnsignedByte();
            int option = action == 2 ? buffer.readVarInt() : 0;
            String expected = action == 2 ? buffer.readString(200) : "";
            if (action > 5 || buffer.isReadable() || action == 2 && !expected.contains("|")) return;
            server.execute(() -> submit(player.getCommandSource(), sim -> switch (action) {
                case 0 -> MtrOperations.toggleShunt(sim, player.getUuid());
                case 1 -> MtrOperations.reverseShunt(sim, player.getUuid());
                case 3 -> MtrOperations.drivingMode(sim, player.getUuid(), false);
                case 4 -> MtrOperations.openDoorSide(sim, player.getUuid(), 1);
                case 5 -> MtrOperations.openDoorSide(sim, player.getUuid(), 2);
                default -> MtrOperations.choose(sim, player.getUuid(), option, expected);
            }, message -> {
                player.sendMessage(Text.literal(message), true);
                if (action == 2 && ServerPlayNetworking.canSend(player, ROUTE_OK))
                    ServerPlayNetworking.send(player, ROUTE_OK, PacketByteBufs.create());
            }));
        });
    }

    private static int setDrivingMode(ServerCommandSource source, boolean shunt) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        UUID driver = source.getPlayerOrThrow().getUuid();
        submit(source, sim -> MtrOperations.drivingMode(sim, driver, shunt), message -> feedback(source, message));
        return 1;
    }

    private static <T> void submit(ServerCommandSource source, Function<Object, T> task, Consumer<T> result) {
        var server = source.getServer();
        MtrOperations.submit(dimension(source.getWorld().getRegistryKey().getValue()), task,
                value -> server.execute(() -> result.accept(value)), error -> server.execute(() -> source.sendError(Text.literal(error))));
    }

    static String dimension(Identifier id) { return id.getNamespace() + "/" + id.getPath(); }
    private static void feedback(ServerCommandSource source, String value) { source.sendFeedback(() -> Text.literal(value), false); }
}
