package link.sharedworld.screen;

import link.sharedworld.SharedWorldClient;
import link.sharedworld.api.SharedWorldModels.WorldSettingsDto;
import link.sharedworld.host.SharedWorldGameRule;
import link.sharedworld.sync.ManagedWorldStore;
import link.sharedworld.sync.PendingDatapacks;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.network.chat.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The Settings tab's form: difficulty, default game mode, and the managed
 * gamerule toggles. Owns the form state (which survives screen re-inits on
 * resize), the prefill order (saved backend settings, then the local working
 * copy's level.dat, then vanilla defaults), dirty tracking against the loaded
 * baseline, and the tab's buttons. The screen keeps save orchestration,
 * status, and footer wiring.
 */
final class EditWorldSettingsForm {
    private final ManagedWorldStore worldStore;
    private final String worldId;
    private final BooleanSupplier editableByPlayer;
    private final Runnable onChanged;

    private String difficulty = "normal";
    private String gameMode = "survival";
    /**
     * C3: retained-backup cap cycle; null = age policy only. Descending so each
     * click asks for less Drive space; 1 (0.4.5) keeps only the current
     * snapshot; no restorable backups at all.
     */
    private static final Integer[] MAX_BACKUPS_STEPS = { null, 100, 50, 25, 10, 5, 3, 1 };
    private Integer maxBackups;
    private final EnumMap<SharedWorldGameRule, Boolean> rules = new EnumMap<>(SharedWorldGameRule.class);
    private WorldSettingsDto loadedSettings;
    private boolean prefillFailed;

    private Button difficultyButton;
    private Button gameModeButton;
    private Button maxBackupsButton;
    private final EnumMap<SharedWorldGameRule, Button> ruleButtons = new EnumMap<>(SharedWorldGameRule.class);

    /**
     * Datapacks are not a backend setting: a picked .zip is parked locally and
     * installed into the world the next time this player hosts it (see
     * PendingDatapacks), so these buttons act immediately instead of waiting
     * for the Save button.
     */
    private final PendingDatapacks pendingDatapacks;
    private Button addDatapackButton;
    private Button clearDatapacksButton;
    private Component datapackStatus;
    private boolean datapackStatusIsError;
    /** Cached: the screen refreshes its buttons every frame. -1 = re-read. */
    private int pendingDatapackCount = -1;

    EditWorldSettingsForm(ManagedWorldStore worldStore, String worldId, BooleanSupplier editableByPlayer, Runnable onChanged) {
        this.worldStore = worldStore;
        this.worldId = worldId;
        this.editableByPlayer = editableByPlayer;
        this.onChanged = onChanged;
        this.pendingDatapacks = new PendingDatapacks(worldStore);
        this.rules.put(SharedWorldGameRule.KEEP_INVENTORY, false);
        this.rules.put(SharedWorldGameRule.MOB_GRIEFING, true);
        this.rules.put(SharedWorldGameRule.DAYLIGHT_CYCLE, true);
        this.rules.put(SharedWorldGameRule.WEATHER_CYCLE, true);
        this.rules.put(SharedWorldGameRule.PVP, true);
    }

    /** Rebuilds the tab's buttons; called from the screen's init (also on resize). */
    void createWidgets() {
        this.difficultyButton = Button.builder(Component.empty(), ignored -> this.cycleDifficulty()).width(170).build();
        this.gameModeButton = Button.builder(Component.empty(), ignored -> this.cycleGameMode()).width(170).build();
        this.maxBackupsButton = Button.builder(Component.empty(), ignored -> this.cycleMaxBackups()).width(170).build();
        this.addDatapackButton = Button.builder(Component.empty(), ignored -> this.pickDatapack())
                .tooltip(Tooltip.create(Component.translatable("screen.sharedworld.settings_datapacks_tooltip")))
                .width(170)
                .build();
        this.clearDatapacksButton = Button.builder(Component.translatable("screen.sharedworld.settings_datapacks_clear"), ignored -> this.clearDatapacks())
                .width(170)
                .build();
        this.ruleButtons.clear();
        for (SharedWorldGameRule rule : SharedWorldGameRule.values()) {
            this.ruleButtons.put(rule, Button.builder(Component.empty(), ignored -> this.toggleRule(rule)).width(170).build());
        }
    }

    void visitWidgets(Consumer<AbstractWidget> consumer) {
        consumer.accept(this.difficultyButton);
        consumer.accept(this.gameModeButton);
        consumer.accept(this.maxBackupsButton);
        consumer.accept(this.addDatapackButton);
        consumer.accept(this.clearDatapacksButton);
        for (Button button : this.ruleButtons.values()) {
            consumer.accept(button);
        }
    }

    void layout(ScreenRectangle area) {
        int columnWidth = Math.min(170, area.width() / 2 - 24);
        int leftColumn = area.left() + (area.width() / 2 - columnWidth) / 2;
        int rightColumn = area.left() + area.width() / 2 + (area.width() / 2 - columnWidth) / 2;
        int top = area.top() + 34;

        this.difficultyButton.setWidth(columnWidth);
        this.difficultyButton.setPosition(leftColumn, top);
        this.gameModeButton.setWidth(columnWidth);
        this.gameModeButton.setPosition(leftColumn, top + 24);
        this.maxBackupsButton.setWidth(columnWidth);
        this.maxBackupsButton.setPosition(leftColumn, top + 48);
        this.addDatapackButton.setWidth(columnWidth);
        this.addDatapackButton.setPosition(leftColumn, top + 72);
        this.clearDatapacksButton.setWidth(columnWidth);
        this.clearDatapacksButton.setPosition(leftColumn, top + 96);

        int y = top;
        for (Button button : this.ruleButtons.values()) {
            button.setWidth(columnWidth);
            button.setPosition(rightColumn, y);
            y += 24;
        }
    }

    /**
     * Prefill order: saved backend settings, then the local working copy's
     * level.dat (difficulty/game mode only; their NBT shape is stable across
     * versions, unlike gamerule keys), then vanilla defaults.
     */
    void populate(WorldSettingsDto saved) {
        if (saved == null || saved.difficulty() == null || saved.defaultGameMode() == null) {
            this.prefillFromLevelDat();
        }
        if (saved != null) {
            if (saved.difficulty() != null) {
                this.difficulty = saved.difficulty();
            }
            if (saved.defaultGameMode() != null) {
                this.gameMode = saved.defaultGameMode();
            }
            this.maxBackups = saved.maxBackups();
            if (saved.gamerules() != null) {
                for (var entry : saved.gamerules().entrySet()) {
                    SharedWorldGameRule rule = SharedWorldGameRule.byId(entry.getKey());
                    if (rule != null && entry.getValue() != null) {
                        this.rules.put(rule, entry.getValue());
                    }
                }
            }
        }
        this.loadedSettings = this.currentDto();
    }

    private void prefillFromLevelDat() {
        boolean levelDatExists = false;
        try {
            Path levelDat = this.worldStore.workingCopy(this.worldId).resolve("level.dat");
            if (!Files.isRegularFile(levelDat)) {
                return;
            }
            levelDatExists = true;
            var data = link.sharedworld.versioned.NbtCompat.getCompoundOrEmpty(
                    link.sharedworld.versioned.NbtCompat.readCompressed(levelDat), "Data");
            byte difficultyByte = link.sharedworld.versioned.NbtCompat.getByteOr(data, "Difficulty", (byte) 2);
            this.difficulty = switch (difficultyByte) {
                case 0 -> "peaceful";
                case 1 -> "easy";
                case 3 -> "hard";
                default -> "normal";
            };
            int gameType = link.sharedworld.versioned.NbtCompat.getIntOr(data, "GameType", 0);
            this.gameMode = switch (gameType) {
                case 1 -> "creative";
                case 2 -> "adventure";
                default -> "survival";
            };
        } catch (Exception exception) {
            if (levelDatExists) {
                // An existing level.dat that cannot be read is NOT "defaults":
                // flag it so the settings tab warns and refuses to save what
                // would silently replace the world's real values.
                this.prefillFailed = true;
                SharedWorldClient.LOGGER.warn("SharedWorld could not read level.dat for {}", this.worldId, exception);
            }
            // Otherwise: no local copy yet (never synced here), defaults stand.
        }
    }

    WorldSettingsDto currentDto() {
        Map<String, Boolean> gamerules = new LinkedHashMap<>();
        for (var entry : this.rules.entrySet()) {
            gamerules.put(entry.getKey().id(), entry.getValue());
        }
        return new WorldSettingsDto(this.difficulty, this.gameMode, gamerules, this.maxBackups);
    }

    private void cycleMaxBackups() {
        if (!this.editableByPlayer.getAsBoolean()) {
            return;
        }
        int index = 0;
        for (int i = 0; i < MAX_BACKUPS_STEPS.length; i += 1) {
            if (java.util.Objects.equals(MAX_BACKUPS_STEPS[i], this.maxBackups)) {
                index = i;
                break;
            }
        }
        this.maxBackups = MAX_BACKUPS_STEPS[(index + 1) % MAX_BACKUPS_STEPS.length];
        this.onChanged.run();
    }

    /**
     * How many stored backups the pending (unsaved) cap would delete on save:
     * positive only when the player lowered the cap this session below the
     * number of snapshots the world has. Automatic (null) never counts; its
     * schedule is not a hard cap.
     */
    int backupsDeletedBySave(int storedSnapshots) {
        if (this.maxBackups == null || this.loadedSettings == null) {
            return 0;
        }
        Integer saved = this.loadedSettings.maxBackups();
        boolean lowered = saved == null || this.maxBackups < saved;
        return lowered ? Math.max(0, storedSnapshots - this.maxBackups) : 0;
    }

    boolean dirty() {
        return this.loadedSettings != null && !this.currentDto().equals(this.loadedSettings);
    }

    boolean prefillFailed() {
        return this.prefillFailed;
    }

    /** The given dto was accepted by the backend; it is the new clean baseline. */
    void markSaved(WorldSettingsDto dto) {
        this.loadedSettings = dto;
    }

    private int pendingDatapackCount() {
        if (this.pendingDatapackCount < 0) {
            this.pendingDatapackCount = this.pendingDatapacks.list(this.worldId).size();
        }
        return this.pendingDatapackCount;
    }

    /** Offset below the left column's top where text under its buttons may start. */
    int leftColumnBottomOffset() {
        return 34 + (this.pendingDatapackCount() > 0 ? 120 : 96);
    }

    /** The result of the last datapack action, or null. */
    Component datapackStatus() {
        return this.datapackStatus;
    }

    boolean datapackStatusIsError() {
        return this.datapackStatusIsError;
    }

    private void pickDatapack() {
        if (!this.editableByPlayer.getAsBoolean()) {
            return;
        }
        link.sharedworld.versioned.FileDialogCompat.openZipFile(
                Component.translatable("screen.sharedworld.settings_datapacks_picker_title").getString(),
                selected -> {
                    if (selected == null) {
                        return;
                    }
                    try {
                        String added = this.pendingDatapacks.add(this.worldId, Path.of(selected));
                        this.datapackStatus = Component.translatable("screen.sharedworld.settings_datapacks_added", added);
                        this.datapackStatusIsError = false;
                    } catch (PendingDatapacks.InvalidDatapackException exception) {
                        SharedWorldClient.LOGGER.info("SharedWorld rejected datapack {}: {}", selected, exception.getMessage());
                        this.datapackStatus = Component.translatable("screen.sharedworld.settings_datapacks_invalid");
                        this.datapackStatusIsError = true;
                    } catch (Exception exception) {
                        SharedWorldClient.LOGGER.warn("SharedWorld could not add datapack {}", selected, exception);
                        this.datapackStatus = Component.translatable("screen.sharedworld.settings_datapacks_failed",
                                String.valueOf(exception.getMessage()));
                        this.datapackStatusIsError = true;
                    }
                    this.pendingDatapackCount = -1;
                    this.onChanged.run();
                });
    }

    private void clearDatapacks() {
        if (!this.editableByPlayer.getAsBoolean()) {
            return;
        }
        this.pendingDatapacks.clear(this.worldId);
        this.datapackStatus = Component.translatable("screen.sharedworld.settings_datapacks_cleared");
        this.datapackStatusIsError = false;
        this.pendingDatapackCount = -1;
        this.onChanged.run();
    }

    private void cycleDifficulty() {
        if (!this.editableByPlayer.getAsBoolean()) {
            return;
        }
        List<String> order = List.of("peaceful", "easy", "normal", "hard");
        int index = order.indexOf(this.difficulty);
        this.difficulty = order.get((index + 1) % order.size());
        this.onChanged.run();
    }

    private void cycleGameMode() {
        if (!this.editableByPlayer.getAsBoolean()) {
            return;
        }
        List<String> order = List.of("survival", "creative", "adventure");
        int index = order.indexOf(this.gameMode);
        this.gameMode = order.get((index + 1) % order.size());
        this.onChanged.run();
    }

    private void toggleRule(SharedWorldGameRule rule) {
        if (!this.editableByPlayer.getAsBoolean()) {
            return;
        }
        this.rules.put(rule, !Boolean.TRUE.equals(this.rules.get(rule)));
        this.onChanged.run();
    }

    void updateWidgets(boolean editable) {
        this.difficultyButton.setMessage(Component.translatable(
                "screen.sharedworld.settings_difficulty",
                Component.translatable(difficultyValueKey(this.difficulty))));
        this.difficultyButton.active = editable;
        this.gameModeButton.setMessage(Component.translatable(
                "screen.sharedworld.settings_game_mode",
                Component.translatable(gameModeValueKey(this.gameMode))));
        this.gameModeButton.active = editable;
        this.maxBackupsButton.setMessage(Component.translatable(
                "screen.sharedworld.settings_max_backups",
                this.maxBackups == null
                        ? Component.translatable("screen.sharedworld.settings_max_backups_auto")
                        : this.maxBackups == 1
                                ? Component.translatable("screen.sharedworld.settings_max_backups_none")
                                : Component.literal(String.valueOf(this.maxBackups))));
        this.maxBackupsButton.active = editable;
        int pendingDatapacks = this.pendingDatapackCount();
        this.addDatapackButton.setMessage(pendingDatapacks > 0
                ? Component.translatable("screen.sharedworld.settings_datapacks_add_pending", pendingDatapacks)
                : Component.translatable("screen.sharedworld.settings_datapacks_add"));
        this.addDatapackButton.active = editable;
        this.clearDatapacksButton.visible = pendingDatapacks > 0;
        this.clearDatapacksButton.active = editable;
        for (var entry : this.ruleButtons.entrySet()) {
            boolean value = Boolean.TRUE.equals(this.rules.get(entry.getKey()));
            entry.getValue().setMessage(Component.translatable(
                    gameRuleLabelKey(entry.getKey()),
                    Component.translatable(value ? "screen.sharedworld.settings_value_on" : "screen.sharedworld.settings_value_off")));
            entry.getValue().active = editable;
        }
    }

    // Full-literal keys (never built from fragments): the localization parity
    // test resolves every referenced key against the lang files.
    private static String difficultyValueKey(String difficulty) {
        return switch (difficulty) {
            case "peaceful" -> "screen.sharedworld.settings_value_peaceful";
            case "easy" -> "screen.sharedworld.settings_value_easy";
            case "hard" -> "screen.sharedworld.settings_value_hard";
            default -> "screen.sharedworld.settings_value_normal";
        };
    }

    private static String gameModeValueKey(String gameMode) {
        return switch (gameMode) {
            case "creative" -> "screen.sharedworld.settings_value_creative";
            case "adventure" -> "screen.sharedworld.settings_value_adventure";
            default -> "screen.sharedworld.settings_value_survival";
        };
    }

    private static String gameRuleLabelKey(SharedWorldGameRule rule) {
        return switch (rule) {
            case KEEP_INVENTORY -> "screen.sharedworld.settings_rule_keepInventory";
            case MOB_GRIEFING -> "screen.sharedworld.settings_rule_mobGriefing";
            case DAYLIGHT_CYCLE -> "screen.sharedworld.settings_rule_daylightCycle";
            case WEATHER_CYCLE -> "screen.sharedworld.settings_rule_weatherCycle";
            case PVP -> "screen.sharedworld.settings_rule_pvp";
        };
    }
}
