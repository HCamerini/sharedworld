package link.sharedworld.sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Datapack changes the owner made from a shared world's Settings tab, waiting
 * to be applied. A shared world's files only change under a host session, so
 * the changes are parked next to the world's local data and applied to the
 * world's {@code datapacks/} folder the next time this player hosts it, before
 * the integrated server starts:
 * <ul>
 *   <li>additions: copies of the picked packs in
 *       {@code <world container>/pending-datapacks/} (a {@code .zip} or a
 *       folder, each with {@code pack.mcmeta} at its root), moved in;
 *       vanilla then enables them automatically ("Found new data pack ...,
 *       loading it automatically");</li>
 *   <li>removals: names listed in
 *       {@code <world container>/pending-datapacks-removed.txt}, deleted from
 *       the world's folder; vanilla drops a missing pack from the enabled list
 *       on load.</li>
 * </ul>
 * The normal autosave/release sync then carries the result to the cloud and
 * every other member.
 *
 * <p>Loader- and version-neutral (plain files), so it is unit-testable.
 */
public final class PendingDatapacks {
    static final String PENDING_DIRECTORY = "pending-datapacks";
    static final String REMOVALS_FILE = "pending-datapacks-removed.txt";
    static final String WORLD_DATAPACKS_DIRECTORY = "datapacks";
    private static final String PACK_METADATA = "pack.mcmeta";
    private static final String TEMP_SUFFIX = ".tmp";

    private final ManagedWorldStore worldStore;

    public PendingDatapacks(ManagedWorldStore worldStore) {
        this.worldStore = worldStore;
    }

    public Path pendingDirectory(String worldId) {
        return this.worldStore.worldContainer(worldId).resolve(PENDING_DIRECTORY);
    }

    private Path removalsFile(String worldId) {
        return this.worldStore.worldContainer(worldId).resolve(REMOVALS_FILE);
    }

    /** Names of the datapacks waiting to be added to this world, sorted. */
    public List<String> list(String worldId) {
        return listPacks(this.pendingDirectory(worldId));
    }

    /** Names of the world's datapacks waiting to be removed, sorted. */
    public List<String> removals(String worldId) {
        Path file = this.removalsFile(worldId);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            Set<String> names = new TreeSet<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String name = line.strip();
                if (isSafeName(name)) {
                    names.add(name);
                }
            }
            return List.copyOf(names);
        } catch (IOException exception) {
            return List.of();
        }
    }

    /** Pending additions plus pending removals: what the next host start will change. */
    public int pendingChangeCount(String worldId) {
        return this.list(worldId).size() + this.removals(worldId).size();
    }

    /**
     * Validates {@code datapackZip} as a datapack and parks a copy for this
     * world; a pending datapack with the same file name is replaced.
     */
    public String add(String worldId, Path datapackZip) throws InvalidDatapackException, IOException {
        validate(datapackZip);
        return this.copyIntoPending(worldId, datapackZip);
    }

    /** Drops every datapack change waiting for this world. */
    public void clear(String worldId) {
        WorldSyncSupport.deleteRecursivelyQuietly(this.pendingDirectory(worldId));
        try {
            Files.deleteIfExists(this.removalsFile(worldId));
        } catch (IOException ignored) {
            // Best effort, like the directory delete above.
        }
    }

    /**
     * The two columns of the datapack screen. {@code active}: the world's packs
     * (its local copy) minus pending removals plus pending additions.
     * {@code inactive}: packs in {@code sourceDirectory} (the instance's
     * datapacks folder) that are not active, plus world packs pending removal
     * (so a removal can be undone even if the pack is not in the source folder).
     */
    public Selection selection(String worldId, Path sourceDirectory) {
        Set<String> removals = new LinkedHashSet<>(this.removals(worldId));
        Set<String> additions = new LinkedHashSet<>(this.list(worldId));
        List<String> worldPacks = listPacks(this.worldStore.workingCopy(worldId).resolve(WORLD_DATAPACKS_DIRECTORY));

        List<Entry> active = new ArrayList<>();
        Set<String> activeNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : worldPacks) {
            if (!removals.contains(name) && !additions.contains(name)) {
                active.add(new Entry(name, EntryState.IN_WORLD));
                activeNames.add(name);
            }
        }
        for (String name : additions) {
            active.add(new Entry(name, EntryState.PENDING_ADD));
            activeNames.add(name);
        }
        active.sort(Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER));

        List<Entry> inactive = new ArrayList<>();
        Set<String> inactiveNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : removals) {
            if (worldPacks.contains(name) && !activeNames.contains(name)) {
                inactive.add(new Entry(name, EntryState.PENDING_REMOVE));
                inactiveNames.add(name);
            }
        }
        for (String name : listPacks(sourceDirectory)) {
            if (!activeNames.contains(name) && !inactiveNames.contains(name)) {
                inactive.add(new Entry(name, EntryState.AVAILABLE));
                inactiveNames.add(name);
            }
        }
        inactive.sort(Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER));
        return new Selection(List.copyOf(active), List.copyOf(inactive));
    }

    /** Moves an inactive pack to the active column (the {@code >} arrow). */
    public void activate(String worldId, Path sourceDirectory, String name) throws InvalidDatapackException, IOException {
        requireSafeName(name);
        List<String> removals = new ArrayList<>(this.removals(worldId));
        if (removals.remove(name)) {
            // Undoing a pending removal: the world still has the pack.
            this.writeRemovals(worldId, removals);
            return;
        }
        Path source = sourceDirectory.resolve(name);
        validate(source);
        this.copyIntoPending(worldId, source);
    }

    /** Moves an active pack to the inactive column (the {@code <} arrow). */
    public void deactivate(String worldId, String name) throws IOException {
        requireSafeName(name);
        Path pending = this.pendingDirectory(worldId).resolve(name);
        if (Files.exists(pending)) {
            WorldSyncSupport.deleteRecursivelyQuietly(pending);
            return;
        }
        List<String> removals = new ArrayList<>(this.removals(worldId));
        if (!removals.contains(name)) {
            removals.add(name);
            this.writeRemovals(worldId, removals);
        }
    }

    /**
     * Applies the pending changes to {@code worldDirectory/datapacks}: removals
     * are deleted, additions moved in (replacing same-named packs). Returns the
     * added names. An addition stays pending if it could not be moved, so the
     * next host start retries it.
     */
    public List<String> installInto(String worldId, Path worldDirectory) throws IOException {
        Path datapacks = worldDirectory.resolve(WORLD_DATAPACKS_DIRECTORY);
        List<String> removals = this.removals(worldId);
        for (String name : removals) {
            WorldSyncSupport.deleteRecursivelyQuietly(datapacks.resolve(name));
        }
        if (!removals.isEmpty()) {
            Files.deleteIfExists(this.removalsFile(worldId));
        }
        List<String> pending = this.list(worldId);
        if (pending.isEmpty()) {
            return List.of();
        }
        Files.createDirectories(datapacks);
        Path directory = this.pendingDirectory(worldId);
        List<String> installed = new ArrayList<>();
        for (String name : pending) {
            Path target = datapacks.resolve(name);
            if (Files.isDirectory(target)) {
                WorldSyncSupport.deleteRecursivelyQuietly(target);
            }
            Files.move(directory.resolve(name), target, StandardCopyOption.REPLACE_EXISTING);
            installed.add(name);
        }
        return installed;
    }

    /** A datapack is a .zip or a folder with pack.mcmeta at its root. */
    public static void validate(Path datapack) throws InvalidDatapackException {
        if (datapack == null || !Files.exists(datapack)) {
            throw new InvalidDatapackException("not found");
        }
        if (Files.isDirectory(datapack)) {
            if (!Files.isRegularFile(datapack.resolve(PACK_METADATA))) {
                throw new InvalidDatapackException("no pack.mcmeta in the folder");
            }
            return;
        }
        if (!isZipName(datapack.getFileName().toString())) {
            throw new InvalidDatapackException("not a .zip file");
        }
        try (ZipFile zip = new ZipFile(datapack.toFile())) {
            if (zip.getEntry(PACK_METADATA) == null) {
                throw new InvalidDatapackException("no pack.mcmeta at the root of the zip");
            }
        } catch (ZipException exception) {
            throw new InvalidDatapackException("not a valid zip file");
        } catch (IOException exception) {
            throw new InvalidDatapackException("could not be read: " + exception.getMessage());
        }
    }

    /** Valid datapacks directly inside {@code directory}, by name, sorted; empty if missing. */
    public static List<String> listPacks(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(directory)) {
            return entries
                    .filter(path -> !path.getFileName().toString().endsWith(TEMP_SUFFIX))
                    .filter(PendingDatapacks::isPack)
                    .map(path -> path.getFileName().toString())
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .toList();
        } catch (IOException exception) {
            return List.of();
        }
    }

    private static boolean isPack(Path path) {
        try {
            validate(path);
            return true;
        } catch (InvalidDatapackException exception) {
            return false;
        }
    }

    private String copyIntoPending(String worldId, Path source) throws IOException {
        Path directory = this.pendingDirectory(worldId);
        Files.createDirectories(directory);
        String name = source.getFileName().toString();
        Path target = directory.resolve(name);
        Path temp = directory.resolve(name + TEMP_SUFFIX);
        WorldSyncSupport.deleteRecursivelyQuietly(temp);
        copyRecursively(source, temp);
        WorldSyncSupport.deleteRecursivelyQuietly(target);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        return name;
    }

    private static void copyRecursively(Path source, Path target) throws IOException {
        if (!Files.isDirectory(source)) {
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private void writeRemovals(String worldId, List<String> removals) throws IOException {
        Path file = this.removalsFile(worldId);
        if (removals.isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }
        Files.createDirectories(file.getParent());
        Files.write(file, new TreeSet<>(removals), StandardCharsets.UTF_8);
    }

    private static boolean isSafeName(String name) {
        return name != null
                && !name.isBlank()
                && !name.equals(".")
                && !name.equals("..")
                && name.indexOf('/') < 0
                && name.indexOf('\\') < 0
                && !name.endsWith(TEMP_SUFFIX);
    }

    private static void requireSafeName(String name) throws IOException {
        if (!isSafeName(name)) {
            throw new IOException("Invalid datapack name: " + name);
        }
    }

    private static boolean isZipName(String fileName) {
        return fileName.toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    public enum EntryState {
        /** In the world's datapacks folder, staying. */
        IN_WORLD,
        /** Will be added at the next host start. */
        PENDING_ADD,
        /** In the world, will be removed at the next host start. */
        PENDING_REMOVE,
        /** Only in the instance's datapacks folder. */
        AVAILABLE
    }

    public record Entry(String name, EntryState state) {
    }

    public record Selection(List<Entry> active, List<Entry> inactive) {
    }

    /** The picked file is not a usable datapack; the message says why. */
    public static final class InvalidDatapackException extends Exception {
        public InvalidDatapackException(String message) {
            super(message);
        }
    }
}
