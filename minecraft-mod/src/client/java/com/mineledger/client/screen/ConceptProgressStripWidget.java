package com.mineledger.client.screen;

import com.mineledger.accounting.mastery.ConceptProgressionService;
import com.mineledger.presentation.WindowViewport;
import java.util.List;
import java.util.function.Supplier;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.WidgetTooltipHolder;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;

/**
 * Read-only mastery overview. Bars fill from the bottom and wrap before becoming too narrow.
 *
 * <p>The same strip serves local practice and online assignments: it draws whatever bars it is given and
 * knows nothing about where the numbers came from.
 */
final class ConceptProgressStripWidget extends AbstractWidget {
    /** One concept: how many of its required correct answers are in, and whether it is the one on screen. */
    record Bar(String title, int credits, int required, boolean completed, boolean current) { }

    private final Font font;
    private final List<Bar> bars;
    private final int columns;
    private final int barWidth;
    private int hoveredConcept = -1;
    private final Supplier<WindowViewport> viewport;
    private final WidgetTooltipHolder scaledTooltip = new WidgetTooltipHolder();

    /** Local practice: bars from the local progression service. */
    ConceptProgressStripWidget(Font font, int width, ConceptProgressionService service, String currentConceptId,
            Supplier<WindowViewport> viewport) {
        this(font, width, service.completedConcepts() + " of " + service.assignment().concepts().size() + " concepts completed",
                service.assignment().concepts().stream().map(concept -> {
                    var progress = service.progress().concept(concept.id());
                    return new Bar(concept.title(), progress.credits(), concept.requiredCorrectAnswers(), progress.completed(concept),
                            concept.id().equals(currentConceptId));
                }).toList(), viewport);
    }

    ConceptProgressStripWidget(Font font, int width, String summary, List<Bar> bars, Supplier<WindowViewport> viewport) {
        super(0, 0, width, 0, Component.literal(summary));
        this.font = font;
        this.bars = List.copyOf(bars);
        this.viewport = viewport;
        int count = Math.max(1, bars.size());
        int maxColumns = Math.max(1, width / 12);
        columns = count <= maxColumns ? count : Math.min(maxColumns, (count + 1) / 2);
        barWidth = Math.min(24, (width - (columns - 1) * 4) / columns);
        setHeight(13 + ((count + columns - 1) / columns) * 14);
    }

    @Override
    protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        graphics.text(font, getMessage(), getX(), getY(), AssignmentStyle.MUTED, false);
        Component hovered = null;
        int hoveredIndex = -1;
        for (int i = 0; i < bars.size(); i++) {
            Bar bar = bars.get(i);
            int x = getX() + (i % columns) * (barWidth + 4);
            int y = getY() + 12 + (i / columns) * 14;
            int color = bar.completed() ? AssignmentStyle.SUCCESS : AssignmentStyle.ACCENT;
            graphics.fill(x, y, x + barWidth, y + 10, 0xFFF0E8EA);
            int fillHeight = Math.min(8, 8 * bar.credits() / Math.max(1, bar.required()));
            if (fillHeight > 0) graphics.fill(x + 1, y + 9 - fillHeight, x + barWidth - 1, y + 9, color);
            graphics.outline(x, y, barWidth, 10, bar.current() ? AssignmentStyle.ACCENT : AssignmentStyle.BORDER);
            if (bar.current()) graphics.fill(x, y + 11, x + barWidth, y + 13, AssignmentStyle.ACCENT);
            if (mouseX >= x && mouseX < x + barWidth && mouseY >= y && mouseY < y + 13) {
                hoveredIndex = i;
                hovered = Component.literal((i + 1) + ". " + bar.title() + " — " + bar.credits()
                        + "/" + bar.required() + (bar.current() ? " (current)" : ""));
            }
        }
        if (hoveredIndex != hoveredConcept) {
            hoveredConcept = hoveredIndex;
            setTooltip(hovered == null ? null : Tooltip.create(hovered));
        }
    }

    @Override
    public void setTooltip(Tooltip tooltip) { scaledTooltip.set(tooltip); }

    @Override
    protected void extractTooltipForNextRenderPass(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        // Deferred tooltips render after the window pose has been popped: use screen coordinates.
        WindowViewport view = viewport.get();
        ScreenRectangle bounds = new ScreenRectangle((int) Math.floor(view.screenX(getX())),
                (int) Math.floor(view.screenY(getY())), (int) Math.ceil(getWidth() * view.scale()),
                (int) Math.ceil(getHeight() * view.scale()));
        scaledTooltip.refreshTooltipForNextRenderPass(graphics, (int) view.screenX(mouseX), (int) view.screenY(mouseY),
                isHovered(), isFocused(), bounds);
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        output.add(NarratedElementType.TITLE, getMessage());
        scaledTooltip.updateNarration(output);
    }
}
