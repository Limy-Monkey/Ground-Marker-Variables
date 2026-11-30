package com.groundmarkervariables.variables.support;

import com.groundmarkervariables.GroundMarkerVariablesConfig;
import com.groundmarkervariables.variables.label.MetronomeLabelVariable;
import javax.inject.Inject;
import net.runelite.client.util.HotkeyListener;

// Offsets every {metronome} tile to start counting from the tick after this hotkey is pressed, showing the final value
// until then; with "Reset on Tick 1", from the tick it's pressed (see MetronomeLabelVariable#reset).
public class MetronomeResetHotkeyListener extends HotkeyListener {
    private final MetronomeLabelVariable metronome;
    // Run after each reset: nearby labels redrawn now, not at the next tick.
    private Runnable onReset = () -> {};

    @Inject
    private MetronomeResetHotkeyListener(GroundMarkerVariablesConfig config, MetronomeLabelVariable metronome) {
        super(config::resetMetronomeHotkey);
        this.metronome = metronome;
    }

    public void onReset(Runnable onReset) {
        this.onReset = onReset;
    }

    @Override
    public void hotkeyPressed() {
        metronome.reset();
        onReset.run();
    }
}
