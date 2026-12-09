package link.sharedworld.screen;

import link.sharedworld.SharedWorldText;
import link.sharedworld.sync.PendingDatapacks;
import link.sharedworld.versioned.VersionedSelectionEntry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import java.util.List;

/** One column (Inactive or Active) of {@link DatapackSelectionScreen}. */
final class DatapackSelectionList extends link.sharedworld.versioned.VersionedSelectionList<DatapackSelectionList.Entry> {
    /** Owner screen callbacks; a double-click moves the pack to the other column. */
    interface Host {
        void onDatapackSelected(DatapackSelectionList list, PendingDatapacks.Entry entry);

        void onDatapackActivated(DatapackSelectionList list, PendingDatapacks.Entry entry);
    }

    private final Host owner;
    private int rowWidth = 200;
    // Own copy of the bounds: 1.20.1's list widget has no position/size getters.
    private int boundsX;
    private int boundsY;
    private int boundsWidth;
    private int boundsHeight;

    DatapackSelectionList(Minecraft minecraft, Host owner) {
        super(minecraft, 0, 0, 0, 24);
        this.owner = owner;
    }

    void setBounds(int x, int y, int width, int height) {
        this.rowWidth = Math.max(40, width - 14);
        this.boundsX = x;
        this.boundsY = y;
        this.boundsWidth = width;
        this.boundsHeight = height;
        this.sharedworldSetBounds(x, y, width, height);
    }

    void setEntries(List<PendingDatapacks.Entry> entries, String selectedName) {
        this.clearEntries();
        Entry selected = null;
        for (PendingDatapacks.Entry pack : entries) {
            Entry entry = new Entry(pack);
            this.addEntry(entry);
            if (pack.name().equals(selectedName)) {
                selected = entry;
            }
        }
        this.setSelected(selected);
        this.setScrollAmount(0);
    }

    int boundsX() {
        return this.boundsX;
    }

    int boundsY() {
        return this.boundsY;
    }

    int boundsWidth() {
        return this.boundsWidth;
    }

    int boundsHeight() {
        return this.boundsHeight;
    }

    PendingDatapacks.Entry selectedPack() {
        Entry selected = this.getSelected();
        return selected == null ? null : selected.pack;
    }

    void clearSelection() {
        this.setSelected(null);
    }

    @Override
    public int getRowWidth() {
        return this.rowWidth;
    }

    final class Entry extends VersionedSelectionEntry<Entry> {
        private final PendingDatapacks.Entry pack;

        Entry(PendingDatapacks.Entry pack) {
            this.pack = pack;
        }

        @Override
        public void renderContent(GuiGraphics guiGraphics, int mouseX, int mouseY, boolean hovered, float partialTick) {
            var font = DatapackSelectionList.this.minecraft.font;
            int x = this.getContentX() + 2;
            int y = this.getContentY();
            int textWidth = DatapackSelectionList.this.getRowWidth() - 6;
            guiGraphics.drawString(font, Component.literal(SharedWorldText.truncate(font, this.pack.name(), textWidth)), x, y + 1, 0xFFFFFFFF);
            guiGraphics.drawString(font, stateLabel(this.pack.state()), x, y + 12, stateColor(this.pack.state()));
        }

        @Override
        protected boolean sharedworldMouseClicked(double mouseX, double mouseY, boolean doubleClick) {
            DatapackSelectionList.this.setSelected(this);
            DatapackSelectionList.this.owner.onDatapackSelected(DatapackSelectionList.this, this.pack);
            if (doubleClick) {
                DatapackSelectionList.this.owner.onDatapackActivated(DatapackSelectionList.this, this.pack);
            }
            return true;
        }

        @Override
        public Component getNarration() {
            return Component.literal(this.pack.name());
        }
    }

    private static Component stateLabel(PendingDatapacks.EntryState state) {
        return Component.translatable(switch (state) {
            case IN_WORLD -> "screen.sharedworld.datapacks_state_in_world";
            case PENDING_ADD -> "screen.sharedworld.datapacks_state_pending_add";
            case PENDING_REMOVE -> "screen.sharedworld.datapacks_state_pending_remove";
            case AVAILABLE -> "screen.sharedworld.datapacks_state_available";
        });
    }

    private static int stateColor(PendingDatapacks.EntryState state) {
        return switch (state) {
            case PENDING_ADD -> 0xFF55FF55;
            case PENDING_REMOVE -> 0xFFFFAA55;
            default -> 0xFF808080;
        };
    }
}
