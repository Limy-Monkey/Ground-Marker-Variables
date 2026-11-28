package com.groundmarkervariables.variables.support;

import java.util.Collection;
import javax.annotation.Nullable;
import lombok.experimental.UtilityClass;

// Overlay icon tags for a variable's "icon" option. Off icons are drawn darkened, and unsure ones
// (null, e.g. a party member's spellbook isn't known) less so.
@UtilityClass
public final class Icons {
    private final int OFF_BRIGHTNESS = 25;
    private final int UNSURE_BRIGHTNESS = 75;

    public String sprite(int spriteId) {
        return "<sprite=" + spriteId + ">";
    }

    public String sprite(int spriteId, @Nullable Boolean on) {
        return Boolean.TRUE.equals(on) ? sprite(spriteId) : "<sprite=" + spriteId + "@" + brightness(on) + "%>";
    }

    public String item(int itemId) {
        return "<item=" + itemId + ">";
    }

    // Each item's icon, back to back: {showItems}' and {runePouch}'.
    public String items(Collection<Integer> itemIds) {
        StringBuilder icons = new StringBuilder();
        itemIds.forEach(id -> icons.append(item(id)));
        return icons.toString();
    }

    public String item(int itemId, @Nullable Boolean on) {
        return Boolean.TRUE.equals(on) ? item(itemId) : "<item=" + itemId + "@" + brightness(on) + "%>";
    }

    private int brightness(@Nullable Boolean on) {
        return on == null ? UNSURE_BRIGHTNESS : OFF_BRIGHTNESS;
    }
}
