package crosis47.minecraft.sleepsync;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import org.bukkit.Bukkit;
import org.bukkit.World;

/**
 * Paper 26.3 exposes no API for completed clock saves. Read the actual SavedData
 * file on the server thread once its owning storage has no queued writes.
 */
final class PaperClockSave {
    private final Object storage;
    private final Method hasPendingWrites;
    private final Path file;
    private final Method readCompressed;
    private final Method defaultQuota;
    private final Method getCompound;
    private final Method getLong;
    private final Method getFloat;
    private final Method contains;

    PaperClockSave(World world, boolean shared) throws ReflectiveOperationException {
        if (!Bukkit.getMinecraftVersion().equals("26.3")) {
            throw new UnsupportedOperationException("Clock save inspection requires Paper 26.3");
        }
        Object level = world.getClass().getMethod("getHandle").invoke(world);
        Object owner = shared ? Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer())
            : level;
        storage = owner.getClass().getMethod("getDataStorage").invoke(owner);
        Object manager = level.getClass().getMethod("clockManager").invoke(level);
        Object type = manager.getClass().getField("TYPE").get(null);
        if (storage.getClass().getMethod("get", type.getClass()).invoke(storage, type) != manager) {
            throw new IllegalStateException("The clock does not belong to the expected Paper storage");
        }
        Object id = type.getClass().getMethod("id").invoke(type);
        Method getDataFile = storage.getClass().getDeclaredMethod("getDataFile", id.getClass());
        getDataFile.setAccessible(true);
        file = (Path) getDataFile.invoke(storage, id);
        hasPendingWrites = storage.getClass().getMethod("hasPendingWrites");

        Class<?> quota = Class.forName("net.minecraft.nbt.NbtAccounter");
        defaultQuota = quota.getMethod("defaultQuota");
        readCompressed = Class.forName("net.minecraft.nbt.NbtIo").getMethod("readCompressed", Path.class, quota);
        Class<?> tag = readCompressed.getReturnType();
        getCompound = tag.getMethod("getCompound", String.class);
        getLong = tag.getMethod("getLong", String.class);
        getFloat = tag.getMethod("getFloat", String.class);
        contains = tag.getMethod("contains", String.class);
    }

    StateStore.ClockSnapshot read(String clockKey) throws ReflectiveOperationException, IOException {
        // A completed save queue can include failed writes. Check the file even if the queue drained.
        if ((boolean) hasPendingWrites.invoke(storage) || Files.notExists(file)) return null;
        Object root = readCompressed.invoke(null, file, defaultQuota.invoke(null));
        Object data = getTag(getCompound, root, "data");
        Object clock = getTag(getCompound, data, clockKey);
        long time = (long) getTag(getLong, clock, "total_ticks");
        float rate = (boolean) contains.invoke(clock, "rate") ? (float) getTag(getFloat, clock, "rate") : 1f;
        if (!(rate > 0) || !Float.isFinite(rate)) throw new IOException("Invalid saved clock rate in " + file);
        return new StateStore.ClockSnapshot(time, rate);
    }

    Instant lastSaved() throws ReflectiveOperationException, IOException {
        if ((boolean) hasPendingWrites.invoke(storage)) return null;
        try {
            return Files.getLastModifiedTime(file).toInstant();
        } catch (NoSuchFileException missing) {
            return Instant.MIN;
        }
    }

    private Object getTag(Method getter, Object tag, String key) throws ReflectiveOperationException, IOException {
        Optional<?> value = (Optional<?>) getter.invoke(tag, key);
        if (value.isEmpty()) throw new IOException("Missing clock field " + key + " in " + file);
        return value.get();
    }
}
