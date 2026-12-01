package me.cortex.nvidium.iris;

import me.cortex.nvidium.Nvidium;
import net.fabricmc.loader.api.FabricLoader;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Writes generated shader sources and GL info logs to {@code <gameDir>/leatherjacket-debug/} so the user can send them back.
 * Never throws.
 */
final class IrisDebugDump {
    static final String DIR_NAME = "leatherjacket-debug";

    private IrisDebugDump() {}

    static Path dir() {
        return FabricLoader.getInstance().getGameDir().resolve(DIR_NAME);
    }

    /** Make a string safe for use in a file name. */
    static String sanitize(String s) {
        if (s == null || s.isEmpty()) return "unknown";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length() && b.length() < 96; i++) {
            char c = s.charAt(i);
            b.append(Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.' ? c : '_');
        }
        return b.toString();
    }

    static String packName() {
        try {
            return sanitize(net.irisshaders.iris.Iris.getCurrentPackName());
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** Writes {@code <pack>-<name>.<ext>}; null content is skipped. Returns the path written, or null. */
    static Path write(String name, String ext, String content) {
        if (content == null) return null;
        try {
            Path d = dir();
            Files.createDirectories(d);
            Path f = d.resolve(packName() + "-" + sanitize(name) + "." + ext);
            Files.writeString(f, content, StandardCharsets.UTF_8);
            return f;
        } catch (Throwable t) {
            Nvidium.LOGGER.warn("[Nvidium/Iris] Failed to write debug dump {}.{}: {}", name, ext, t.toString());
            return null;
        }
    }

    static String stackTrace(Throwable t) {
        if (t == null) return "";
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }
}
