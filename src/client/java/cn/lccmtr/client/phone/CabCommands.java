package cn.lccmtr.client.phone;

/** Local chat commands, without the leading slash. Never pass binding codes to the game server. */
public final class CabCommands {
    private CabCommands() { }

    /** Returns null only for commands that should continue to the game server. */
    public static String handle(String command, CabServer server) {
        String[] parts = command.strip().split("\\s+", 3);
        if (parts.length < 2 || !(parts[0].equals("lccmtr") || parts[0].equals("lccuc_mtr"))) return null;
        if (parts[1].equals("unbind")) {
            if (parts.length != 2) return "用法：/lccmtr unbind";
            if (server == null || !server.connected()) return "当前未绑定手机驾驶台";
            server.disconnect();
            return "手机驾驶台已断开";
        }
        if (!parts[1].equals("bind")) return null;
        if (server == null) return "手机驾驶台服务未开启";
        if (server.connected()) return "已绑定手机驾驶台，请先输入 /lccmtr unbind 断开";
        if (parts.length != 3 || !parts[2].matches("[0-9]{8}")) return "用法：/lccmtr bind <手机显示的8位数字绑定码>";
        if (server.pending() == null) return "当前没有等待绑定的手机，请在手机上重新选择这台电脑";
        if (!server.approve(parts[2])) return "绑定码不正确或已过期";
        return "手机驾驶台已绑定，输入 /lccmtr unbind 可断开";
    }
}
