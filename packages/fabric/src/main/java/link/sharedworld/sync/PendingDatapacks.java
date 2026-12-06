package link.sharedworld.sync;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Datapacks the owner added from a shared world's Settings tab, waiting to be
 * installed. A shared world's files only change under a host session, so a
 * picked datapack is parked next to the world's local data
 * ({@code <world container>/pending-datapacks/}) and moved into the world's
 * {@code datapacks/} folder the next time this player hosts it, before the
 * integrated server starts. Vanilla then enables it automatically ("Found new
 * data pack ..., loading it automatically") and the normal autosave/release
 * sync carries it to the cloud and to every other member.
 *
 * <p>Loader- and version-neutral (plain files), so it is unit-testable.
 */
public final class PendingDatapacks {
    static final String PENDING_DIRECTORY = "pending-datapacks";
    static final String WORLD_DATAPACKS_DIRECTORY = "datapacks";

    private final ManagedWorldStore worldStore;

    public PendingDatapacks(ManagedWorldStore worldStore) {
        this.worldStore = worldStore;
    }

    public Path pendingDirectory(String worldId) {
        return this.worldStore.worldContainer(worldId).resolve(PENDING_DIRECTORY);
    }

    /** File names of the datapacks waiting for this world, sorted. */
    public List<String> list(String worldId) {
        Path directory = this.pendingDirectory(worldId);
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(directory)) {
            return entries
                    .filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .filter(PendingDatapacks::isZipName)
                    .sorted()
                    .toList();
        } catch (IOException exception) {
            return List.of();
        }
    }

    /**
     * Validates {@code datapackZip} as a datapack and parks a copy for this
     * world; a pending datapack with the same file name is replaced.
     */
    public String add(String worldId, Path datapackZip) throws InvalidDatapackException, IOException {
        validate(datapackZip);
        Path directory = this.pendingDirectory(worldId);
        Files.createDirectories(directory);
        String fileName = datapackZip.getFileName().toString();
        Path target = directory.resolve(fileName);
        Path temp = directory.resolve(fileName + ".tmp");
        Files.copy(datapackZip, temp, StandardCopyOption.REPLACE_EXISTING);
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        return fileName;
    }

    /** Drops every datapack waiting for this world. */
    public void clear(String worldId) {
        WorldSyncSupport.deleteRecursivelyQuietly(this.pendingDirectory(worldId));
    }

    /**
     * Moves every pending datapack into {@code worldDirectory/datapacks},
     * replacing same-named files, and returns the installed names. A datapack
     * stays pending if it could not be moved, so the next host start retries it.
     */
    public List<String> installInto(String worldId, Path worldDirectory) throws IOException {
        List<String> pending = this.list(worldId);
        if (pending.isEmpty()) {
            return List.of();
        }
        Path datapacks = worldDirectory.resolve(WORLD_DATAPACKS_DIRECTORY);
        Files.createDirectories(datapacks);
        Path directory = this.pendingDirectory(worldId);
        List<String> installed = new ArrayList<>();
        for (String fileName : pending) {
            Files.move(directory.resolve(fileName), datapacks.resolve(fileName), StandardCopyOption.REPLACE_EXISTING);
            installed.add(fileName);
        }
        return installed;
    }

    /** A datapack is a .zip with pack.mcmeta at its root. */
    static void validate(Path datapackZip) throws InvalidDatapackException {
        if (datapackZip == null || !Files.isRegularFile(datapackZip)) {
            throw new InvalidDatapackException("not a file");
        }
        if (!isZipName(datapackZip.getFileName().toString())) {
            throw new InvalidDatapackException("not a .zip file");
        }
        try (ZipFile zip = new ZipFile(datapackZip.toFile())) {
            if (zip.getEntry("pack.mcmeta") == null) {
                throw new InvalidDatapackException("no pack.mcmeta at the root of the zip");
            }
        } catch (ZipException exception) {
            throw new InvalidDatapackException("not a valid zip file");
        } catch (IOException exception) {
            throw new InvalidDatapackException("could not be read: " + exception.getMessage());
        }
    }

    private static boolean isZipName(String fileName) {
        return fileName.toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    /** The picked file is not a usable datapack; the message says why. */
    public static final class InvalidDatapackException extends Exception {
        public InvalidDatapackException(String message) {
            super(message);
        }
    }
}
