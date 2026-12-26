package dev.seedgenlod.client.ui;

import dev.seedgenlod.Config;
import dev.seedgenlod.ServerConfig;
import dev.seedgenlod.client.events.ClientLifecycleHandler;
import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.lod.LodDetailPreset;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.components.tabs.TabManager;
import net.minecraft.client.gui.components.tabs.TabNavigationBar;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.neoforged.neoforge.common.ModConfigSpec;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Tabbed client/server configuration screen separating General, Shadows & Quality,
 * Debug, and Server settings using Minecraft 1.21.1's {@link TabNavigationBar}.
 */
public final class SeedgenConfigScreen extends Screen {
    private static final int FOOTER_HEIGHT = 33;

    private final Screen parent;
    private final TabManager tabManager = new TabManager(this::addRenderableWidget, this::removeWidget);
    private final List<PendingEntry<?>> pendingEntries = new ArrayList<>();

    @Nullable
    private HeaderAndFooterLayout layout;
    @Nullable
    private TabNavigationBar tabNavigationBar;
    @Nullable
    private Button doneButton;
    private int selectedTabIndex = 0;

    public SeedgenConfigScreen(Screen parent) {
        super(Component.translatable("seedgenlod.configuration.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        pendingEntries.clear();
        this.layout = new HeaderAndFooterLayout(this, 24, FOOTER_HEIGHT);

        OptionsTab generalTab = buildGeneralTab();
        OptionsTab shadowsTab = buildShadowsQualityTab();
        OptionsTab debugTab = buildDebugTab();
        OptionsTab serverTab = buildServerTab();

        tabNavigationBar = TabNavigationBar.builder(tabManager, this.width)
                .addTabs(generalTab, shadowsTab, debugTab, serverTab)
                .build();
        this.addRenderableWidget(tabNavigationBar);

        LinearLayout footer = layout.addToFooter(LinearLayout.horizontal().spacing(8));
        footer.addChild(Button.builder(CommonComponents.GUI_CANCEL, btn -> onCancel())
                .width(120)
                .build());
        doneButton = footer.addChild(Button.builder(CommonComponents.GUI_DONE, btn -> onSaveAndClose())
                .width(120)
                .build());

        this.layout.visitWidgets(this::addRenderableWidget);
        int tabIdx = Mth.clamp(selectedTabIndex, 0, 3);
        tabNavigationBar.selectTab(tabIdx, false);
        updateDoneButtonState();
        repositionElements();
    }

    @Override
    protected void repositionElements() {
        if (tabNavigationBar != null) {
            tabNavigationBar.setWidth(this.width);
            tabNavigationBar.arrangeElements();
            int tabBottom = tabNavigationBar.getRectangle().bottom();
            ScreenRectangle area = new ScreenRectangle(0, tabBottom, this.width, Math.max(40, this.height - FOOTER_HEIGHT - tabBottom));
            tabManager.setTabArea(area);
            if (layout != null) {
                layout.setHeaderHeight(tabBottom);
            }
        }
        if (layout != null) {
            layout.arrangeElements();
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (tabNavigationBar != null && tabNavigationBar.keyPressed(keyCode)) {
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        super.render(guiGraphics, mouseX, mouseY, partialTick);
        if (tabNavigationBar != null) {
            if (tabManager.getCurrentTab() instanceof OptionsTab ot) {
                selectedTabIndex = ot.tabIndex;
            }
        }
    }

    @Override
    public void onClose() {
        onCancel();
    }

    private void onCancel() {
        Minecraft.getInstance().setScreen(parent);
    }

    private void onSaveAndClose() {
        for (PendingEntry<?> entry : pendingEntries) {
            if (!entry.isValid()) {
                updateDoneButtonState();
                return;
            }
        }
        Minecraft mc = Minecraft.getInstance();
        boolean allowServerEdit = canEditServerConfig(mc);
        boolean clientDirty = false;
        boolean serverDirty = false;
        boolean reloadIris = false;
        boolean rebakeVisuals = false;
        for (PendingEntry<?> entry : pendingEntries) {
            if (entry.isServer && !allowServerEdit) {
                continue;
            }
            if (entry.commit()) {
                if (entry.isServer) {
                    serverDirty = true;
                } else {
                    clientDirty = true;
                    if (entry.specValue == Config.SEEDGEN_ENABLED
                            || entry.specValue == Config.TERRAIN_SUN_SHADOWS
                            || entry.specValue == Config.NEAR_LOD_SHADOWS) {
                        reloadIris = true;
                    }
                    if (entry.specValue == Config.RENDER_SMALL_PLANTS) {
                        rebakeVisuals = true;
                    }
                }
            }
        }
        if (clientDirty && Config.SPEC.isLoaded()) {
            Config.SPEC.save();
        }
        if (serverDirty && allowServerEdit && ServerConfig.SPEC.isLoaded()) {
            ServerConfig.SPEC.save();
        }
        if (rebakeVisuals) {
            ClientLifecycleHandler.requestVisualRebake();
        }
        mc.setScreen(parent);
        if (reloadIris) {
            IrisCompat.reloadShadersIfActive();
        }
    }

    private void updateDoneButtonState() {
        if (doneButton == null) {
            return;
        }
        boolean allValid = true;
        for (PendingEntry<?> entry : pendingEntries) {
            if (!entry.isValid()) {
                allValid = false;
                break;
            }
        }
        doneButton.active = allValid;
    }

    private static boolean canEditServerConfig(Minecraft mc) {
        if (!ServerConfig.SPEC.isLoaded()) {
            return false;
        }
        if (mc.isLocalServer() || mc.getSingleplayerServer() != null) {
            return true;
        }
        return mc.player != null && mc.player.hasPermissions(2);
    }

    /**
     * Snaps a slider value to an exact decimal multiple of {@code step} from {@code min}
     * without IEEE-754 floating-point noise (e.g. {@code 0.35000000000000003}).
     */
    public static double snapDoubleToStep(double raw, double min, double max, double step) {
        double safeStep = Math.max(1e-9, step);
        long steps = Math.round((raw - min) / safeStep);
        BigDecimal bdSnapped = BigDecimal.valueOf(min)
                .add(BigDecimal.valueOf(safeStep).multiply(BigDecimal.valueOf(steps)));
        return Mth.clamp(bdSnapped.doubleValue(), min, max);
    }

    private OptionsTab buildGeneralTab() {
        OptionsTab tab = new OptionsTab(0, Component.translatable("seedgenlod.configuration.tab.general"));
        tab.addBoolean("seedgenlod.configuration.seedgenEnabled", Config.SEEDGEN_ENABLED, null, false);
        tab.addIntInput("seedgenlod.configuration.lodDistanceChunks", Config.LOD_DISTANCE_CHUNKS, 32, 32768, null, false);
        tab.addIntSlider("seedgenlod.configuration.generationThreads", Config.GENERATION_THREADS, 0, 64, null, false);
        tab.addBoolean("seedgenlod.configuration.pushVanillaFog", Config.PUSH_VANILLA_FOG, null, false);
        tab.addBoolean("seedgenlod.configuration.renderSmallPlants", Config.RENDER_SMALL_PLANTS, null, false);
        tab.addBoolean("seedgenlod.configuration.enableLodCaves", Config.ENABLE_LOD_CAVES, null, false);
        tab.addBoolean("seedgenlod.configuration.spyglassFocusRefinement", Config.SPYGLASS_FOCUS_REFINEMENT, null, false);
        tab.addIntSlider("seedgenlod.configuration.spyglassFocusRadiusChunks", Config.SPYGLASS_FOCUS_RADIUS_CHUNKS, 1, 6, null, false);
        tab.addBoolean("seedgenlod.configuration.shareGenerationWithServer", Config.SHARE_GENERATION_WITH_SERVER, null, false);
        return tab;
    }

    private OptionsTab buildShadowsQualityTab() {
        OptionsTab tab = new OptionsTab(1, Component.translatable("seedgenlod.configuration.tab.shadows_quality"));
        tab.addEnumStepper(
                "seedgenlod.configuration.lodDetailQuality",
                Config.LOD_DETAIL_QUALITY,
                LodDetailPreset.values(),
                preset -> Component.translatable(preset.translationKey()),
                Component.translatable("seedgenlod.configuration.tooltip.lodDetailQuality"),
                false
        );
        tab.addBoolean("seedgenlod.configuration.nearLodShadows", Config.NEAR_LOD_SHADOWS,
                Component.translatable("seedgenlod.configuration.tooltip.nearLodShadows"), false);
        tab.addBoolean("seedgenlod.configuration.terrainSunShadows", Config.TERRAIN_SUN_SHADOWS,
                Component.translatable("seedgenlod.configuration.tooltip.terrainSunShadows"), false);
        tab.addIntSlider("seedgenlod.configuration.vanillaBorderDitherBlocks", Config.VANILLA_BORDER_DITHER_BLOCKS, 0, 64, null, false);
        tab.addBoolean("seedgenlod.configuration.fastSurfaceMode", Config.FAST_SURFACE_MODE, null, false);
        tab.addBoolean("seedgenlod.configuration.useAutonomousEngine", Config.USE_AUTONOMOUS_ENGINE, null, false);
        tab.addBoolean("seedgenlod.configuration.viewConeCpuScheduling", Config.VIEW_CONE_CPU_SCHEDULING, null, false);
        tab.addIntSlider("seedgenlod.configuration.altitudeDegradeThreshold", Config.ALTITUDE_DEGRADE_THRESHOLD, 32, 1024, null, false);
        tab.addDoubleSlider("seedgenlod.configuration.altitudeBiasStrength", Config.ALTITUDE_BIAS_STRENGTH, 0.0, 1.5, 0.05, null, false);
        return tab;
    }

    private OptionsTab buildDebugTab() {
        OptionsTab tab = new OptionsTab(2, Component.translatable("seedgenlod.configuration.tab.debug"));
        tab.addBoolean("seedgenlod.configuration.debugHudOverlay", Config.DEBUG_HUD_OVERLAY, null, false);
        tab.addBoolean("seedgenlod.configuration.debugF3Overlay", Config.DEBUG_F3_OVERLAY, null, false);
        tab.addBoolean("seedgenlod.configuration.enableHiZCulling", Config.ENABLE_HIZ_CULLING,
                Component.translatable("seedgenlod.configuration.tooltip.enableHiZCulling"), false);
        tab.addBoolean("seedgenlod.configuration.useIndirectCount", Config.USE_INDIRECT_COUNT,
                Component.translatable("seedgenlod.configuration.tooltip.useIndirectCount"), false);
        return tab;
    }

    private OptionsTab buildServerTab() {
        OptionsTab tab = new OptionsTab(3, Component.translatable("seedgenlod.configuration.tab.server"));
        boolean editable = canEditServerConfig(Minecraft.getInstance());
        if (!editable) {
            tab.addNotice(Component.translatable("seedgenlod.configuration.server_unavailable"));
        } else {
            tab.addNotice(Component.literal("Experimental / Preview: server sync protocol not yet active."));
            tab.addBoolean("seedgenlod.configuration.serverLodEnabled", ServerConfig.SERVER_LOD_ENABLED, null, true);
            tab.addBoolean("seedgenlod.configuration.allowClientUploads", ServerConfig.ALLOW_CLIENT_UPLOADS, null, true);
            tab.addIntInput("seedgenlod.configuration.maxUploadKbPerSec", ServerConfig.MAX_UPLOAD_KB_PER_SEC, 32, 8192, null, true);
        }
        return tab;
    }

    private static final class PendingEntry<T> {
        private final ModConfigSpec.ConfigValue<T> specValue;
        private final boolean isServer;
        private T value;
        private boolean valid = true;

        private PendingEntry(ModConfigSpec.ConfigValue<T> specValue, T initialValue, boolean isServer) {
            this.specValue = specValue;
            this.value = initialValue;
            this.isServer = isServer;
        }

        void set(T next) {
            this.value = next;
        }

        void setValid(boolean valid) {
            this.valid = valid;
        }

        boolean isValid() {
            return valid;
        }

        boolean commit() {
            if (!valid) {
                return false;
            }
            ModConfigSpec spec = isServer ? ServerConfig.SPEC : Config.SPEC;
            if (!spec.isLoaded()) {
                return false;
            }
            if (!value.equals(specValue.get())) {
                specValue.set(value);
                return true;
            }
            return false;
        }
    }

    private final class OptionsTab implements Tab {
        private final int tabIndex;
        private final Component title;
        private final OptionListWidget list;

        private OptionsTab(int tabIndex, Component title) {
            this.tabIndex = tabIndex;
            this.title = title;
            this.list = new OptionListWidget(Minecraft.getInstance(), SeedgenConfigScreen.this.width, 100, 24);
        }

        void addBoolean(
                String langKey,
                ModConfigSpec.BooleanValue configVal,
                @Nullable Component tooltip,
                boolean isServer
        ) {
            boolean initial = (isServer ? ServerConfig.SPEC.isLoaded() : Config.SPEC.isLoaded())
                    ? configVal.get()
                    : Boolean.TRUE.equals(configVal.getDefault());
            PendingEntry<Boolean> pending = new PendingEntry<>(configVal, initial, isServer);
            pendingEntries.add(pending);

            CycleButton<Boolean> btn = CycleButton.onOffBuilder(initial)
                    .displayOnlyValue()
                    .create(0, 0, 110, 20, Component.translatable(langKey), (b, val) -> pending.set(val));
            if (tooltip != null) {
                btn.setTooltip(Tooltip.create(tooltip));
            }
            list.addOption(Component.translatable(langKey), btn);
        }

        <E extends Enum<E>> void addEnumStepper(
                String langKey,
                ModConfigSpec.EnumValue<E> configVal,
                E[] values,
                Function<E, Component> labeler,
                @Nullable Component tooltip,
                boolean isServer
        ) {
            E initial = (isServer ? ServerConfig.SPEC.isLoaded() : Config.SPEC.isLoaded())
                    ? configVal.get()
                    : configVal.getDefault();
            PendingEntry<E> pending = new PendingEntry<>(configVal, initial, isServer);
            pendingEntries.add(pending);

            CycleButton<E> btn = CycleButton.builder(labeler)
                    .withValues(values)
                    .withInitialValue(initial)
                    .displayOnlyValue()
                    .create(0, 0, 110, 20, Component.translatable(langKey), (b, val) -> pending.set(val));
            if (tooltip != null) {
                btn.setTooltip(Tooltip.create(tooltip));
            }
            list.addOption(Component.translatable(langKey), btn);
        }

        void addIntSlider(
                String langKey,
                ModConfigSpec.IntValue configVal,
                int min,
                int max,
                @Nullable Component tooltip,
                boolean isServer
        ) {
            int initial = (isServer ? ServerConfig.SPEC.isLoaded() : Config.SPEC.isLoaded())
                    ? configVal.get()
                    : configVal.getDefault();
            PendingEntry<Integer> pending = new PendingEntry<>(configVal, initial, isServer);
            pendingEntries.add(pending);

            IntSlider slider = new IntSlider(0, 0, 110, 20, min, max, initial, pending::set);
            if (tooltip != null) {
                slider.setTooltip(Tooltip.create(tooltip));
            }
            list.addOption(Component.translatable(langKey), slider);
        }

        void addDoubleSlider(
                String langKey,
                ModConfigSpec.DoubleValue configVal,
                double min,
                double max,
                double step,
                @Nullable Component tooltip,
                boolean isServer
        ) {
            double initial = (isServer ? ServerConfig.SPEC.isLoaded() : Config.SPEC.isLoaded())
                    ? configVal.get()
                    : configVal.getDefault();
            PendingEntry<Double> pending = new PendingEntry<>(configVal, initial, isServer);
            pendingEntries.add(pending);

            DoubleSlider slider = new DoubleSlider(0, 0, 110, 20, min, max, step, initial, pending::set);
            if (tooltip != null) {
                slider.setTooltip(Tooltip.create(tooltip));
            }
            list.addOption(Component.translatable(langKey), slider);
        }

        void addIntInput(
                String langKey,
                ModConfigSpec.IntValue configVal,
                int min,
                int max,
                @Nullable Component tooltip,
                boolean isServer
        ) {
            int initial = (isServer ? ServerConfig.SPEC.isLoaded() : Config.SPEC.isLoaded())
                    ? configVal.get()
                    : configVal.getDefault();
            PendingEntry<Integer> pending = new PendingEntry<>(configVal, initial, isServer);
            pendingEntries.add(pending);

            EditBox box = new EditBox(SeedgenConfigScreen.this.font, 0, 0, 110, 20, Component.translatable(langKey));
            box.setValue(Integer.toString(initial));
            box.setFilter(s -> s.isEmpty() || s.chars().allMatch(Character::isDigit));
            box.setResponder(text -> {
                try {
                    int parsed = Integer.parseInt(text);
                    if (parsed >= min && parsed <= max) {
                        box.setTextColor(0xFFE0E0E0);
                        pending.set(parsed);
                        pending.setValid(true);
                    } else {
                        box.setTextColor(0xFFFF5555);
                        pending.setValid(false);
                    }
                } catch (NumberFormatException ignored) {
                    box.setTextColor(0xFFFF5555);
                    pending.setValid(false);
                }
                updateDoneButtonState();
            });
            box.setTooltip(Tooltip.create(tooltip != null
                    ? tooltip
                    : Component.literal(min + " .. " + max)));
            list.addOption(Component.translatable(langKey), box);
        }

        void addNotice(Component message) {
            list.addNotice(message);
        }

        @Override
        public Component getTabTitle() {
            return title;
        }

        @Override
        public void visitChildren(Consumer<AbstractWidget> consumer) {
            consumer.accept(list);
        }

        @Override
        public void doLayout(ScreenRectangle rect) {
            list.updateSizeAndPosition(rect.width(), rect.height(), rect.top());
        }
    }

    private static final class IntSlider extends AbstractSliderButton {
        private final int min;
        private final int max;
        private final Consumer<Integer> onChange;

        private IntSlider(int x, int y, int width, int height, int min, int max, int initial, Consumer<Integer> onChange) {
            super(x, y, width, height, CommonComponents.EMPTY, Mth.clamp((double) (initial - min) / Math.max(1, max - min), 0.0, 1.0));
            this.min = min;
            this.max = max;
            this.onChange = onChange;
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal(Integer.toString(currentInt())));
        }

        @Override
        protected void applyValue() {
            onChange.accept(currentInt());
        }

        private int currentInt() {
            return Mth.clamp((int) Math.round(min + value * (max - min)), min, max);
        }
    }

    private static final class DoubleSlider extends AbstractSliderButton {
        private final double min;
        private final double max;
        private final double step;
        private final Consumer<Double> onChange;

        private DoubleSlider(
                int x, int y, int width, int height,
                double min, double max, double step, double initial, Consumer<Double> onChange
        ) {
            super(x, y, width, height, CommonComponents.EMPTY, Mth.clamp((initial - min) / Math.max(1e-6, max - min), 0.0, 1.0));
            this.min = min;
            this.max = max;
            this.step = step;
            this.onChange = onChange;
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal(String.format(Locale.ROOT, "%.2f", currentDouble())));
        }

        @Override
        protected void applyValue() {
            onChange.accept(currentDouble());
        }

        private double currentDouble() {
            return snapDoubleToStep(min + value * (max - min), min, max, step);
        }
    }

    private final class OptionListWidget extends ContainerObjectSelectionList<OptionRow> {
        private OptionListWidget(Minecraft mc, int width, int height, int y) {
            super(mc, width, height, y, 25);
        }

        void addOption(Component label, AbstractWidget control) {
            addEntry(new OptionRow(label, control, false));
        }

        void addNotice(Component notice) {
            addEntry(new OptionRow(notice, null, true));
        }

        @Override
        public int getRowWidth() {
            return Math.min(380, Math.max(260, SeedgenConfigScreen.this.width - 36));
        }
    }

    private final class OptionRow extends ContainerObjectSelectionList.Entry<OptionRow> {
        private final Component label;
        @Nullable
        private final AbstractWidget control;
        private final boolean centeredNotice;
        private final List<AbstractWidget> children;

        private OptionRow(Component label, @Nullable AbstractWidget control, boolean centeredNotice) {
            this.label = label;
            this.control = control;
            this.centeredNotice = centeredNotice;
            this.children = control != null ? List.of(control) : List.of();
        }

        @Override
        public void render(
                GuiGraphics guiGraphics,
                int index,
                int top,
                int left,
                int width,
                int height,
                int mouseX,
                int mouseY,
                boolean hovering,
                float partialTick
        ) {
            if (centeredNotice) {
                guiGraphics.drawCenteredString(SeedgenConfigScreen.this.font, label, left + width / 2, top + 6, 0xFFBBBBBB);
                return;
            }
            int controlSpace = control != null ? (control.getWidth() + 14) : 8;
            int maxLabelW = Math.max(60, width - controlSpace);
            String rawText = label.getString();
            String display = SeedgenConfigScreen.this.font.width(rawText) > maxLabelW
                    ? SeedgenConfigScreen.this.font.plainSubstrByWidth(rawText, maxLabelW - SeedgenConfigScreen.this.font.width("...")) + "..."
                    : rawText;
            int labelY = top + (height - SeedgenConfigScreen.this.font.lineHeight) / 2;
            guiGraphics.drawString(SeedgenConfigScreen.this.font, display, left + 4, labelY, 0xFFFFFFFF, true);
            if (control != null) {
                control.setPosition(left + width - control.getWidth() - 4, top + (height - control.getHeight()) / 2);
                control.render(guiGraphics, mouseX, mouseY, partialTick);
            }
        }

        @Override
        public List<? extends GuiEventListener> children() {
            return children;
        }

        @Override
        public List<? extends NarratableEntry> narratables() {
            return children;
        }
    }
}
