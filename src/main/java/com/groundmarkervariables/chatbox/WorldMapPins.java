package com.groundmarkervariables.chatbox;

import com.google.common.base.Strings;
import com.groundmarkervariables.GroundMarkerVariablesConfig;
import com.groundmarkervariables.markers.GroundMarkerPointData;
import com.groundmarkervariables.markers.MarkerSet;
import com.groundmarkervariables.markers.minify.MarkerMinifier;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import net.runelite.api.Client;
import net.runelite.api.IndexDataBase;
import net.runelite.api.MenuEntry;
import net.runelite.api.Point;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.ui.overlay.worldmap.WorldMapOverlay;
import net.runelite.client.ui.overlay.worldmap.WorldMapPoint;
import net.runelite.client.ui.overlay.worldmap.WorldMapPointManager;
import net.runelite.client.util.LinkBrowser;
import net.runelite.client.util.Text;

// The Marker Manager's and Marker Sets' world map: pins for their markers (drawn while the map is open), and moving the
// open map to markers, switching maps (e.g. to Prifddinas) through the map's own link handling.
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class WorldMapPins {
    // The cache index and archive holding each world map's composite; Tutorial Island's isn't in the map's list.
    private static final int TUTORIAL_ISLAND_MAP = 37;
    private static final int WORLDMAP_INDEX = 19;
    private static final int COMPOSITES = 1;
    private static final String RUNELITE_TILE_MAP = "https://runelite.net/tile/show/#";
    // Region Corners: regions around the tiles' marked, and the colors alternating between them.
    private static final int CORNER_REACH = 3;
    private static final Color CORNER_COLOR = Color.WHITE;
    private static final Color CORNER_OTHER_COLOR = Color.GRAY;

    private final Client client;
    private final ClientThread clientThread;
    private final WorldMapPointManager worldMapPointManager;
    private final WorldMapOverlay worldMapOverlay;
    private final GroundMarkerVariablesConfig config;
    private final MarkerMinifier markerMinifier;
    private final ScheduledExecutorService executor;
    private final List<WorldMapPoint> pins = new ArrayList<>();

    // Our pins' own class, telling them apart from other world map points.
    public static final class Pin extends WorldMapPoint {
        private Pin(WorldPoint worldPoint, BufferedImage image) {
            super(worldPoint, image);
        }
    }
    // What pinned them, so the same rows aren't pinned again.
    @Nullable
    @Getter
    private Object pinnedKey;
    // The world maps drawing a zone's plane (see mapsAt and key), kept while a chatbox is open (see close); the points still to
    // check, and what runs once they are (both guarded by unchecked).
    private final Map<Integer, List<Integer>> mapped = new ConcurrentHashMap<>();
    private final Map<Integer, WorldPoint> unchecked = new LinkedHashMap<>();
    // The open chatbox's reload, run once (client thread) as each batch of points is checked.
    @Setter
    @Nullable
    private Runnable onChecked;

    // The Map submenu's choices for tiles (see SearchableChatbox#addSubmenu). On World Map, if they're on one: runs pin, then moves
    // the map to them if it's open (else notice says they're pinned). On RuneLite.net: browsed, there.
    public Map<String, Runnable> mapChoices(List<GroundMarkerPointData> tiles, List<GroundMarkerPointData> browsed, Runnable pin,
        Consumer<String> notice) {
        Map<String, Runnable> choices = new LinkedHashMap<>();
        if (onAnyMap(tiles)) {
            choices.put("On World Map", () -> {
                pin.run();
                if (mapOpen()) {
                    moveTo(tiles);
                } else {
                    notice.accept("Pinned: open the world map to see them.");
                }
            });
        }
        choices.put("On RuneLite.net", () -> browse(browsed));
        return choices;
    }

    // Pins each tooltip's tiles, in their color made solid, unless key's are pinned already.
    public void pin(Object key, Map<String, List<GroundMarkerPointData>> tilesByTooltip) {
        if (key.equals(pinnedKey)) {
            return;
        }
        clear();
        pinnedKey = key;
        Map<Integer, BufferedImage> images = new HashMap<>();
        tilesByTooltip.forEach((tooltip, tiles) -> tiles.forEach(tile -> {
            int rgb = (tile.getColor() != null ? tile.getColor() : config.markerColor()).getRGB() | 0xFF000000;
            WorldMapPoint pin = new Pin(tile.worldPoint(), images.computeIfAbsent(rgb, c -> SuggestionIconOverlay.diamond(new Color(c))));
            pin.setTooltip(Text.escapeJagex(tooltip));
            // Clickable: RuneLite's "Focus on <name>" for it (see clicked).
            pin.setName(Text.escapeJagex(tooltip));
            pin.setJumpOnClick(true);
            pins.add(pin);
            worldMapPointManager.add(pin);
        }));
    }

    // The tile of the pin a clicked menu entry is RuneLite's Focus on for (by its name; the one nearest the mouse if several
    // share it), else null.
    @Nullable
    public WorldPoint clicked(MenuEntry entry) {
        if (!"Focus on".equals(entry.getOption())) {
            return null;
        }
        String name = Text.removeTags(entry.getTarget());
        Point mouse = client.getMouseCanvasPosition();
        WorldPoint nearest = null;
        long nearestDistance = Long.MAX_VALUE;
        for (WorldMapPoint pin : pins) {
            Point at = name.equals(Text.removeTags(pin.getName())) ? worldMapOverlay.mapWorldPointToGraphicsPoint(pin.getWorldPoint()) : null;
            long distance = at == null ? Long.MAX_VALUE : (long) (at.getX() - mouse.getX()) * (at.getX() - mouse.getX())
                + (long) (at.getY() - mouse.getY()) * (at.getY() - mouse.getY());
            if (distance < nearestDistance) {
                nearest = pin.getWorldPoint();
                nearestDistance = distance;
            }
        }
        return nearest;
    }

    public boolean isPinned(WorldPoint tile) {
        return pins.stream().anyMatch(pin -> pin.getWorldPoint().equals(tile));
    }

    // All set's tiles, each named by its entry.
    public void pin(MarkerSet set) {
        Map<String, List<GroundMarkerPointData>> byEntry = new LinkedHashMap<>();
        set.entries.forEach(entry -> byEntry.computeIfAbsent(entry.name(), name -> new ArrayList<>()).addAll(entry.tiles));
        pin(set, byEntry);
    }

    public void clear() {
        pins.forEach(worldMapPointManager::remove);
        pins.clear();
        pinnedKey = null;
    }

    // The chatbox closed: no pins, nothing to reload, and the maps found are forgotten.
    public void close() {
        clear();
        onChecked = null;
        mapped.clear();
    }

    // tiles on runelite.net's tile map, which draws every area at its real coordinates (unlike the world map), each labeled
    // by its label's first line, as written. The tiles go after "#", so they stay in the browser.
    private void browse(List<GroundMarkerPointData> tiles) {
        List<GroundMarkerPointData> shown = new ArrayList<>();
        tiles.forEach(tile -> shown.add(tile.withLabel(Strings.emptyToNull(MarkerSet.firstLine(tile.getLabel())))));
        if (config.regionCorners()) {
            shown.addAll(regionCorners(tiles));
        }
        LinkBrowser.browse(RUNELITE_TILE_MAP + markerMinifier.exportPlainBase64(shown));
    }

    // Each corner of tiles' regions and those within CORNER_REACH, on the first tile's plane, as "Region 12850 NW corner",
    // in a checkerboard of two colors. After the tiles, since the map shows the first one's plane.
    private static List<GroundMarkerPointData> regionCorners(List<GroundMarkerPointData> tiles) {
        Set<Integer> regions = new LinkedHashSet<>();
        for (GroundMarkerPointData tile : tiles) {
            for (int dx = -CORNER_REACH; dx <= CORNER_REACH; dx++) {
                for (int dy = -CORNER_REACH; dy <= CORNER_REACH; dy++) {
                    int x = (tile.getRegionId() >> 8) + dx;
                    int y = (tile.getRegionId() & 0xFF) + dy;
                    if (x >= 0 && x < 256 && y >= 0 && y < 256) {
                        regions.add(x << 8 | y);
                    }
                }
            }
        }
        List<GroundMarkerPointData> corners = new ArrayList<>();
        int plane = tiles.isEmpty() ? 0 : tiles.get(0).getZ();
        for (int region : regions) {
            Color color = ((region >> 8) + region) % 2 == 0 ? CORNER_COLOR : CORNER_OTHER_COLOR;
            for (int corner = 0; corner < 4; corner++) {
                int x = corner % 2 * 63;
                int y = corner / 2 * 63;
                corners.add(new GroundMarkerPointData(region, x, y, plane, color,
                    "Region " + region + " " + (y > 0 ? "N" : "S") + (x > 0 ? "E" : "W") + " corner"));
            }
        }
        return corners;
    }

    private boolean mapOpen() {
        Widget map = client.getWidget(InterfaceID.Worldmap.MAP_CONTAINER);
        return map != null && !map.isHidden();
    }

    // Moves the open map, as its own links do (VarClientID.WORLDMAP_INTERMAPLINK), to the middle of tiles on a map (see
    // onAnyMap), on their most common floor.
    private void moveTo(List<GroundMarkerPointData> tiles) {
        List<WorldPoint> points = new ArrayList<>();
        Map<Integer, Integer> floors = new HashMap<>();
        tiles.stream().filter(tile -> !mapped.getOrDefault(key(tile.worldPoint()), List.of()).isEmpty()).forEach(tile -> {
            points.add(tile.worldPoint());
            floors.merge(tile.getZ(), 1, Integer::sum);
        });
        if (points.isEmpty()) {
            return;
        }
        int x = (int) points.stream().mapToInt(WorldPoint::getX).average().orElse(0);
        int y = (int) points.stream().mapToInt(WorldPoint::getY).average().orElse(0);
        int floor = floors.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
        client.setVarcIntValue(VarClientID.WORLDMAP_INTERMAPLINK, coord(new WorldPoint(x, y, floor)));
    }

    // Whether any of tiles' regions is on some world map (see onAnyMap(tile)); checks them all, for moveTo().
    private boolean onAnyMap(List<GroundMarkerPointData> tiles) {
        boolean any = false;
        for (GroundMarkerPointData tile : tiles) {
            any |= onAnyMap(tile);
        }
        return any;
    }

    // Its zone (8x8 tiles, what a map draws at the finest) and plane.
    private static int key(WorldPoint point) {
        return (point.getX() >> 3) << 13 | (point.getY() >> 3) << 2 | point.getPlane();
    }

    // Whether tile's region is on some world map (not e.g. a raid's rooms); unknown is false (see mapAt).
    private boolean onAnyMap(GroundMarkerPointData tile) {
        Integer map = mapAt(tile.worldPoint());
        return map != null && map >= 0;
    }

    // The id of the world map drawing point's zone and plane, any other map's before the surface's (RegionNames#SURFACE_MAP),
    // -1 if none. Null until checked in the background, all at once, then onChecked runs.
    @Nullable
    public Integer mapAt(WorldPoint point) {
        List<Integer> maps = mapsAt(point);
        return maps == null ? null : maps.isEmpty() ? -1 : maps.get(0);
    }

    // Every world map drawing point's zone and plane, as mapAt prefers them (the surface last); empty if none, null until
    // checked.
    @Nullable
    public List<Integer> mapsAt(WorldPoint point) {
        int key = key(point);
        List<Integer> maps = mapped.get(key);
        if (maps == null) {
            synchronized (unchecked) {
                if (unchecked.isEmpty()) {
                    executor.execute(this::check);
                }
                unchecked.putIfAbsent(key, point);
            }
        }
        return maps;
    }

    // In the background: each map's composite, as the client's own lookup reads it: its map squares (whole regions), then
    // zones, each its planes (lowest and count), source region x and y, a zone's x and y in it, and where the map draws it.
    private void check() {
        Map<Integer, WorldPoint> points;
        synchronized (unchecked) {
            points = new HashMap<>(unchecked);
            unchecked.clear();
        }
        Map<Integer, List<Integer>> found = new HashMap<>();
        points.keySet().forEach(key -> found.put(key, new ArrayList<>()));
        IndexDataBase index = client.getIndex(WORLDMAP_INDEX);
        int[] maps = index.getFileIds(COMPOSITES);
        // The surface (0) last. No map draws a zone twice.
        for (int i = maps.length - 1; i >= 0; i--) {
            int map = maps[i];
            byte[] data = map == TUTORIAL_ISLAND_MAP ? null : index.loadData(COMPOSITES, map);
            ByteBuffer in = ByteBuffer.wrap(data != null ? data : new byte[4]);
            for (int zones = 0; zones < 2; zones++) {
                for (int n = in.getShort(); n > 0; n--) {
                    in.get();
                    int min = in.get(), levels = in.get(), x = in.getShort(), y = in.getShort();
                    int zone = zones > 0 ? in.getShort() : -1;
                    in.position(in.position() + 4 + zones * 2);
                    points.forEach((key, point) -> {
                        if (point.getPlane() >= min && point.getPlane() < min + levels && point.getX() >> 6 == x && point.getY() >> 6 == y
                            && (zone < 0 || zone == ((point.getX() >> 3 & 7) << 8 | point.getY() >> 3 & 7))) {
                            found.get(key).add(map);
                        }
                    });
                }
            }
        }
        mapped.putAll(found);
        clientThread.invoke(() -> {
            if (onChecked != null) {
                onChecked.run();
            }
        });
    }

    // A clientscript coord: plane, x and y packed.
    private static int coord(WorldPoint point) {
        return point.getPlane() << 28 | point.getX() << 14 | point.getY();
    }
}
