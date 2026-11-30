package com.groundmarkervariables.graphics;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import javax.annotation.Nullable;
import javax.inject.Inject;
import lombok.RequiredArgsConstructor;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.Perspective;
import net.runelite.api.Point;
import net.runelite.api.coords.LocalPoint;

// {ground}: an image drawn flat on a tile, top to the north. The tile is cut into cells whose corners are
// projected separately (so it follows slopes and perspective), each cell drawn with one affine transform.
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class GroundImageRenderer {
    // Space left around the image inside the tile, in local units, and the size left inside it.
    private static final int MARGIN = 8;
    public static final int SIZE = Perspective.LOCAL_TILE_SIZE - MARGIN * 2;
    private static final int CELLS = 4;
    private static final int MAX_UPSCALE = 8;
    // Pixels per local unit along a shadow's shift is measured across this many local units.
    private static final int SHIFT_PROBE = 64;
    // Keyed by the (already cached) emoji image, icon row or text image; weak, as text images come and go.
    private static final Map<BufferedImage, BufferedImage> PADDED = new WeakHashMap<>();

    private final Client client;
    private final BackgroundShader shader;

    public void clear() {
        PADDED.clear();
    }

    // center moved east and north local units in a frame turned facing degrees clockwise (its north toward facing).
    public static LocalPoint turned(LocalPoint center, double east, double north, int facing) {
        double angle = Math.toRadians(facing);
        double sin = Math.sin(angle), cos = Math.cos(angle);
        return new LocalPoint((int) Math.round(center.getX() + east * cos + north * sin),
            (int) Math.round(center.getY() - east * sin + north * cos), center.getWorldView());
    }

    // Screen px per local unit across a width x height box centered offsetNorth north of the tile's center (in a frame
    // turned to facing), from its widest projected extent; 0 if a corner isn't on screen.
    public double pixelsPerUnit(LocalPoint center, int plane, int facing, double offsetNorth, double width, double height) {
        Polygon area = new Polygon();
        for (int corner = 0; corner < 4; corner++) {
            Point p = Perspective.localToCanvas(client,
                turned(center, (corner % 2 == 0 ? -width : width) / 2, offsetNorth + (corner < 2 ? -height : height) / 2, facing), plane);
            if (p == null) {
                return 0;
            }
            area.addPoint(p.getX(), p.getY());
        }
        Rectangle extent = area.getBounds();
        return Math.max(extent.width, extent.height) / Math.max(width, height);
    }

    // area's bounds grown margin px and cut to the canvas; null if empty.
    @Nullable
    static Rectangle onCanvas(Client client, Polygon area, int margin) {
        Rectangle bounds = area.getBounds();
        bounds.grow(margin, margin);
        bounds = bounds.intersection(new Rectangle(0, 0, client.getCanvasWidth(), client.getCanvasHeight()));
        return area.npoints == 0 || bounds.isEmpty() ? null : bounds;
    }

    // Fitted in a width x height box offsetNorth north of center, top toward facing, lift over the ground. smooth: emoji;
    // otherwise upscaled into even pixel blocks (items, sprites). Unless shift is -1, over a black copy of it at shadowLift,
    // moved shift image px right and down (turned with the image), drawn only inside shadowClip (null: anywhere).
    // Projected here, its cells drawn in the background (see BackgroundShader), kept apart by tile, lift and shift's sign
    // (none, icons, text), not size: text changing size shows the last until the new one's drawn, rather than nothing.
    public void draw(Graphics2D graphics, LocalPoint center, int plane, BufferedImage image, boolean smooth, float opacity, int facing,
        double offsetNorth, double width, double height, int lift, int shadowLift, int shift, @Nullable Shape shadowClip) {
        double scale = Math.min(width / image.getWidth(), height / image.getHeight());
        // Smooth sampling stops hard at the image's edge, so pixels touching it would end in a straight cut; a
        // transparent border lets them fade out like any other edge.
        int pad = smooth ? 1 : 0;
        double halfW = (image.getWidth() + pad * 2) * scale / 2;
        double halfH = (image.getHeight() + pad * 2) * scale / 2;
        if (smooth) {
            image = padded(image);
        }
        Point[][] corners = new Point[CELLS + 1][CELLS + 1];
        Polygon area = new Polygon();
        for (int row = 0; row <= CELLS; row++) {
            for (int col = 0; col <= CELLS; col++) {
                LocalPoint point = turned(center, -halfW + halfW * 2 * col / CELLS, offsetNorth + halfH - halfH * 2 * row / CELLS, facing);
                Point p = Perspective.localToCanvas(client, point, plane, lift);
                corners[row][col] = p;
                if (p != null) {
                    area.addPoint(p.getX(), p.getY());
                }
            }
        }

        Rectangle bounds = onCanvas(client, area, 2);
        if (bounds == null) {
            return;
        }

        // Blown up (in the background, into the job's spare) so each source pixel spans a few screen pixels, then sampled
        // smoothly: crisp, even pixels.
        Rectangle extent = area.getBounds();
        int factor = smooth ? 1 : Math.max(1, Math.min(MAX_UPSCALE,
            (int) Math.ceil(Math.max(extent.width, extent.height) / (double) Math.max(image.getWidth(), image.getHeight()))));
        BufferedImage source = image;
        BufferedImage[] shaded = shader.shaded(List.of(center, lift, Integer.signum(shift)), spare -> {
            BufferedImage big = upscaled(spare[2], source, factor);
            BufferedImage out = cells(spare[0], big, corners, bounds);
            // Only a copy is kept for reuse, never source itself.
            return new BufferedImage[]{out, shift >= 0 ? blackened(spare[1], out) : null, big == source ? null : big};
        });
        // The shadow where the image goes, moved: its shift (local units) as screen px, measured across SHIFT_PROBE units.
        if (shift >= 0 && shaded[1] != null) {
            LocalPoint at = turned(center, 0, offsetNorth, facing);
            Point from = Perspective.localToCanvas(client, at, plane, lift);
            Point to = Perspective.localToCanvas(client, at, plane, shadowLift);
            Point probe = Perspective.localToCanvas(client, turned(center, SHIFT_PROBE, offsetNorth - SHIFT_PROBE, facing), plane, shadowLift);
            if (from != null && to != null && probe != null) {
                double perUnit = shift * scale / SHIFT_PROBE;
                BackgroundShader.blit(graphics, shaded[1], new Rectangle(bounds.x + to.getX() - from.getX() + (int) Math.round((probe.getX() - to.getX()) * perUnit),
                    bounds.y + to.getY() - from.getY() + (int) Math.round((probe.getY() - to.getY()) * perUnit), bounds.width, bounds.height), shadowClip, opacity);
            }
        }
        BackgroundShader.blit(graphics, shaded[0], bounds, null, opacity);
    }

    // A black copy (alpha kept) of image, into spare when it fits. Any thread.
    private static BufferedImage blackened(@Nullable BufferedImage spare, BufferedImage image) {
        BufferedImage black = BackgroundShader.blank(spare, image.getWidth(), image.getHeight());
        Graphics2D g = black.createGraphics();
        g.drawImage(image, 0, 0, null);
        g.setComposite(AlphaComposite.SrcIn);
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, image.getWidth(), image.getHeight());
        g.dispose();
        return black;
    }

    // image's cells onto their projected corners, into spare when it fits. With Src, so overlaps overwrite rather than
    // double up. Any thread.
    private static BufferedImage cells(@Nullable BufferedImage spare, BufferedImage image, Point[][] corners, Rectangle bounds) {
        BufferedImage out = BackgroundShader.blank(spare, bounds.width, bounds.height);
        Graphics2D g = out.createGraphics();
        g.setComposite(AlphaComposite.Src);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.translate(-bounds.x, -bounds.y);
        double cellW = image.getWidth() / (double) CELLS;
        double cellH = image.getHeight() / (double) CELLS;
        for (int row = 0; row < CELLS; row++) {
            for (int col = 0; col < CELLS; col++) {
                Point nw = corners[row][col], ne = corners[row][col + 1], sw = corners[row + 1][col], se = corners[row + 1][col + 1];
                if (nw == null || ne == null || sw == null || se == null) {
                    continue;
                }
                drawCell(g, image, col * cellW, row * cellH, cellW, cellH, nw, ne, sw);
            }
        }
        g.dispose();
        return out;
    }

    // image with a 1px transparent border, cached per image.
    private static BufferedImage padded(BufferedImage image) {
        return PADDED.computeIfAbsent(image, i -> {
            BufferedImage out = new BufferedImage(i.getWidth() + 2, i.getHeight() + 2, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = out.createGraphics();
            g.drawImage(i, 1, 1, null);
            g.dispose();
            return out;
        });
    }

    // image blown up factor times with nearest-neighbour, into spare when it fits; image itself if factor is 1. Not kept.
    public static BufferedImage upscaled(@Nullable BufferedImage spare, BufferedImage image, int factor) {
        if (factor <= 1) {
            return image;
        }
        BufferedImage scaled = BackgroundShader.blank(spare, image.getWidth() * factor, image.getHeight() * factor);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        g.drawImage(image, 0, 0, scaled.getWidth(), scaled.getHeight(), null);
        g.dispose();
        return scaled;
    }

    // The image's u, v, w x h cell onto the parallelogram nw, ne, sw (its fourth corner where those three put it), no clip:
    // with a source px of margin, so neighbouring cells overlap rather than leave hairline gaps.
    private static void drawCell(Graphics2D graphics, BufferedImage image, double u, double v, double w, double h, Point nw, Point ne, Point sw) {
        int x0 = Math.max(0, (int) Math.floor(u) - 1), y0 = Math.max(0, (int) Math.floor(v) - 1);
        int x1 = Math.min(image.getWidth(), (int) Math.ceil(u + w) + 1), y1 = Math.min(image.getHeight(), (int) Math.ceil(v + h) + 1);
        if (x1 <= x0 || y1 <= y0) {
            return;
        }
        // Image (u, v) to nw, (u + w, v) to ne, (u, v + h) to sw.
        double ax = (ne.getX() - nw.getX()) / w, ay = (ne.getY() - nw.getY()) / w;
        double bx = (sw.getX() - nw.getX()) / h, by = (sw.getY() - nw.getY()) / h;
        AffineTransform transform = new AffineTransform(ax, ay, bx, by, nw.getX() - ax * u - bx * v, nw.getY() - ay * u - by * v);
        transform.translate(x0, y0);
        graphics.drawImage(image.getSubimage(x0, y0, x1 - x0, y1 - y0), transform, null);
    }
}
