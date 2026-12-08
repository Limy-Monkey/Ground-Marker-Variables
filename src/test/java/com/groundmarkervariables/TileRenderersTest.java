package com.groundmarkervariables;

import com.groundmarkervariables.markers.CachedMarker;
import com.groundmarkervariables.markers.GroundMarkerPointData;
import com.groundmarkervariables.markers.MarkerCulling;
import com.groundmarkervariables.markers.RenderedTiles;
import com.groundmarkervariables.variables.meta.MetaState;
import java.awt.Color;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
import org.junit.Before;
import org.junit.Test;
import sun.misc.Unsafe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TileRenderersTest {
    private static final int BASE_X = 3200;
    private static final int BASE_Y = 3200;
    private static final int SCENE_SIZE = 104;

    private EventBus eventBus;
    private boolean enabled = true;
    private int fillOpacity = 50;
    private Color defaultColor = Color.YELLOW;
    private double defaultWidth = 2.0;
    private WorldPoint playerLocation = new WorldPoint(3220, 3220, 0);
    private int activePlane = 0;

    private final List<TestEntry> shownEntries = new ArrayList<>();
    private TileRenderers tileRenderers;
    private WorldView topWorldView;
    private WorldView boatWorldView;
    private FakeRenderer fakeRenderer;

    private static final class TestEntry {
        final WorldView wv;
        final WorldPoint point;
        CachedMarker marker;
        float opacity;

        TestEntry(WorldView wv, WorldPoint point, CachedMarker marker, float opacity) {
            this.wv = wv;
            this.point = point;
            this.marker = marker;
            this.opacity = opacity;
        }
    }

    private static final class FakeRenderer {
        final String name;
        final List<String> parts;
        final int maxTiles;
        boolean respond = true;
        int applied = 0;
        int tilesMessagesReceived = 0;
        List<Map<String, Object>> lastTiles = new ArrayList<>();

        FakeRenderer(String name, List<String> parts, int maxTiles) {
            this.name = name;
            this.parts = parts;
            this.maxTiles = maxTiles;
        }

        @Subscribe
        @SuppressWarnings("unchecked")
        public void onPluginMessage(PluginMessage event) {
            if (!TileRenderers.NAMESPACE.equals(event.getNamespace())) {
                return;
            }
            Map<String, Object> data = event.getData();
            if (TileRenderers.FIND_EVENT.equals(event.getName()) && respond) {
                Map<String, Object> reply = new HashMap<>();
                reply.put("name", name);
                reply.put("parts", parts);
                reply.put("maxTiles", maxTiles);
                reply.put("applied", applied);
                ((List<Object>) data.get("renderers")).add(reply);
            } else if (TileRenderers.TILES_EVENT.equals(event.getName()) && name.equals(data.get("renderer"))) {
                applied = ((Number) data.get("sequence")).intValue();
                tilesMessagesReceived++;
                lastTiles = (List<Map<String, Object>>) data.get("tiles");
            }
        }
    }

    @Before
    public void setUp() {
        eventBus = new EventBus();
        topWorldView = worldViewProxy(true, BASE_X, BASE_Y, SCENE_SIZE, () -> activePlane);
        boatWorldView = worldViewProxy(false, 0, 0, SCENE_SIZE, () -> 0);

        Player player = (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> {
                    if ("getWorldLocation".equals(method.getName())) {
                        return playerLocation;
                    }
                    if ("getWorldView".equals(method.getName())) {
                        return topWorldView;
                    }
                    return defaultValue(method.getReturnType());
                });

        Client client = (Client) Proxy.newProxyInstance(
                Client.class.getClassLoader(),
                new Class<?>[]{Client.class},
                (proxy, method, args) -> {
                    if ("getLocalPlayer".equals(method.getName())) {
                        return player;
                    }
                    if ("getTopLevelWorldView".equals(method.getName())) {
                        return topWorldView;
                    }
                    return defaultValue(method.getReturnType());
                });

        GroundMarkerVariablesConfig config = (GroundMarkerVariablesConfig) Proxy.newProxyInstance(
                GroundMarkerVariablesConfig.class.getClassLoader(),
                new Class<?>[]{GroundMarkerVariablesConfig.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "otherPluginsDrawTiles":
                            return enabled;
                        case "fillOpacity":
                            return fillOpacity;
                        case "markerColor":
                            return defaultColor;
                        case "borderWidth":
                            return defaultWidth;
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });

        RenderedTiles renderedTiles = new RenderedTiles() {
            @Override
            public void forEachShown(Instant now, Shown shown) {
                for (TestEntry entry : shownEntries) {
                    shown.draw(entry.wv, entry.point, entry.marker, entry.opacity);
                }
            }
        };

        MarkerCulling culling = new MarkerCulling(client);
        tileRenderers = new TileRenderers(client, eventBus, config, renderedTiles, culling);
        tileRenderers.startUp();

        fakeRenderer = new FakeRenderer("hd-world-markers", List.of("outline", "fill"), 1000);
        eventBus.register(fakeRenderer);
    }

    @Test
    public void sendsResolvedTilesAndSkipsUnchangedFrames() throws Exception {
        WorldPoint pt = new WorldPoint(3221, 3222, 0);
        MetaState meta = new MetaState();
        meta.setTileColor(Color.CYAN);
        meta.setTileOpacity(0.5f);
        meta.setBorderWidth(3.5f);
        shownEntries.add(new TestEntry(topWorldView, pt, cachedMarker(pt, Color.RED, meta), 1f));

        Instant now = Instant.now();
        tileRenderers.sync(now);

        assertEquals(1, fakeRenderer.tilesMessagesReceived);
        assertEquals(1, fakeRenderer.lastTiles.size());
        Map<String, Object> sent = fakeRenderer.lastTiles.get(0);
        assertEquals(pt, sent.get("point"));
        assertEquals(new Color(0, 255, 255, 128), sent.get("color"));
        assertEquals(new Color(0, 0, 0, 50), sent.get("fill"));
        assertEquals(3.5f, (Float) sent.get("width"), 0.001f);
        assertEquals(TileRenderers.OUTLINE | TileRenderers.FILL, tileRenderers.claim(topWorldView, pt));

        tileRenderers.sync(now);
        assertEquals(1, fakeRenderer.tilesMessagesReceived);
    }

    @Test
    public void resendsWhenTileAppearanceChanges() throws Exception {
        WorldPoint pt = new WorldPoint(3221, 3222, 0);
        MetaState meta = new MetaState();
        TestEntry entry = new TestEntry(topWorldView, pt, cachedMarker(pt, Color.RED, meta), 1f);
        shownEntries.add(entry);

        Instant now = Instant.now();
        tileRenderers.sync(now);
        assertEquals(1, fakeRenderer.tilesMessagesReceived);

        meta.setBorderWidth(4.0f);
        tileRenderers.sync(now);
        assertEquals(2, fakeRenderer.tilesMessagesReceived);
        assertEquals(4.0f, (Float) fakeRenderer.lastTiles.get(0).get("width"), 0.001f);

        fillOpacity = 90;
        tileRenderers.sync(now);
        assertEquals(3, fakeRenderer.tilesMessagesReceived);
        assertEquals(new Color(0, 0, 0, 90), fakeRenderer.lastTiles.get(0).get("fill"));
    }

    @Test
    public void capsToNearestMaxTilesAndUpdatesAsPlayerMoves() throws Exception {
        eventBus.unregister(fakeRenderer);
        fakeRenderer = new FakeRenderer("hd-world-markers", List.of("outline"), 2);
        eventBus.register(fakeRenderer);

        WorldPoint p1 = new WorldPoint(3220, 3221, 0);
        WorldPoint p2 = new WorldPoint(3220, 3222, 0);
        WorldPoint p3 = new WorldPoint(3220, 3230, 0);
        WorldPoint p4 = new WorldPoint(3220, 3231, 0);
        for (WorldPoint p : List.of(p1, p2, p3, p4)) {
            shownEntries.add(new TestEntry(topWorldView, p, cachedMarker(p, Color.GREEN, new MetaState()), 1f));
        }

        Instant now = Instant.now();
        tileRenderers.sync(now);
        assertEquals(2, fakeRenderer.lastTiles.size());
        assertEquals(TileRenderers.OUTLINE, tileRenderers.claim(topWorldView, p1));
        assertEquals(TileRenderers.OUTLINE, tileRenderers.claim(topWorldView, p2));
        assertEquals(0, tileRenderers.claim(topWorldView, p3));
        assertEquals(0, tileRenderers.claim(topWorldView, p4));

        playerLocation = new WorldPoint(3220, 3232, 0);
        tileRenderers.sync(now);
        assertEquals(2, fakeRenderer.tilesMessagesReceived);
        assertEquals(0, tileRenderers.claim(topWorldView, p1));
        assertEquals(0, tileRenderers.claim(topWorldView, p2));
        assertEquals(TileRenderers.OUTLINE, tileRenderers.claim(topWorldView, p3));
        assertEquals(TileRenderers.OUTLINE, tileRenderers.claim(topWorldView, p4));
    }

    @Test
    public void filtersOutFadingOtherPlaneAndNonTopLevelTiles() throws Exception {
        WorldPoint fading = new WorldPoint(3221, 3221, 0);
        WorldPoint otherPlane = new WorldPoint(3222, 3222, 1);
        WorldPoint boat = new WorldPoint(10, 10, 0);
        WorldPoint valid = new WorldPoint(3223, 3223, 0);

        shownEntries.add(new TestEntry(topWorldView, fading, cachedMarker(fading, Color.RED, new MetaState()), 0.5f));
        shownEntries.add(new TestEntry(topWorldView, otherPlane, cachedMarker(otherPlane, Color.RED, new MetaState()), 1f));
        shownEntries.add(new TestEntry(boatWorldView, boat, cachedMarker(boat, Color.RED, new MetaState()), 1f));
        shownEntries.add(new TestEntry(topWorldView, valid, cachedMarker(valid, Color.RED, new MetaState()), 1f));

        tileRenderers.sync(Instant.now());
        assertEquals(1, fakeRenderer.lastTiles.size());
        assertEquals(valid, fakeRenderer.lastTiles.get(0).get("point"));
        assertEquals(0, tileRenderers.claim(topWorldView, fading));
        assertEquals(0, tileRenderers.claim(topWorldView, otherPlane));
        assertEquals(0, tileRenderers.claim(boatWorldView, boat));
        assertEquals(TileRenderers.OUTLINE | TileRenderers.FILL, tileRenderers.claim(topWorldView, valid));
    }

    @Test
    public void resendsWhenAppliedSequenceDiffersOrAfterHop() throws Exception {
        WorldPoint pt = new WorldPoint(3221, 3222, 0);
        shownEntries.add(new TestEntry(topWorldView, pt, cachedMarker(pt, Color.RED, new MetaState()), 1f));

        Instant now = Instant.now();
        tileRenderers.sync(now);
        assertEquals(1, fakeRenderer.tilesMessagesReceived);

        // Simulate renderer restarting and reporting applied=0 on next PluginChanged re-check.
        fakeRenderer.applied = 0;
        tileRenderers.onPluginChanged(new PluginChanged(null, true));
        tileRenderers.sync(now);
        assertEquals(2, fakeRenderer.tilesMessagesReceived);

        GameStateChanged hopping = new GameStateChanged();
        hopping.setGameState(GameState.HOPPING);
        tileRenderers.onGameStateChanged(hopping);
        tileRenderers.sync(now);
        assertEquals(3, fakeRenderer.tilesMessagesReceived);

        tileRenderers.onProfileChanged(new ProfileChanged());
        tileRenderers.sync(now);
        assertEquals(4, fakeRenderer.tilesMessagesReceived);
    }

    @Test
    public void retractsClaimsWhenDisabledOrShutDown() throws Exception {
        WorldPoint pt = new WorldPoint(3221, 3222, 0);
        shownEntries.add(new TestEntry(topWorldView, pt, cachedMarker(pt, Color.RED, new MetaState()), 1f));

        Instant now = Instant.now();
        tileRenderers.sync(now);
        assertEquals(TileRenderers.OUTLINE | TileRenderers.FILL, tileRenderers.claim(topWorldView, pt));

        enabled = false;
        tileRenderers.sync(now);
        assertEquals(0, tileRenderers.claim(topWorldView, pt));
        assertTrue(fakeRenderer.lastTiles.isEmpty());

        enabled = true;
        tileRenderers.sync(now);
        assertEquals(TileRenderers.OUTLINE | TileRenderers.FILL, tileRenderers.claim(topWorldView, pt));

        tileRenderers.shutDown();
        assertEquals(0, tileRenderers.claim(topWorldView, pt));
        assertTrue(fakeRenderer.lastTiles.isEmpty());
    }

    private static CachedMarker cachedMarker(WorldPoint pt, Color color, MetaState metaState) throws Exception {
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Unsafe unsafe = (Unsafe) f.get(null);
        CachedMarker marker = (CachedMarker) unsafe.allocateInstance(CachedMarker.class);

        GroundMarkerPointData source = new GroundMarkerPointData(
                pt.getRegionID(), pt.getRegionX(), pt.getRegionY(), pt.getPlane(), color, null);
        setField(CachedMarker.class, marker, "source", source);
        setField(CachedMarker.class, marker, "metaState", metaState);
        return marker;
    }

    private static void setField(Class<?> cls, Object target, String name, Object value) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static WorldView worldViewProxy(boolean topLevel, int baseX, int baseY, int size, java.util.function.IntSupplier plane) {
        return (WorldView) Proxy.newProxyInstance(
                WorldView.class.getClassLoader(),
                new Class<?>[]{WorldView.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "isTopLevel":
                            return topLevel;
                        case "getBaseX":
                            return baseX;
                        case "getBaseY":
                            return baseY;
                        case "getSizeX":
                        case "getSizeY":
                            return size;
                        case "getPlane":
                            return plane.getAsInt();
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        return 0;
    }
}
