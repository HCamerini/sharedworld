package link.sharedworld.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PendingDatapacksTest {
    @TempDir
    Path tempDir;

    @Test
    void addedDatapackIsListedAndInstalledIntoTheWorldOnHostStart() throws Exception {
        ManagedWorldStore store = new ManagedWorldStore(this.tempDir.resolve("worlds"));
        PendingDatapacks pending = new PendingDatapacks(store);
        Path datapack = zip(this.tempDir.resolve("more-mobs.zip"), "pack.mcmeta", "data/mobs/x.json");

        assertEquals("more-mobs.zip", pending.add("world-1", datapack));
        assertEquals(List.of("more-mobs.zip"), pending.list("world-1"));
        assertTrue(Files.exists(datapack), "the picked file is copied, never moved");

        Path worldDirectory = Files.createDirectories(store.workingCopy("world-1"));
        assertEquals(List.of("more-mobs.zip"), pending.installInto("world-1", worldDirectory));
        assertTrue(Files.isRegularFile(worldDirectory.resolve("datapacks").resolve("more-mobs.zip")));
        assertEquals(List.of(), pending.list("world-1"));
        assertEquals(List.of(), pending.installInto("world-1", worldDirectory));
    }

    @Test
    void sameNameReplacesThePendingAndTheInstalledCopy() throws Exception {
        ManagedWorldStore store = new ManagedWorldStore(this.tempDir.resolve("worlds"));
        PendingDatapacks pending = new PendingDatapacks(store);
        Path worldDirectory = Files.createDirectories(store.workingCopy("world-1"));
        Files.createDirectories(worldDirectory.resolve("datapacks"));
        Files.writeString(worldDirectory.resolve("datapacks").resolve("pack.zip"), "old");

        pending.add("world-1", zip(this.tempDir.resolve("a").resolve("pack.zip"), "pack.mcmeta"));
        pending.add("world-1", zip(this.tempDir.resolve("b").resolve("pack.zip"), "pack.mcmeta", "extra.txt"));
        assertEquals(List.of("pack.zip"), pending.list("world-1"));

        pending.installInto("world-1", worldDirectory);
        assertFalse(Files.readString(worldDirectory.resolve("datapacks").resolve("pack.zip"), StandardCharsets.ISO_8859_1).equals("old"));
    }

    @Test
    void pendingDatapacksAreKeptPerWorldAndCanBeCleared() throws Exception {
        ManagedWorldStore store = new ManagedWorldStore(this.tempDir.resolve("worlds"));
        PendingDatapacks pending = new PendingDatapacks(store);
        pending.add("world-1", zip(this.tempDir.resolve("one.zip"), "pack.mcmeta"));
        pending.add("world-2", zip(this.tempDir.resolve("two.zip"), "pack.mcmeta"));

        pending.clear("world-1");
        assertEquals(List.of(), pending.list("world-1"));
        assertEquals(List.of("two.zip"), pending.list("world-2"));
    }

    @Test
    void rejectsFilesThatAreNotDatapacks() throws Exception {
        ManagedWorldStore store = new ManagedWorldStore(this.tempDir.resolve("worlds"));
        PendingDatapacks pending = new PendingDatapacks(store);
        Path noMcmeta = zip(this.tempDir.resolve("resources.zip"), "assets/x.png");
        Path nestedMcmeta = zip(this.tempDir.resolve("nested.zip"), "MyPack/pack.mcmeta");
        Path notZip = Files.writeString(this.tempDir.resolve("broken.zip"), "not a zip");
        Path wrongExtension = zip(this.tempDir.resolve("pack.jar"), "pack.mcmeta");

        for (Path invalid : List.of(noMcmeta, nestedMcmeta, notZip, wrongExtension, this.tempDir.resolve("missing.zip"))) {
            assertThrows(PendingDatapacks.InvalidDatapackException.class, () -> pending.add("world-1", invalid), invalid.toString());
        }
        assertEquals(List.of(), pending.list("world-1"));
    }

    @Test
    void selectionSplitsInstancePacksAndWorldPacksIntoInactiveAndActive() throws Exception {
        ManagedWorldStore store = new ManagedWorldStore(this.tempDir.resolve("worlds"));
        PendingDatapacks pending = new PendingDatapacks(store);
        Path source = Files.createDirectories(this.tempDir.resolve("instance-datapacks"));
        zip(source.resolve("alpha.zip"), "pack.mcmeta");
        Files.createDirectories(source.resolve("folder-pack"));
        Files.writeString(source.resolve("folder-pack").resolve("pack.mcmeta"), "{}");
        Files.createDirectories(source.resolve("not-a-pack"));
        zip(source.resolve("shared.zip"), "pack.mcmeta");
        Path worldPacks = Files.createDirectories(store.workingCopy("world-1").resolve("datapacks"));
        zip(worldPacks.resolve("shared.zip"), "pack.mcmeta");
        zip(worldPacks.resolve("world-only.zip"), "pack.mcmeta");

        PendingDatapacks.Selection selection = pending.selection("world-1", source);
        assertEquals(List.of("shared.zip", "world-only.zip"), names(selection.active()));
        assertEquals(List.of("alpha.zip", "folder-pack"), names(selection.inactive()));

        pending.activate("world-1", source, "folder-pack");
        pending.deactivate("world-1", "world-only.zip");
        selection = pending.selection("world-1", source);
        assertEquals(List.of("folder-pack", "shared.zip"), names(selection.active()));
        assertEquals(PendingDatapacks.EntryState.PENDING_ADD, selection.active().get(0).state());
        assertEquals(List.of("alpha.zip", "world-only.zip"), names(selection.inactive()));
        assertEquals(PendingDatapacks.EntryState.PENDING_REMOVE, selection.inactive().get(1).state());
        assertEquals(2, pending.pendingChangeCount("world-1"));

        // Undo both, then redo and apply.
        pending.deactivate("world-1", "folder-pack");
        pending.activate("world-1", source, "world-only.zip");
        assertEquals(0, pending.pendingChangeCount("world-1"));

        pending.activate("world-1", source, "folder-pack");
        pending.deactivate("world-1", "world-only.zip");
        assertEquals(List.of("folder-pack"), pending.installInto("world-1", store.workingCopy("world-1")));
        assertTrue(Files.isRegularFile(worldPacks.resolve("folder-pack").resolve("pack.mcmeta")));
        assertFalse(Files.exists(worldPacks.resolve("world-only.zip")));
        assertTrue(Files.isDirectory(source.resolve("folder-pack")), "the instance copy is never moved");
        assertEquals(0, pending.pendingChangeCount("world-1"));
        assertEquals(List.of("folder-pack", "shared.zip"), names(pending.selection("world-1", source).active()));
    }

    @Test
    void rejectsUnsafeNames() {
        ManagedWorldStore store = new ManagedWorldStore(this.tempDir.resolve("worlds"));
        PendingDatapacks pending = new PendingDatapacks(store);
        assertThrows(IOException.class, () -> pending.deactivate("world-1", "../escape.zip"));
        assertThrows(IOException.class, () -> pending.activate("world-1", this.tempDir, ".."));
    }

    private static List<String> names(List<PendingDatapacks.Entry> entries) {
        return entries.stream().map(PendingDatapacks.Entry::name).toList();
    }

    private static Path zip(Path target, String... entries) throws IOException {
        Files.createDirectories(target.getParent());
        try (OutputStream out = Files.newOutputStream(target); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String entry : entries) {
                zip.putNextEntry(new ZipEntry(entry));
                zip.write(("content of " + entry + " in " + target.getFileName()).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return target;
    }
}
