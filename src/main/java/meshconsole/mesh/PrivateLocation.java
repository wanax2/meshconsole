package meshconsole.mesh;

import meshconsole.DataDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * 1.29.14: your own node's exact location, kept only in this computer's data folder (my-location.txt) and used only to
 * draw your node on the map. It is never sent to the radio or over the mesh: the radio keeps its own (fixed or GPS)
 * position and broadcasts it at the channel's position precision, so the blurred location is what others see.
 * Distances and bearings the BBS sends out still use the radio's position, not this one.
 */
public final class PrivateLocation {
    private PrivateLocation() { }

    private static volatile double lat, lon;
    private static volatile boolean set, onWeb;
    private static volatile long loadedMod = -2;

    private static Path file() { return DataDir.file("my-location.txt"); }

    private static synchronized void load() {
        try {
            Path f = file();
            long m = Files.exists(f) ? Files.getLastModifiedTime(f).toMillis() : -1;
            if (m == loadedMod) return;
            loadedMod = m; set = false; onWeb = false;
            if (m < 0) return;
            String[] p = Files.readString(f, StandardCharsets.UTF_8).trim().split("\\s*,\\s*");
            double la = Double.parseDouble(p[0]), lo = Double.parseDouble(p[1]);
            if (Math.abs(la) > 90 || Math.abs(lo) > 180 || (la == 0 && lo == 0)) return;
            lat = la; lon = lo; set = true;
            onWeb = p.length > 2 && p[2].equalsIgnoreCase("web");
        } catch (Exception e) { set = false; }
    }

    public static boolean isSet() { load(); return set; }
    public static boolean onWebMap() { load(); return set && onWeb; }
    public static double lat() { load(); return lat; }
    public static double lon() { load(); return lon; }

    public static synchronized void save(double la, double lo, boolean web) throws java.io.IOException {
        Files.writeString(file(), String.format(Locale.ROOT, "%.6f,%.6f%s%n", la, lo, web ? ",web" : ""), StandardCharsets.UTF_8);
        loadedMod = -2;
    }

    public static synchronized void clear() throws java.io.IOException { Files.deleteIfExists(file()); loadedMod = -2; }

    /** True for our own node when a private location is set. */
    public static boolean applies(NodeEntry n, int myNum) { return n != null && n.num == myNum && isSet(); }
}
