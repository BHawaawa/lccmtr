package cn.lccmtr.mtr;

import net.fabricmc.loader.api.FabricLoader;
import java.nio.file.Files;
import java.nio.file.Path;

/** Keep existing installations on their original files, including the live SQLite directory. */
final class ConfigPaths {
    private static final Path CONFIG = FabricLoader.getInstance().getConfigDir();
    static final Path TUNING = preferCurrent("lccmtr.json", "lccuc-mtr.json");
    static final Path LIFTS = preferCurrent("lccmtr-lifts.json", "lccuc-mtr-lifts.json");
    static final Path DISPATCH = preferCurrent("lccmtr-dispatch", "lccuc-dispatch");

    private ConfigPaths() { }

    private static Path preferCurrent(String current, String legacy) {
        Path target = CONFIG.resolve(current);
        Path previous = CONFIG.resolve(legacy);
        return Files.notExists(target) && Files.exists(previous) ? previous : target;
    }
}
