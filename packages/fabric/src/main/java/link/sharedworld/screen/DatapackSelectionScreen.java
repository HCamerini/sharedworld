package link.sharedworld.screen;

import link.sharedworld.SharedWorldClient;
import link.sharedworld.sync.ManagedWorldStore;
import link.sharedworld.sync.PendingDatapacks;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Datapack picker shaped like vanilla's resource pack screen: Inactive on the
 * left (packs in the instance's {@code datapacks} folder), Active on the right
 * (the world's packs), arrows (or a double-click) to move a pack across.
 *
 * <p>A shared world's files only change under a host session, so every move
 * is recorded as a pending change ({@link PendingDatapacks}) and applied the
 * next time this player hosts the world; the sync then carries it to the
 * cloud and every member. Changes are saved as they are made.
 */
public final class DatapackSelectionScreen extends link.sharedworld.versioned.VersionedScreen implements DatapackSelectionList.Host {
    private static final int LIST_TOP = 58;
    private static final int ARROW_COLUMN = 32;
    private static final int SIDE_MARGIN = 12;

    private final Screen parent;
    private final String worldId;
    private final boolean editable;
    private final PendingDatapacks pendingDatapacks;
    private final Path sourceDirectory;
    private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, 33, 36);

    private DatapackSelectionList inactiveList;
    private DatapackSelectionList activeList;
    private Button activateButton;
    private Button deactivateButton;
    private Button addFileButton;
    private Component status;
    private boolean statusIsError;

    public DatapackSelectionScreen(Screen parent, ManagedWorldStore worldStore, String worldId, String worldName, boolean editable) {
        super(Component.translatable("screen.sharedworld.datapacks_title", worldName == null ? "" : worldName));
        this.parent = parent;
        this.worldId = worldId;
        this.editable = editable;
        this.pendingDatapacks = new PendingDatapacks(worldStore);
        this.sourceDirectory = net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath().resolve("datapacks");
    }

    @Override
    protected void init() {
        this.clearWidgets();
        LinearLayout footer = this.layout.addToFooter(link.sharedworld.versioned.LayoutCompat.horizontalLayout(8));
        this.addFileButton = footer.addChild(Button.builder(
                        Component.translatable("screen.sharedworld.datapacks_add_file"),
                        ignored -> this.pickFile())
                .tooltip(Tooltip.create(Component.translatable("screen.sharedworld.datapacks_add_file_tooltip")))
                .width(150)
                .build());
        footer.addChild(Button.builder(Component.translatable("gui.done"), ignored -> this.onClose())
                .width(150)
                .build());
        this.layout.visitWidgets(this::addRenderableWidget);

        this.inactiveList = this.addRenderableWidget(new DatapackSelectionList(this.minecraft, this));
        this.activeList = this.addRenderableWidget(new DatapackSelectionList(this.minecraft, this));
        this.activateButton = this.addRenderableWidget(Button.builder(Component.literal(">"), ignored -> this.moveSelected(true))
                .tooltip(Tooltip.create(Component.translatable("screen.sharedworld.datapacks_activate")))
                .width(20)
                .build());
        this.deactivateButton = this.addRenderableWidget(Button.builder(Component.literal("<"), ignored -> this.moveSelected(false))
                .tooltip(Tooltip.create(Component.translatable("screen.sharedworld.datapacks_deactivate")))
                .width(20)
                .build());

        this.reload(null, null);
        this.repositionElements();
        this.updateButtons();
    }

    @Override
    protected void repositionElements() {
        this.layout.arrangeElements();
        int listBottom = this.height - this.layout.getFooterHeight() - 22;
        int listHeight = Math.max(48, listBottom - LIST_TOP);
        int columnWidth = Math.max(80, (this.width - SIDE_MARGIN * 2 - ARROW_COLUMN) / 2);
        int leftX = SIDE_MARGIN;
        int rightX = leftX + columnWidth + ARROW_COLUMN;
        this.inactiveList.setBounds(leftX, LIST_TOP, columnWidth, listHeight);
        this.activeList.setBounds(rightX, LIST_TOP, columnWidth, listHeight);
        int arrowX = leftX + columnWidth + (ARROW_COLUMN - 20) / 2;
        int middle = LIST_TOP + listHeight / 2;
        this.activateButton.setPosition(arrowX, middle - 24);
        this.deactivateButton.setPosition(arrowX, middle + 4);
    }

    @Override
    public void onClose() {
        link.sharedworld.versioned.ClientCompat.setScreen(this.minecraft, this.parent);
    }

    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        this.updateButtons();
        this.sharedworldRenderMenuBackground(guiGraphics);
        super.render(guiGraphics, mouseX, mouseY, partialTick);
        guiGraphics.drawCenteredString(this.font, this.title, this.width / 2, 12, 0xFFFFFFFF);
        guiGraphics.drawCenteredString(this.font, Component.translatable("screen.sharedworld.datapacks_hint"), this.width / 2, 26, 0xFFA0A0A0);
        int columnWidth = this.inactiveList.boundsWidth();
        guiGraphics.drawCenteredString(this.font, Component.translatable("screen.sharedworld.datapacks_inactive"),
                this.inactiveList.boundsX() + columnWidth / 2, LIST_TOP - 12, 0xFFFFFFFF);
        guiGraphics.drawCenteredString(this.font, Component.translatable("screen.sharedworld.datapacks_active"),
                this.activeList.boundsX() + this.activeList.boundsWidth() / 2, LIST_TOP - 12, 0xFFFFFFFF);
        int bottomTextY = this.inactiveList.boundsY() + this.inactiveList.boundsHeight() + 7;
        Component bottom = this.status != null
                ? this.status
                : Component.translatable("screen.sharedworld.datapacks_folder", this.sourceDirectory.toString());
        int color = this.status == null ? 0xFF808080 : this.statusIsError ? 0xFFFF5555 : 0xFF55FF55;
        String text = link.sharedworld.SharedWorldText.truncateLeading(this.font, bottom.getString(), this.width - 24);
        guiGraphics.drawCenteredString(this.font, Component.literal(text), this.width / 2, bottomTextY, color);
    }

    @Override
    public void onDatapackSelected(DatapackSelectionList list, PendingDatapacks.Entry entry) {
        // One selection across both columns, like vanilla's pack screen.
        (list == this.inactiveList ? this.activeList : this.inactiveList).clearSelection();
        this.updateButtons();
    }

    @Override
    public void onDatapackActivated(DatapackSelectionList list, PendingDatapacks.Entry entry) {
        this.move(entry, list == this.inactiveList);
    }

    private void moveSelected(boolean activate) {
        PendingDatapacks.Entry entry = (activate ? this.inactiveList : this.activeList).selectedPack();
        if (entry != null) {
            this.move(entry, activate);
        }
    }

    private void move(PendingDatapacks.Entry entry, boolean activate) {
        if (!this.editable) {
            return;
        }
        try {
            if (activate) {
                this.pendingDatapacks.activate(this.worldId, this.sourceDirectory, entry.name());
            } else {
                this.pendingDatapacks.deactivate(this.worldId, entry.name());
            }
            this.status = null;
        } catch (PendingDatapacks.InvalidDatapackException exception) {
            SharedWorldClient.LOGGER.info("SharedWorld rejected datapack {}: {}", entry.name(), exception.getMessage());
            this.setError(Component.translatable("screen.sharedworld.settings_datapacks_invalid"));
        } catch (Exception exception) {
            SharedWorldClient.LOGGER.warn("SharedWorld could not change datapack {}", entry.name(), exception);
            this.setError(Component.translatable("screen.sharedworld.settings_datapacks_failed", String.valueOf(exception.getMessage())));
        }
        // Keep the moved pack selected in its new column so it can be moved back.
        this.reload(activate ? null : entry.name(), activate ? entry.name() : null);
    }

    private void reload(String selectInactive, String selectActive) {
        PendingDatapacks.Selection selection = this.pendingDatapacks.selection(this.worldId, this.sourceDirectory);
        this.inactiveList.setEntries(selection.inactive(), selectInactive);
        this.activeList.setEntries(selection.active(), selectActive);
        this.updateButtons();
    }

    /** Copies a picked .zip into the instance's datapacks folder, where it shows up as inactive. */
    private void pickFile() {
        link.sharedworld.versioned.FileDialogCompat.openZipFile(
                Component.translatable("screen.sharedworld.settings_datapacks_picker_title").getString(),
                selected -> {
                    if (selected == null || link.sharedworld.versioned.ClientCompat.currentScreen(this.minecraft) != this) {
                        return;
                    }
                    Path picked = Path.of(selected);
                    try {
                        PendingDatapacks.validate(picked);
                        Files.createDirectories(this.sourceDirectory);
                        Path target = this.sourceDirectory.resolve(picked.getFileName().toString());
                        if (!picked.toAbsolutePath().normalize().equals(target.toAbsolutePath().normalize())) {
                            Files.copy(picked, target, StandardCopyOption.REPLACE_EXISTING);
                        }
                        this.status = Component.translatable("screen.sharedworld.datapacks_file_added", picked.getFileName().toString());
                        this.statusIsError = false;
                        this.reload(picked.getFileName().toString(), null);
                    } catch (PendingDatapacks.InvalidDatapackException exception) {
                        SharedWorldClient.LOGGER.info("SharedWorld rejected datapack {}: {}", selected, exception.getMessage());
                        this.setError(Component.translatable("screen.sharedworld.settings_datapacks_invalid"));
                    } catch (Exception exception) {
                        SharedWorldClient.LOGGER.warn("SharedWorld could not copy datapack {}", selected, exception);
                        this.setError(Component.translatable("screen.sharedworld.settings_datapacks_failed", String.valueOf(exception.getMessage())));
                    }
                });
    }

    private void setError(Component message) {
        this.status = message;
        this.statusIsError = true;
    }

    private void updateButtons() {
        if (this.activateButton == null) {
            return;
        }
        this.activateButton.active = this.editable && this.inactiveList.selectedPack() != null;
        this.deactivateButton.active = this.editable && this.activeList.selectedPack() != null;
        this.addFileButton.active = this.editable;
    }
}
