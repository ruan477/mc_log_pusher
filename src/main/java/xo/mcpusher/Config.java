package xo.mcpusher;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Plain JSON config, reload-by-restart only, kept tiny on purpose. */
public final class Config {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public boolean enabled = true;
    /** Where the Kira plugin listens. Loopback only; never expose this. */
    public String endpoint = "http://127.0.0.1:25599/event";
    /** Rolling average of the last 100 ticks, in milliseconds. 50ms == 20 TPS ceiling. */
    public double tick_threshold_ms = 2000.0;
    /** A single tick this much worse than the threshold is reported as a spike. */
    public double spike_multiplier = 1.0;
    /** Minimum gap between two tick_lag pushes, seconds. */
    public int cooldown_seconds = 30;
    /** Heartbeat interval in seconds; 0 disables. Missing heartbeats mean the server died. */
    public int heartbeat_seconds = 5;
    /** HTTP connect/response budget, milliseconds. */
    public int timeout_ms = 800;

    public static Config load() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("mc-pusher.json");
        Config config = new Config();
        try {
            if (Files.exists(path)) {
                try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                    Config loaded = GSON.fromJson(reader, Config.class);
                    if (loaded != null) {
                        config = loaded;
                    }
                }
            } else {
                Files.createDirectories(path.getParent());
                try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                    GSON.toJson(config, writer);
                }
            }
        } catch (Exception ignored) {
            // Defaults are safe; a broken config must never stop the server.
        }
        return config;
    }
}
