package dev.thermite.client.gui;

import dev.thermite.client.bgfx.BgfxContext;
import dev.thermite.client.bgfx.pack.PackPipelineMap;
import dev.thermite.client.config.ThermiteConfig;
import net.minecraft.client.Options;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Thermite's video settings, replacing vanilla's Video Settings screen.
 *
 * <h2>Layout</h2>
 *
 * <p>Tabs down the left, one content column to their right, both inside a panel
 * sized to its contents. Deliberately compact: a settings screen that covers most
 * of the viewport makes it hard to judge the picture the settings are for, and the
 * player is usually flipping options while looking at the world.
 *
 * <h2>The tabs</h2>
 *
 * <ul>
 *   <li><b>General</b> — frame pacing: our VSync (applied live) and frame latency
 *       (restart), vanilla's {@code framerateLimit}, and the FPS counter.</li>
 *   <li><b>Range</b> — how much world exists: vanilla's render and simulation
 *       distance, then the pack's shadow switch and shadow distance.</li>
 *   <li><b>Shaders</b> — the one experimental switch, alone, so its warning is
 *       permanent text rather than a tooltip.</li>
 * </ul>
 *
 * <h2>Vanilla's framerate limit is not inert</h2>
 *
 * <p>{@code Options.framerateLimit} drives {@code RenderSystem.limitDisplayFPS},
 * which is a real {@code glfwWaitEventsTimeout} sleep. Two properties of that
 * limiter explain why a value of 120 produces roughly 112 rather than 120:
 *
 * <ul>
 *   <li>{@code limitDisplayFPS} re-anchors {@code lastDrawTime} to the current time
 *       <em>after</em> the wait, instead of advancing a fixed schedule by
 *       {@code 1/limit}. The overshoot of the sleep is therefore charged to every
 *       frame rather than recovered on the next one, so a systematic ~0.6 ms of
 *       wake-up latency costs ~6% of the target frame rate.</li>
 *   <li>On Cocoa, {@code glfwWaitEventsTimeout} is
 *       {@code nextEventMatchingMask:untilDate:} in {@code NSDefaultRunLoopMode},
 *       which has coarse wake-up granularity — a sub-millisecond request does not
 *       reliably return in under a millisecond.</li>
 * </ul>
 *
 * <p>So a frame rate that sits just under a round number is not a renderer limit;
 * it is this sleep. The maximum value, 260, is labelled <em>Unlimited</em>: the
 * client checks {@code if (limit < 260)} before sleeping, so 260 skips the call
 * entirely and is the only setting that lets the renderer run free.
 *
 * <p>That is also the reason the cap is exposed unchanged rather than replaced:
 * the renderer has no frame pacer of its own, and removing the vanilla option
 * without a replacement would silently uncap every user.
 *
 * <p>Vanilla options are exposed through {@link OptionInstance#createButton} rather
 * than reimplemented: they serialise through vanilla's codec and carry vanilla's own
 * side effects (a render-distance change marks chunks dirty).
 *
 * <h2>Look</h2>
 *
 * <p>A furnace: warm charcoal panels, an ember-orange to deep-red header band, a
 * molten rule under it, and the one warning line in hot yellow. Gradients rather
 * than flat fills do most of the work — a solid orange rectangle reads as "a theme
 * colour", a hot-to-cool band reads as heat.
 */
public final class ThermiteVideoScreen extends Screen {

    // ---------------------------------------------------------------- palette
    //
    // Packed ARGB. Every colour is warm: the base is charcoal with a brown cast, not
    // neutral grey, so the cold tones of the world read as separate from the menu.

    /** Page background: near-black, warm-biased. */
    private static final int BG = 0xF0110A06;
    /** Panel: dark charcoal with a smouldering brown cast. */
    private static final int PANEL = 0xFF1A120C;
    /** Panel border: the coal edge. */
    private static final int PANEL_BORDER = 0xFF3A2415;
    /** Secondary text: muted warm tan. */
    private static final int TEXT_DIM = 0xFFB08C6E;
    /** Ember orange: the hottest accent, used sparingly. */
    private static final int EMBER = 0xFFFF7A18;
    /** Molten highlight: the pale yellow at the centre of the heat. */
    private static final int MOLTEN = 0xFFFFC65C;
    /** Deep red: the cool end of the heat gradient. */
    private static final int DEEP = 0xFFB22A0A;
    /** Rule: cooled metal. */
    private static final int RULE = 0xFF4A2E18;
    /** Selected tab backing. */
    private static final int TAB_ACTIVE = 0xFF2E1A0E;
    /** Unselected tab backing, darker than the panel so it reads as recessed. */
    private static final int TAB_IDLE = 0xFF14100B;

    private static final int PANEL_WIDTH = 372;
    private static final int TAB_WIDTH = 72;
    private static final int TAB_GAP = 12;
    private static final int ROW_HEIGHT = 18;
    private static final int ROW_GAP = 4;

    /** Header region: title, subtitle, molten rule. */
    private static final int HEADER_HEIGHT = 46;

    /**
     * Height reserved under the Shaders row for its warning line.
     *
     * <p>Reserved unconditionally: sizing it only when shaders are on would change
     * the panel height on toggle, moving every row below it under the cursor.
     */
    private static final int WARN_HEIGHT = 10;

    /** Footer region: the Done button. */
    private static final int FOOTER_HEIGHT = 26;

    /**
     * Rows the panel is sized for: the longest tab decides, so switching tabs does
     * not resize the panel and move the tabs out from under the cursor.
     */
    private static final int MAX_ROWS = 4;

    /** The tabs, in display order. */
    private enum Tab {
        GENERAL("thermite.video.tab.general"),
        RANGE("thermite.video.tab.range"),
        SHADERS("thermite.video.tab.shaders");

        final String key;

        Tab(String key) {
            this.key = key;
        }
    }

    private final Screen parent;

    /**
     * Which tab is showing.
     *
     * <p>A field rather than a constructor argument because {@link #init()} runs
     * again on every resize, and the selection has to survive that.
     */
    private Tab tab = Tab.GENERAL;

    /**
     * Set when the widget set must be rebuilt before the next draw.
     *
     * <p>Deferred rather than calling {@code rebuildWidgets()} straight from the
     * tab's press handler, which would mutate {@code children} while vanilla is
     * still inside {@code ContainerEventHandler.mouseClicked}. That method tolerates
     * the mutation itself, but then calls {@code setFocused(theDestroyedTab)} and
     * {@code setDragging(true)} on the object it just resolved; a later drag would
     * drive a detached widget, and {@code AbstractSliderButton.onDrag} writes its
     * value with no check that it is still attached.
     */
    private boolean rebuildPending;

    // Layout anchors; recomputed in init().
    private int panelX;
    private int panelTop;
    private int panelHeight;
    private int contentX;
    private int contentWidth;

    /** Where the shaders warning line is drawn; only meaningful on the Shaders tab. */
    private int warnX;
    private int warnY;

    public ThermiteVideoScreen(Screen parent) {
        super(Component.translatable("thermite.video.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        panelHeight = HEADER_HEIGHT + MAX_ROWS * (ROW_HEIGHT + ROW_GAP)
                + WARN_HEIGHT + FOOTER_HEIGHT;
        panelX = (width - PANEL_WIDTH) / 2;
        panelTop = Math.max(12, (height - panelHeight) / 2);

        int tabX = panelX + 12;
        contentX = tabX + TAB_WIDTH + TAB_GAP;
        contentWidth = panelX + PANEL_WIDTH - 12 - contentX;

        int top = panelTop + HEADER_HEIGHT;

        int ty = top;
        for (Tab t : Tab.values()) {
            Tab target = t;
            addRenderableWidget(Button.builder(
                            Component.translatable(t.key),
                            b -> selectTab(target))
                    .bounds(tabX, ty, TAB_WIDTH, ROW_HEIGHT)
                    .build());
            ty += ROW_HEIGHT + ROW_GAP;
        }

        switch (tab) {
            case GENERAL -> buildGeneral(top);
            case RANGE -> buildRange(top);
            case SHADERS -> buildShaders(top);
        }

        addRenderableWidget(Button.builder(
                        Component.translatable("gui.done"),
                        b -> onClose())
                .bounds(panelX + (PANEL_WIDTH - 96) / 2,
                        panelTop + panelHeight - FOOTER_HEIGHT + 2, 96, ROW_HEIGHT)
                .build());
    }

    /** Switches tab, deferring the widget rebuild to the next frame. */
    private void selectTab(Tab next) {
        if (tab == next) return;
        tab = next;
        rebuildPending = true;
    }

    // ---------------------------------------------------------------- tabs

    private int buildGeneral(int y) {
        addRenderableWidget(Button.builder(
                        label("thermite.video.vsync", onOff(ThermiteConfig.vsync())),
                        b -> {
                            ThermiteConfig.setVsync(!ThermiteConfig.vsync());
                            BgfxContext.applyVideoSettings();
                            // Re-read rather than trusting the requested value: the
                            // config clamps, so the button must show what was stored.
                            b.setMessage(label("thermite.video.vsync",
                                    onOff(ThermiteConfig.vsync())));
                        })
                .bounds(contentX, y, contentWidth, ROW_HEIGHT)
                .tooltip(Tooltip.create(Component.translatable("thermite.video.vsync.tip")))
                .build());
        y += ROW_HEIGHT + ROW_GAP;

        addRenderableWidget(new LatencySlider(contentX, y, contentWidth, ROW_HEIGHT));
        y += ROW_HEIGHT + ROW_GAP;

        // Vanilla's own cap. It is a real sleep in RenderSystem.limitDisplayFPS
        // driven from options.txt, so it is reused rather than reimplemented.
        addVanilla(options() == null ? null : options().framerateLimit(), y,
                "thermite.video.framerate.tip");
        y += ROW_HEIGHT + ROW_GAP;

        addRenderableWidget(Button.builder(
                        label("thermite.video.fps", onOff(ThermiteConfig.showFps())),
                        b -> {
                            ThermiteConfig.setShowFps(!ThermiteConfig.showFps());
                            b.setMessage(label("thermite.video.fps",
                                    onOff(ThermiteConfig.showFps())));
                        })
                .bounds(contentX, y, contentWidth, ROW_HEIGHT)
                .tooltip(Tooltip.create(Component.translatable("thermite.video.fps.tip")))
                .build());
        return y + ROW_HEIGHT + ROW_GAP;
    }

    private int buildRange(int y) {
        Options o = options();
        if (o != null) {
            addVanilla(o.renderDistance(), y, "thermite.video.renderDistance.tip");
            y += ROW_HEIGHT + ROW_GAP;
            addVanilla(o.simulationDistance(), y, "thermite.video.simulationDistance.tip");
            y += ROW_HEIGHT + ROW_GAP;
        }

        addRenderableWidget(Button.builder(
                        label("thermite.video.shadows", onOff(ThermiteConfig.shadows())),
                        b -> {
                            ThermiteConfig.setShadows(!ThermiteConfig.shadows());
                            b.setMessage(label("thermite.video.shadows",
                                    onOff(ThermiteConfig.shadows())));
                        })
                .bounds(contentX, y, contentWidth, ROW_HEIGHT)
                .tooltip(Tooltip.create(Component.translatable("thermite.video.shadows.tip")))
                .build());
        y += ROW_HEIGHT + ROW_GAP;

        addRenderableWidget(new ShadowDistanceSlider(contentX, y, contentWidth, ROW_HEIGHT));
        return y + ROW_HEIGHT + ROW_GAP;
    }

    private int buildShaders(int y) {
        addRenderableWidget(Button.builder(
                        shadersLabel(),
                        b -> {
                            ThermiteConfig.setShaders(!ThermiteConfig.shaders());
                            b.setMessage(shadersLabel());
                        })
                .bounds(contentX, y, contentWidth, ROW_HEIGHT)
                .tooltip(Tooltip.create(Component.translatable("thermite.video.shaders.tip")))
                .build());
        y += ROW_HEIGHT + 1;
        warnX = contentX;
        warnY = y;
        return y + WARN_HEIGHT + ROW_GAP;
    }

    /**
     * Adds a vanilla option as its own button at the given row.
     *
     * <p>Null-tolerant in both directions: no client means no {@code Options}, and a
     * null option means the caller had nothing to add. Skipping rather than throwing
     * keeps a missing option from taking the whole screen down.
     */
    private void addVanilla(OptionInstance<?> option, int y, String tooltipKey) {
        Options o = options();
        if (o == null || option == null) return;
        AbstractWidget widget = option.createButton(o, contentX, y, contentWidth);
        if (widget == null) return;
        widget.setTooltip(Tooltip.create(Component.translatable(tooltipKey)));
        addRenderableWidget(widget);
    }

    private Options options() {
        return minecraft == null ? null : minecraft.options;
    }

    // ---------------------------------------------------------------- helpers

    private static String onOff(boolean value) {
        return value ? "On" : "Off";
    }

    /**
     * The shaders row's text: the effective value, plus "(restart)" when it has not
     * taken effect yet.
     *
     * <p>Two different questions: {@link ThermiteConfig#shaders()} is what the
     * renderer <em>will</em> use (launch flags included), while
     * {@code PackPipelineMap.packEnabledAtStartup()} is what was in force when the
     * substitution was actually decided. When they differ the change is pending, and
     * saying so is the difference between a switch that works next launch and one
     * that looks broken now.
     */
    private static Component shadersLabel() {
        Boolean atStartup = PackPipelineMap.packEnabledAtStartup();
        boolean now = ThermiteConfig.shaders();
        Component base = label("thermite.video.shaders", onOff(now));
        if (atStartup == null || atStartup == now) return base;
        return base.copy().append(Component.translatable("thermite.video.restart"));
    }

    /** A row label with its value appended, translated rather than concatenated raw. */
    private static Component label(String key, String value) {
        return Component.translatable(key).append(Component.literal(": " + value));
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        // Rebuild here rather than in the tab's press handler; see rebuildPending.
        if (rebuildPending) {
            rebuildPending = false;
            // The rebuild drops every widget, including vanilla sliders dragged less
            // than 600 ms ago that are therefore still waiting on their own delayed
            // apply. Commit them first or the change is silently lost.
            commitPendingSliderValues();
            rebuildWidgets();
        }

        // An opaque page rather than vanilla's blurred panorama: the panel carries
        // its own look, and the blur is a full-screen pass not worth paying for a
        // static menu.
        g.fill(0, 0, width, height, BG);

        int right = panelX + PANEL_WIDTH;

        // Panel body, with a vertical gradient so the top edge catches more light
        // than the bottom — the panel reads as a lit surface rather than a flat box.
        g.fillGradient(panelX, panelTop, right, panelTop + panelHeight, PANEL, 0xFF120C08);

        // Header band: molten at the top, cooling downward. This is the one large
        // warm element, and the reason the screen reads as a furnace rather than a
        // dark theme with an orange accent.
        g.fillGradient(panelX, panelTop, right, panelTop + 30, EMBER, DEEP);
        // Molten rule under the band: bright at the centre, falling off to the edges
        // so it reads as a seam of heat rather than a straight line.
        g.fillGradient(panelX, panelTop + 30, right, panelTop + 32, MOLTEN, 0xFF7A1C06);

        // Border. Warm rather than neutral so it belongs to the palette.
        g.fill(panelX, panelTop, right, panelTop + 1, PANEL_BORDER);
        g.fill(panelX, panelTop + panelHeight - 1, right, panelTop + panelHeight, PANEL_BORDER);
        g.fill(panelX, panelTop, panelX + 1, panelTop + panelHeight, PANEL_BORDER);
        g.fill(right - 1, panelTop, right, panelTop + panelHeight, PANEL_BORDER);

        // Title on the hot band: near-black text, because white on orange is mush.
        g.drawString(font, title, panelX + 12, panelTop + 7, 0xFF1A0A03, false);
        g.drawString(font, Component.translatable("thermite.video.subtitle"),
                panelX + 12, panelTop + 19, 0xFF5A1E05, false);

        // Live renderer, vsync state, and frame rate. On the panel rather than the
        // band, so it stays legible over the cooler background.
        String status = BgfxContext.rendererName()
                + "  ·  vsync " + (BgfxContext.vsyncActive() ? "on" : "off")
                + (BgfxContext.hasFps() ? String.format("  ·  %.0f fps", BgfxContext.fps()) : "");
        g.drawString(font, status, panelX + 12, panelTop + 35, TEXT_DIM, false);

        drawTabBacking(g);

        // The experimental-shaders warning. Hot yellow: it is the one line that says
        // the thing it describes may not work.
        if (tab == Tab.SHADERS && ThermiteConfig.shaders()) {
            g.drawString(font, Component.translatable("thermite.video.shaders.warn"),
                    warnX, warnY, MOLTEN, false);
        }

        // Divider between the tab column and the content: a cooled seam, with a
        // short hot segment at the top where it meets the header band.
        int ruleX = contentX - TAB_GAP / 2;
        int ruleTop = panelTop + HEADER_HEIGHT - 4;
        int ruleBottom = panelTop + panelHeight - FOOTER_HEIGHT + 2;
        g.fill(ruleX, ruleTop, ruleX + 1, ruleBottom, RULE);
        g.fillGradient(ruleX, ruleTop, ruleX + 1, ruleTop + 10, MOLTEN, RULE);

        super.render(g, mouseX, mouseY, partialTick);
    }

    /** Paints each tab's backing, with heat on the selected one. */
    private void drawTabBacking(GuiGraphics g) {
        int tabX = panelX + 12;
        int ty = panelTop + HEADER_HEIGHT;
        for (Tab t : Tab.values()) {
            if (t == tab) {
                // Selected: a warm gradient inside a bright left edge, so it reads
                // as lit from the header band above.
                g.fillGradient(tabX, ty, tabX + TAB_WIDTH, ty + ROW_HEIGHT, TAB_ACTIVE, 0xFF20140A);
                g.fill(tabX, ty, tabX + 2, ty + ROW_HEIGHT, EMBER);
            } else {
                g.fill(tabX, ty, tabX + TAB_WIDTH, ty + ROW_HEIGHT, TAB_IDLE);
                g.fill(tabX, ty, tabX + 1, ty + ROW_HEIGHT, 0xFF2A1A0E);
            }
            ty += ROW_HEIGHT + ROW_GAP;
        }
    }

    /**
     * Flushes any vanilla slider whose 600 ms delayed apply has not fired yet.
     *
     * <p>{@code OptionInstance.set} is what makes a change real, and the slider only
     * calls it from {@code applyUnsavedValue}, either immediately (options that
     * apply on release) or from its own {@code renderWidget} once the delay
     * expires. Any path that discards the widget inside that window silently drops
     * the change: closing the screen, and — less obviously — switching tabs, which
     * rebuilds the widget set. Both call here first.
     *
     * <p>{@code applyUnsavedValue} is idempotent: it compares the slider's value
     * against {@code OptionInstance.get()} and returns when they are equal, so
     * running it over every widget costs one comparison in the common case.
     */
    private void commitPendingSliderValues() {
        for (var child : children()) {
            if (child instanceof OptionInstance.OptionInstanceSliderButton<?> slider) {
                slider.applyUnsavedValue();
            }
        }
    }

    /**
     * Commits and flushes vanilla's options, exactly as {@code OptionsSubScreen} does.
     *
     * <p>Without this the reused vanilla sliders are write-only across a session:
     * {@code OptionInstance.set} updates the in-memory value and fires its side
     * effects, but nothing writes {@code options.txt}. Vanilla's save points are its
     * own settings screens ({@code removed()}), a handful of places in {@code
     * Minecraft} (window creation, first-server join, fullscreen errors) and debug
     * keys — none of which this screen passes through. A render-distance change made
     * here would look applied, survive until the process exited, and be gone on the
     * next launch.
     *
     * <p>Called from {@code removed()} rather than {@link #onClose()} because
     * {@code Minecraft.setScreen} invokes {@code removed()} on the outgoing screen
     * for every path, so Escape and the Done button are covered by one method.
     */
    @Override
    public void removed() {
        if (minecraft == null) return;
        commitPendingSliderValues();
        if (minecraft.options != null) minecraft.options.save();
    }

    @Override
    public void onClose() {
        // Escape and the Done button both arrive here (Screen.keyPressed routes
        // Escape through shouldCloseOnEsc() into this method), so one path serves
        // both. A null parent is legal and means "back to the game": setScreen(null)
        // drops the GUI and restores the HUD, which is the only sensible destination
        // when there was no screen behind this one.
        if (minecraft != null) minecraft.setScreen(parent);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return true;
    }

    // ---------------------------------------------------------------- widgets

    /** Slider over bgfx's frame-latency range, showing the effective value. */
    private static final class LatencySlider extends AbstractSliderButton {

        LatencySlider(int x, int y, int w, int h) {
            super(x, y, w, h, Component.empty(), normalised(ThermiteConfig.maxFrameLatency()));
            updateMessage();
        }

        private static double normalised(int latency) {
            int span = ThermiteConfig.MAX_FRAME_LATENCY - ThermiteConfig.MIN_FRAME_LATENCY;
            return span == 0 ? 0.0 : (latency - ThermiteConfig.MIN_FRAME_LATENCY) / (double) span;
        }

        private int latency() {
            int span = ThermiteConfig.MAX_FRAME_LATENCY - ThermiteConfig.MIN_FRAME_LATENCY;
            // Round rather than truncate: every stop must be reachable, and
            // truncation makes the top one impossible to hit.
            return ThermiteConfig.MIN_FRAME_LATENCY + (int) Math.round(value * span);
        }

        @Override
        protected void updateMessage() {
            // "(restart)" is not decoration: frame latency cannot be re-applied to a
            // live context, so a slider showing only a number would look broken the
            // moment the player noticed no change.
            setMessage(Component.translatable("thermite.video.latency")
                    .append(Component.literal(": " + latency()))
                    .append(Component.translatable("thermite.video.restart")));
        }

        @Override
        protected void applyValue() {
            // Stored only. bgfx_reset's fourth argument is a texture format, and
            // Context::reset never writes maxFrameLatency, so only bgfx_init reads it.
            ThermiteConfig.setMaxFrameLatency(latency());
        }
    }

    /** Slider over the pack's shadow distance, in blocks. */
    private static final class ShadowDistanceSlider extends AbstractSliderButton {

        ShadowDistanceSlider(int x, int y, int w, int h) {
            super(x, y, w, h, Component.empty(),
                    (ThermiteConfig.shadowDistance() - ThermiteConfig.MIN_SHADOW_DISTANCE)
                            / (double) (ThermiteConfig.MAX_SHADOW_DISTANCE
                            - ThermiteConfig.MIN_SHADOW_DISTANCE));
            updateMessage();
        }

        private float distance() {
            float span = ThermiteConfig.MAX_SHADOW_DISTANCE - ThermiteConfig.MIN_SHADOW_DISTANCE;
            float raw = ThermiteConfig.MIN_SHADOW_DISTANCE + (float) value * span;
            // Snap to 16-block steps: the pack's own setting is quantised, and a
            // continuous slider invites values a few blocks off it for no benefit.
            return Math.round(raw / 16.0f) * 16.0f;
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.translatable("thermite.video.shadowDistance")
                    .append(Component.literal(": " + (int) distance())));
        }

        @Override
        protected void applyValue() {
            ThermiteConfig.setShadowDistance(distance());
        }
    }
}
