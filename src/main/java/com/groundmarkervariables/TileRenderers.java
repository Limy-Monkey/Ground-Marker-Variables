package com.groundmarkervariables;

import com.groundmarkervariables.markers.CachedMarker;
import com.groundmarkervariables.markers.MarkerCulling;
import com.groundmarkervariables.markers.RenderedTiles;
import java.awt.Color;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.api.WorldView;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.GameStateChanged;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.PluginChanged;
import net.runelite.client.events.PluginMessage;
import net.runelite.client.events.ProfileChanged;

// Lets other plugins draw the marked tiles themselves: the outline and fill, say sharp in the 3D world as HD World
// Markers does. A plugin says which parts of a tile it draws and is sent the tiles, resolved as they are drawn here
// ({tileCol}, {borderWidth}...); what it draws of them is not drawn here. Labels, icons, corner brackets and {ground}
// content always are. The protocol is described in PluginMessageHandler, "3. Tile renderers". Tiles that fade (import
// previews), those of another world view (a boat) and those past a plugin's limit are drawn here whole.
// sync() and claim() run on the client thread.
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class TileRenderers {
    static final String NAMESPACE = "ground-marker-variables";
    static final String FIND_EVENT = "FindTileRenderers";
    static final String TILES_EVENT = "Tiles";
    // The parts of a tile a plugin can draw (bits of claim()).
    public static final int OUTLINE = 1;
    public static final int FILL = 2;
    // Tiles per plugin: when it names no limit, and at most.
    static final int DEFAULT_MAX_TILES = 1000;
    static final int MAX_TILES = 2000;
    // Frames between two looks for plugins that draw tiles; a plugin turned on or off is looked for at once.
    private static final int RECHECK_FRAMES = 120;

    private final Client client;
    private final EventBus eventBus;
    private final GroundMarkerVariablesConfig config;
    private final RenderedTiles renderedTiles;
    private final MarkerCulling markerCulling;

    // A plugin that draws tiles, and what it was sent.
    private static final class Renderer {
        final String name;
        final int parts;
        final int max;
        // The tiles it was sent last (it draws these), whether any were, what they were made from (see sync()) and the
        // number of the last message to it.
        Set<WorldPoint> points = Collections.emptySet();
        boolean sent;
        long signature;
        int sequence;

        Renderer(String name, int parts, int max) {
            this.name = name;
            this.parts = parts;
            this.max = max;
        }
    }

    private Map<String, Renderer> renderers = new LinkedHashMap<>();
    // Reused by sync(), for the lambda.
    private final long[] sum = new long[1];
    private final int[] count = new int[1];
    // Set from other threads (events): volatile.
    private volatile int framesToLook;
    // What the plugins had is gone (login screen, world hop, connection lost, another profile: they clear their marks
    // then), so the tiles are sent again.
    private volatile boolean forget;
    // The parts of each tile some plugin draws (OUTLINE | FILL).
    private volatile Map<WorldPoint, Integer> claimed = Collections.emptyMap();

    public void startUp() {
        eventBus.register(this);
        framesToLook = 0;
        forget = true;
    }

    // Tells every plugin to draw nothing (from the thread that stops us, not the client thread).
    public void shutDown() {
        eventBus.unregister(this);
        retractAll();
    }

    // Which parts of this tile (OUTLINE, FILL) another plugin draws, as sent: those are not drawn here.
    public int claim(WorldView wv, WorldPoint worldPoint) {
        return wv.isTopLevel() ? claimed.getOrDefault(worldPoint, 0) : 0;
    }

    // Once per frame, before the tiles draw: asks now and then which plugins draw tiles, and sends each the tiles again
    // when they or their looks changed (a message replaces the plugin's tiles).
    public void sync(Instant now) {
        if (!config.otherPluginsDrawTiles()) {
            retractAll();
            framesToLook = 0;
            return;
        }
        if (forget) {
            forget = false;
            for (Renderer renderer : renderers.values()) {
                renderer.sent = false;
            }
            claimed = Collections.emptyMap();
        }
        if (--framesToLook <= 0) {
            framesToLook = RECHECK_FRAMES;
            look();
        }
        if (renderers.isEmpty()) {
            return;
        }
        Player player = client.getLocalPlayer();
        if (player == null) {
            return;
        }

        // Once over the tiles without making anything: do they differ from what was sent?
        sum[0] = 0;
        count[0] = 0;
        renderedTiles.forEachShown(now, (wv, point, marker, opacity) -> {
            if (qualifies(wv, point, opacity)) {
                count[0]++;
                sum[0] += mixed(point, marker);
            }
        });
        long current = sum[0] * 31 + count[0] * 17L + config.fillOpacity();
        // A plugin's limit cuts the tiles to the nearest: they change as you move, then.
        for (Renderer renderer : renderers.values()) {
            if (count[0] > renderer.max) {
                current += player.getWorldLocation().hashCode() * 7L;
                break;
            }
        }
        boolean stale = false;
        for (Renderer renderer : renderers.values()) {
            stale |= !renderer.sent || renderer.signature != current;
        }
        if (!stale) {
            return;
        }

        List<Tile> tiles = new ArrayList<>(count[0]);
        WorldPoint here = player.getWorldLocation();
        renderedTiles.forEachShown(now, (wv, point, marker, opacity) -> {
            if (qualifies(wv, point, opacity)) {
                tiles.add(new Tile(point, marker, here.distanceTo(point)));
            }
        });
        boolean sorted = false;
        Color fill = new Color(0, 0, 0, config.fillOpacity());
        for (Renderer renderer : renderers.values()) {
            if (renderer.sent && renderer.signature == current) {
                continue;
            }
            // Past a plugin's limit: the nearest go to it, the rest are drawn here.
            if (tiles.size() > renderer.max && !sorted) {
                tiles.sort(Comparator.comparingInt((Tile t) -> t.distance));
                sorted = true;
            }
            List<Tile> mine = tiles.size() > renderer.max ? tiles.subList(0, renderer.max) : tiles;
            List<Map<String, Object>> list = new ArrayList<>(mine.size());
            Set<WorldPoint> points = new HashSet<>(mine.size() * 2);
            for (Tile t : mine) {
                list.add(t.map(this, fill));
                points.add(t.point);
            }
            send(renderer, list);
            renderer.points = points;
            renderer.sent = true;
            renderer.signature = current;
        }
        rebuildClaims();
    }

    // The tiles to hand over: of the top-level world view, opaque (not fading), on the plane, in range and in the scene,
    // as the overlay itself would draw them.
    private boolean qualifies(WorldView wv, WorldPoint point, float opacity) {
        return opacity >= 1f && wv.isTopLevel() && point.getPlane() == wv.getPlane()
            && markerCulling.inRange(point, GroundMarkerVariablesOverlay.MAX_DRAW_DISTANCE)
            && WorldPoint.isInScene(wv, point.getX(), point.getY());
    }

    // The outline as the overlay draws it (at full opacity): the tile's color, at {tileCol=N%}'s opacity (ARGB).
    private int outlineRgb(CachedMarker marker) {
        int rgb = marker.tileColor(config.markerColor()).getRGB();
        Float tileOpacity = marker.getMetaState().getTileOpacity();
        return tileOpacity != null ? (rgb & 0x00FFFFFF) | (Math.round(tileOpacity * 255) << 24) : rgb;
    }

    private Color outline(CachedMarker marker) {
        return new Color(outlineRgb(marker), true);
    }

    // {borderWidth}, else the Border width option.
    private float width(CachedMarker marker) {
        Float width = marker.getMetaState().getBorderWidth();
        return width != null ? width : (float) config.borderWidth();
    }

    // One tile's place and look as a number; added up they do not depend on the order the tiles come in.
    private long mixed(WorldPoint point, CachedMarker marker) {
        long h = point.getX() * 31L + point.getY();
        h = h * 31 + point.getPlane();
        h = h * 31 + outlineRgb(marker);
        h = h * 31 + Float.floatToIntBits(width(marker));
        h *= 0x9E3779B97F4A7C15L;
        return h ^ (h >>> 32);
    }

    // Asks which plugins draw tiles: each adds what it draws to the list given; it stays empty when none does. A plugin
    // that was there and is not is told to draw nothing, as it may only have missed the question.
    private void look() {
        List<Object> replies = new ArrayList<>();
        Map<String, Object> data = new HashMap<>();
        data.put("version", PluginMessageHandler.API_VERSION);
        data.put("renderers", replies);
        eventBus.post(new PluginMessage(NAMESPACE, FIND_EVENT, data));

        Map<String, Renderer> found = new LinkedHashMap<>();
        for (Object reply : replies) {
            if (!(reply instanceof Map)) {
                continue;
            }
            Map<?, ?> map = (Map<?, ?>) reply;
            Object name = map.get("name");
            int parts = parts(map.get("parts"));
            if (!(name instanceof String) || ((String) name).isEmpty() || parts == 0 || found.containsKey(name)) {
                continue;
            }
            Object limit = map.get("maxTiles");
            int max = limit instanceof Number ? Math.max(1, Math.min(MAX_TILES, ((Number) limit).intValue())) : DEFAULT_MAX_TILES;
            Renderer old = renderers.get(name);
            Renderer renderer = old != null && old.parts == parts && old.max == max ? old : new Renderer((String) name, parts, max);
            if (old != null) {
                renderer.sequence = old.sequence;
            }
            // It lost what it was sent (it was restarted, say), or not all: send it again.
            Object applied = map.get("applied");
            if (applied instanceof Number && ((Number) applied).intValue() != renderer.sequence) {
                renderer.sent = false;
            }
            found.put((String) name, renderer);
        }
        boolean changed = !found.keySet().equals(renderers.keySet());
        for (Renderer renderer : renderers.values()) {
            Renderer now = found.get(renderer.name);
            if (now != renderer) {
                changed = true;
                if (now == null && renderer.sent) {
                    send(renderer, Collections.emptyList());
                }
            }
        }
        renderers = found;
        if (changed) {
            rebuildClaims();
        }
    }

    // OUTLINE | FILL of the names in a list, others left out.
    private static int parts(Object names) {
        int parts = 0;
        if (names instanceof Iterable) {
            for (Object name : (Iterable<?>) names) {
                if ("outline".equals(name)) {
                    parts |= OUTLINE;
                } else if ("fill".equals(name)) {
                    parts |= FILL;
                }
            }
        }
        return parts;
    }

    private void send(Renderer renderer, List<Map<String, Object>> tiles) {
        Map<String, Object> data = new HashMap<>();
        data.put("version", PluginMessageHandler.API_VERSION);
        data.put("renderer", renderer.name);
        data.put("sequence", ++renderer.sequence);
        data.put("tiles", Collections.unmodifiableList(tiles));
        eventBus.post(new PluginMessage(NAMESPACE, TILES_EVENT, data));
    }

    private void rebuildClaims() {
        Map<WorldPoint, Integer> map = new HashMap<>();
        for (Renderer renderer : renderers.values()) {
            if (renderer.sent) {
                for (WorldPoint point : renderer.points) {
                    map.merge(point, renderer.parts, (a, b) -> a | b);
                }
            }
        }
        claimed = map;
    }

    // Tells every plugin to draw nothing, so every tile is drawn here again.
    private void retractAll() {
        if (renderers.isEmpty() && claimed.isEmpty()) {
            return;
        }
        for (Renderer renderer : renderers.values()) {
            if (renderer.sent) {
                send(renderer, Collections.emptyList());
            }
        }
        renderers = new LinkedHashMap<>();
        claimed = Collections.emptyMap();
    }

    @Subscribe
    public void onGameStateChanged(GameStateChanged event) {
        GameState state = event.getGameState();
        if (state == GameState.LOGIN_SCREEN || state == GameState.HOPPING || state == GameState.CONNECTION_LOST) {
            forget = true;
        }
    }

    @Subscribe
    public void onProfileChanged(ProfileChanged event) {
        forget = true;
    }

    // A plugin turned on or off: look again at the next frame, and send the tiles again, as one may have been stopped and
    // started in between and lost them.
    @Subscribe
    public void onPluginChanged(PluginChanged event) {
        framesToLook = 0;
        forget = true;
    }

    private static final class Tile {
        final WorldPoint point;
        final CachedMarker marker;
        final int distance;
        // What a plugin is sent of it, made once for all plugins.
        private Map<String, Object> map;

        Tile(WorldPoint point, CachedMarker marker, int distance) {
            this.point = point;
            this.marker = marker;
            this.distance = distance;
        }

        Map<String, Object> map(TileRenderers renderers, Color fill) {
            if (map == null) {
                Map<String, Object> tile = new HashMap<>(8);
                tile.put("point", point);
                tile.put("color", renderers.outline(marker));
                tile.put("fill", fill);
                tile.put("width", renderers.width(marker));
                map = Collections.unmodifiableMap(tile);
            }
            return map;
        }
    }
}
