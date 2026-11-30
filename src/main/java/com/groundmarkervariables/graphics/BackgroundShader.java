package com.groundmarkervariables.graphics;

import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.Shape;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ForkJoinPool;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;
import javax.inject.Singleton;

// {ground} models and images drawn off the client thread (see GroundModelRenderer, GroundImageRenderer), one job at a time
// per key and never waited for: each frame shows a key's newest finished images, so a frame or so behind the camera. A job
// draws into the images shown before those, where the size fits. Client thread, but for the jobs.
@Singleton
public class BackgroundShader {
    // The keys drawn last frame and this one.
    private Map<List<Object>, Slot> last = new HashMap<>();
    private Map<List<Object>, Slot> now = new HashMap<>();

    // Up to three images a key: two shown, and one a job only keeps for the next to reuse.
    private static final class Slot {
        private volatile boolean busy;
        private volatile BufferedImage[] shown = new BufferedImage[3];
        // For the next job, set by the last before it clears busy.
        private BufferedImage[] spare = new BufferedImage[3];
    }

    // Before the tile pass: keys not drawn last frame are dropped.
    public void newFrame() {
        last = now;
        now = new HashMap<>();
    }

    public void clear() {
        last.clear();
        now.clear();
    }

    // key's newest images (none until its first job is done), after starting shade on the spare ones unless key's busy.
    // Read after starting it, so the job never draws into what's shown.
    public BufferedImage[] shaded(List<Object> key, UnaryOperator<BufferedImage[]> shade) {
        Slot slot = Objects.requireNonNullElseGet(last.remove(key), Slot::new);
        now.put(key, slot);
        if (!slot.busy) {
            slot.busy = true;
            BufferedImage[] spare = slot.spare;
            ForkJoinPool.commonPool().execute(() -> {
                try {
                    BufferedImage[] done = shade.apply(spare);
                    slot.spare = slot.shown;
                    slot.shown = done;
                } finally {
                    slot.busy = false;
                }
            });
        }
        return slot.shown;
    }

    // image if it's width x height, cleared, else a new one.
    static BufferedImage blank(@Nullable BufferedImage image, int width, int height) {
        if (image == null || image.getWidth() != width || image.getHeight() != height) {
            return new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE);
        }
        Arrays.fill(((DataBufferInt) image.getRaster().getDataBuffer()).getData(), 0);
        return image;
    }

    // image at its own size, centered on bounds (clipped to clip if any): drawn for an earlier frame's, the same unless the
    // camera or what it shows changed. Never scaled here, which would be the client thread's work.
    static void blit(Graphics2D graphics, @Nullable BufferedImage image, Rectangle bounds, @Nullable Shape clip, float opacity) {
        if (image == null) {
            return;
        }
        Graphics2D g = (Graphics2D) graphics.create();
        if (clip != null) {
            g.clip(clip);
        }
        if (opacity < 1f) {
            g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, opacity));
        }
        g.drawImage(image, bounds.x + (bounds.width - image.getWidth()) / 2, bounds.y + (bounds.height - image.getHeight()) / 2, null);
        g.dispose();
    }
}
