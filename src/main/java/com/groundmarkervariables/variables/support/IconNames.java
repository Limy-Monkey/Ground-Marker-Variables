package com.groundmarkervariables.variables.support;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.groundmarkervariables.chatbox.ChatboxWidgets;
import com.groundmarkervariables.variables.label.SpellVariables;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.EnumID;
import net.runelite.api.IndexDataBase;
import net.runelite.api.Item;
import net.runelite.api.ItemComposition;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.gameval.DBTableID;
import net.runelite.api.gameval.InventoryID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.util.Text;

// <npc=Name[,head]> / <item=Name[@N%]> / <sprite=Name[@N%]>: names typed in a label, turned into the overlay's ID
// tags when the label is saved. A name matches any case, and apostrophes are ignored. NPCs and items: nearby NPCs and
// held items win, then the lowest ID. Sprites: "Name (Category)", from the game's prayers, skills, spells and bosses,
// then sprite-names.json. No names are kept: each search reads them again (see matches() and scan()).
@Slf4j
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class IconNames {
    public enum Kind {
        NPC("npc", "(,head)?"),
        ITEM("item", "(@\\d{1,3}%)?"),
        SPRITE("sprite", "(@\\d{1,3}%)?");

        public final String tag;
        private final Pattern pattern;
        // The tag with an ID, for collapse().
        private final Pattern idPattern;

        Kind(String tag, String suffix) {
            this.tag = tag;
            this.pattern = Pattern.compile("<" + tag + "=(" + NAME_CHARS + "*[^<>{}=,@\\d\\s]" + NAME_CHARS + "*)" + suffix + ">",
                Pattern.CASE_INSENSITIVE);
            this.idPattern = Pattern.compile("<" + tag + "=(\\d{1,9})" + suffix + ">", Pattern.CASE_INSENSITIVE);
        }
    }

    // Characters a name can't hold: they'd end or break the tag.
    private static final String NAME_CHARS = "[^<>{}=,@]";
    // Config archive groups holding every NPC / item definition.
    private static final int NPC_GROUP = 9;
    private static final int ITEM_GROUP = 10;
    // known's while a name is being looked up, and when no definition has it.
    private static final int LOOKING = -2;
    private static final int NONE = -1;

    // A prayer object's (see sprites()) name, prayer-book icon, and the prayer it leads to (e.g. Eagle Eye to Deadeye).
    private static final int PRAYER_NAME = 1752;
    private static final int PRAYER_ICON = 1757;
    private static final int PRAYER_NEXT = 1760;

    // head: an NPC's chathead; an item's Grand Exchange tradeability.
    interface Visit {
        void accept(int id, String name, boolean head);
    }

    private final Client client;
    private final ClientThread clientThread;
    private final SpellVariables spellVariables;
    private final ScheduledExecutorService executor;

    // The latest item / NPC search read in the background (see matches()): what it's for (kind and loose text) and its
    // names; the one wanted next, while one waits to be read; and the editor's redraw.
    private volatile Map.Entry<Kind, String> lastFor;
    private volatile Map<String, Integer> last = Map.of();
    private volatile Map.Entry<Kind, String> wanted;
    private final AtomicBoolean waiting = new AtomicBoolean();
    private volatile Runnable searched = () -> {};
    // By kind and loose() name ("ITEM:abyssal whip"), for the session: names' IDs looked up in the background (see id()),
    // LOOKING until done, NONE if no definition has the name.
    private final Map<String, Integer> known = new ConcurrentHashMap<>();
    // loose() names of nearby NPCs / held items, ranked first by matches().
    private volatile Set<String> nearbyNpcs = Set.of();
    private volatile Set<String> heldItems = Set.of();
    // See bossSprite(). Client thread only.
    private Map<String, Integer> bossSprites;
    // sprite-names.json's text, parsed each time it's read (see jsonSprites()): the bundled copy until updateSprites()
    // replaces it.
    private volatile String spriteText = bundledSprites();

    // A newer sprite-names.json (see LatestData), if it parses.
    public void updateSprites(String json) {
        new JsonParser().parse(json).getAsJsonObject();
        spriteText = json;
    }

    // Searches listed first after a bare "<sprite=", each with its sprite: every sprite name ends in its "(Category)".
    public Map<String, Integer> spriteCategories() {
        return jsonSprites("categories");
    }

    // Client thread. Takes note of nearby NPCs and held items for matches().
    public void refreshNearby() {
        Set<String> npcNames = new HashSet<>();
        for (NPC npc : client.getTopLevelWorldView().npcs()) {
            NPCComposition shown = npc.getTransformedComposition();
            String name = shown == null ? null : clean(shown.getName());
            if (name != null) {
                npcNames.add(loose(name));
            }
        }

        Set<String> itemNames = new HashSet<>();
        for (Item item : heldItems()) {
            String name = itemName(item.getId());
            if (name != null) {
                itemNames.add(loose(name));
            }
        }

        nearbyNpcs = npcNames;
        heldItems = itemNames;
    }

    // Any case, trimmed, without apostrophes: how names are matched.
    public static String loose(String name) {
        return name.trim().toLowerCase(Locale.ROOT).replace("'", "");
    }

    // Whether the NPC named name has a chathead. Reads every definition (see id()).
    public boolean hasHead(String name) {
        Integer id = id(Kind.NPC, name);
        return id != null && hasHead(id);
    }

    // Whether NPC id has a chathead model, from its definition in the cache (any thread).
    public boolean hasHead(int id) {
        byte[] data = client.getIndexConfig().loadData(NPC_GROUP, id);
        boolean[] head = new boolean[1];
        if (data != null) {
            CacheNames.read(true, id, data, (npc, name, has) -> head[0] = has);
        }
        return head[0];
    }

    // Client thread. The worn or inventory item named name (any case, ignoring apostrophes), or null: for labels drawn
    // each tick, which mustn't read every definition.
    @Nullable
    public Integer held(String name) {
        for (Item item : heldItems()) {
            String held = itemName(item.getId());
            if (held != null && loose(held).equals(loose(name))) {
                return item.getId();
            }
        }
        return null;
    }

    // Client thread. A boss's hiscores icon by the names {kc} uses, which differ from the hiscores table's ("Gauntlet"
    // for "The Gauntlet", "Obor" for "Obor chests opened", ...); null if none.
    @Nullable
    public Integer bossSprite(String name) {
        if (bossSprites == null) {
            bossSprites = loadBossSprites();
        }
        return bossSprites.get(bossKey(name));
    }

    // Each row by its whole name; one with a colon also by the part before it, unless a row has that name already.
    private Map<String, Integer> loadBossSprites() {
        Map<String, Integer> sprites = new HashMap<>();
        Map<String, Integer> beforeColon = new HashMap<>();
        tableRows(DBTableID.HiscoresBossesInfo.ID, DBTableID.HiscoresBossesInfo.COL_BOSSNAME, DBTableID.HiscoresBossesInfo.COL_BOSSICON,
            (name, icon) -> {
                sprites.putIfAbsent(bossKey(name), icon);
                int colon = name.indexOf(':');
                if (colon > 0) {
                    beforeColon.putIfAbsent(bossKey(name.substring(0, colon)), icon);
                }
            });
        beforeColon.forEach(sprites::putIfAbsent);
        return sprites;
    }

    // Lowercase, without a leading "The ", colons, or a trailing "chest(s) (opened)".
    private static String bossKey(String name) {
        String key = Text.removeTags(name).toLowerCase(Locale.ROOT).trim();
        if (key.startsWith("the ")) {
            key = key.substring(4);
        }
        return key.replace(":", "").replaceAll("\\s+chests?(\\s+opened)?$", "").replaceAll("\\s+", " ").trim();
    }

    // Every name starting with partial (all of them if it's empty): an exact match, then nearby NPCs / held items, then the
    // rest shortest first; then names only containing it, shortest first. Each with its ID (see search()). On the client
    // thread, an item / NPC search isn't read there: the latest one for kind is given (whoever asked filters it again),
    // and a new one, if partial changed, is read in the background, then the editor redraws (see onSearched()). Elsewhere,
    // and for sprites, read now (sprites only on the client thread).
    public Map<String, Integer> matches(Kind kind, String partial) {
        if (kind == Kind.SPRITE || !client.isClientThread()) {
            return search(kind, partial);
        }
        Map.Entry<Kind, String> asked = Map.entry(kind, loose(partial));
        Map.Entry<Kind, String> read = lastFor;
        if (!asked.equals(read)) {
            wanted = asked;
            if (waiting.compareAndSet(false, true)) {
                executor.execute(this::searchWanted);
            }
        }
        return read != null && read.getKey() == kind ? last : Map.of();
    }

    // The editor closed: its latest search's names freed.
    public void forget() {
        lastFor = null;
        last = Map.of();
    }

    // The editor's redraw, once a search read in the background is ready (see matches()).
    public void onSearched(Runnable redraw) {
        searched = redraw;
    }

    // The latest search matches() wanted, read off the client thread.
    private void searchWanted() {
        waiting.set(false);
        Map.Entry<Kind, String> asked = wanted;
        last = search(asked.getKey(), asked.getValue());
        lastFor = asked;
        clientThread.invoke(searched);
    }

    // As matches(), every definition read now; sprites only on the client thread, elsewhere none.
    private Map<String, Integer> search(Kind kind, String partial) {
        if (kind == Kind.SPRITE && !client.isClientThread()) {
            return Map.of();
        }
        String lower = loose(partial);
        Map<String, String> names = new HashMap<>();
        Map<String, Integer> ids = new HashMap<>();
        // Per name, the lowest ID, a GE-tradeable item's first (not e.g. a beta copy); a sprite's, the first.
        Set<String> tradeable = new HashSet<>();
        scan(kind, (id, name, head) -> {
            String key = loose(name);
            Integer kept = ids.get(key);
            boolean ge = kind == Kind.ITEM && head;
            if ((key.startsWith(lower) || ChatboxWidgets.hasWords(key, lower))
                && (kept == null || kind != Kind.SPRITE && (ge != tradeable.contains(key) ? ge : id < kept))) {
                names.putIfAbsent(key, name);
                ids.put(key, id);
                if (ge) {
                    tradeable.add(key);
                }
            }
        });

        Set<String> preferred = kind == Kind.NPC ? nearbyNpcs : kind == Kind.ITEM ? heldItems : Set.of();
        List<String> exact = new ArrayList<>();
        List<String> nearby = new ArrayList<>();
        List<String> rest = new ArrayList<>();
        List<String> contained = new ArrayList<>();
        names.values().stream().sorted(Comparator.comparingInt(String::length).thenComparing(String.CASE_INSENSITIVE_ORDER)).forEach(name -> {
            String key = loose(name);
            (key.equals(lower) ? exact : !key.startsWith(lower) ? contained : preferred.contains(key) ? nearby : rest).add(name);
        });
        Map<String, Integer> ranked = new LinkedHashMap<>();
        for (List<String> part : List.of(exact, nearby, rest, contained)) {
            part.forEach(name -> ranked.put(name, ids.get(loose(name))));
        }
        return ranked;
    }

    // Every named NPC / item / sprite, read now; for an NPC, whether it has a chathead model. Items and NPCs from the cache's
    // raw definitions (see CacheNames), on any thread; sprites on the client thread.
    private void scan(Kind kind, Visit visit) {
        if (kind == Kind.SPRITE) {
            sprites(visit);
            return;
        }
        IndexDataBase config = client.getIndexConfig();
        int group = kind == Kind.NPC ? NPC_GROUP : ITEM_GROUP;
        int[] ids = config.getFileIds(group);
        Visit cleaned = (id, name, head) -> {
            String clean = clean(name);
            if (clean != null) {
                visit.accept(id, clean, head);
            }
        };
        for (int id : ids == null ? new int[0] : ids) {
            byte[] data = config.loadData(group, id);
            if (data != null) {
                CacheNames.read(kind == Kind.NPC, id, data, cleaned);
            }
        }
    }

    // Client thread. expand() reversed, for showing a label in the editor: "<item=4151@50%>" -> "<item=Abyssal whip@50%>".
    // IDs without a name are left as-is.
    public String collapse(String label) {
        if (label == null || label.indexOf('<') < 0) {
            return label;
        }

        for (Kind kind : Kind.values()) {
            Matcher matcher = kind.idPattern.matcher(label);
            StringBuilder sb = new StringBuilder();
            while (matcher.find()) {
                String name = name(kind, Integer.parseInt(matcher.group(1)));
                String tag = name == null ? matcher.group() : "<" + kind.tag + "=" + name + (matcher.group(2) == null ? "" : matcher.group(2)) + ">";
                matcher.appendReplacement(sb, Matcher.quoteReplacement(tag));
            }
            matcher.appendTail(sb);
            label = sb.toString();
        }
        return label;
    }

    // Client thread. An NPC's, item's or sprite's name by ID (a sprite's shortest), or null.
    @Nullable
    private String name(Kind kind, int id) {
        if (kind != Kind.SPRITE) {
            return kind == Kind.NPC ? npcName(id) : itemName(id);
        }
        String[] shortest = new String[1];
        sprites((sprite, name, head) -> {
            if (sprite == id && (shortest[0] == null || name.length() < shortest[0].length())) {
                shortest[0] = name;
            }
        });
        return shortest[0];
    }

    // Client thread. "<npc=Verzik Vitur>" -> "<npc=8369>", "<item=Abyssal whip@50%>" -> "<item=4151@50%>",
    // "<sprite=Piety (Prayer)>" -> "<sprite=946>". Unknown names are left as-is.
    public String expand(String label) {
        if (label == null || label.indexOf('<') < 0) {
            return label;
        }

        for (Kind kind : Kind.values()) {
            label = replace(label, kind);
        }
        return label;
    }

    private String replace(String label, Kind kind) {
        Matcher matcher = kind.pattern.matcher(label);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            Integer id = id(kind, matcher.group(1).trim());
            String suffix = matcher.group(2) == null ? "" : matcher.group(2).toLowerCase(Locale.ROOT);
            String replacement = id == null ? matcher.group() : "<" + kind.tag + "=" + id + suffix + ">";
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    // Client thread. name's ID: a nearby NPC's / held item's, else known's; one not known yet is looked up in the background
    // (see ready()), null until then. A sprite's is read now.
    @Nullable
    public Integer id(Kind kind, String name) {
        if (kind == Kind.NPC) {
            for (NPC nearby : client.getTopLevelWorldView().npcs()) {
                NPCComposition shown = nearby.getTransformedComposition();
                if (shown != null && name.equalsIgnoreCase(clean(shown.getName()))) {
                    return shown.getId();
                }
            }
        }
        Integer held = kind == Kind.ITEM ? held(name) : null;
        if (held != null || kind == Kind.SPRITE) {
            return held != null ? held : exact(kind, name);
        }
        String key = kind + ":" + loose(name);
        if (known.putIfAbsent(key, LOOKING) == null) {
            executor.execute(() -> known.put(key, Objects.requireNonNullElse(exact(kind, name), NONE)));
        }
        int id = known.get(key);
        return id < 0 ? null : id;
    }

    // Whether none of label's <npc=Name> / <item=Name> are still being looked up (see id()).
    public boolean ready(String label) {
        return tags(label).noneMatch(key -> known.get(key) == LOOKING);
    }

    // Off the client thread: each of label's <npc=Name> / <item=Name> looked up (see known), then then; so expand(), on the
    // client thread, needn't wait for any (e.g. saving).
    public void whenKnown(String label, Runnable then) {
        executor.execute(() -> {
            tags(label).forEach(key -> known.put(key, Objects.requireNonNullElse(exact(Kind.valueOf(key.split(":", 2)[0]),
                key.split(":", 2)[1]), NONE)));
            then.run();
        });
    }

    // label's <npc=Name> / <item=Name>, as known's keys.
    private Stream<String> tags(@Nullable String label) {
        return Stream.of(Kind.NPC, Kind.ITEM).flatMap(kind -> kind.pattern.matcher(label == null ? "" : label).results()
            .map(tag -> kind + ":" + loose(tag.group(1))));
    }

    // name's exact match (any case, ignoring apostrophes) among every definition, read now; any thread but a sprite's.
    @Nullable
    private Integer exact(Kind kind, String name) {
        Map.Entry<String, Integer> first = search(kind, name).entrySet().stream().findFirst().orElse(null);
        return first != null && loose(first.getKey()).equals(loose(name)) ? first.getValue() : null;
    }

    private List<Item> heldItems() {
        List<Item> held = new ArrayList<>();
        for (int id : new int[]{InventoryID.INV, InventoryID.WORN}) {
            ItemContainer container = client.getItemContainer(id);
            if (container != null) {
                for (Item item : container.getItems()) {
                    if (item.getId() >= 0) {
                        held.add(item);
                    }
                }
            }
        }
        return held;
    }

    // Prayers, skills, spells, bosses from the game, then sprite-names.json; each named "Name (Category)", e.g.
    // "Wind Surge (Spell)". The first to take a name keeps it (see search()).
    private void sprites(Visit visit) {
        try {
            // The prayer book's prayers, then those they lead to (Deadeye, Mystic Vigour, Zeal).
            List<Integer> prayers = new ArrayList<>();
            for (int prayer : client.getEnum(EnumID.PRAYERS_NORMAL).getIntVals()) {
                prayers.add(prayer);
            }
            for (int i = 0; i < prayers.size(); i++) {
                ItemComposition prayer = client.getItemDefinition(prayers.get(i));
                addSprite(visit, prayer.getStringValue(PRAYER_NAME) + " (Prayer)", prayer.getIntValue(PRAYER_ICON));
                int next = prayer.getIntValue(PRAYER_NEXT);
                if (next > 0 && !prayers.contains(next)) {
                    prayers.add(next);
                }
            }
            spellVariables.forEachSpellSprite((name, sprite) -> addSprite(visit, name + " (Spell)", sprite));
        } catch (RuntimeException e) {
            log.warn("Couldn't read prayer or spell icons", e);
        }
        tableRows(DBTableID.HiscoresSkillInfo.ID, DBTableID.HiscoresSkillInfo.COL_SKILLNAME, DBTableID.HiscoresSkillInfo.COL_SKILLICON,
            (name, icon) -> addSprite(visit, name + " (Skill)", icon));
        tableRows(DBTableID.HiscoresBossesInfo.ID, DBTableID.HiscoresBossesInfo.COL_BOSSNAME, DBTableID.HiscoresBossesInfo.COL_BOSSICON,
            (name, icon) -> addSprite(visit, name + " (Hiscore)", icon));
        jsonSprites("sprites").forEach((name, id) -> addSprite(visit, name, id));
    }

    // The bundled sprite-names.json's text; empty if unreadable.
    private static String bundledSprites() {
        try (InputStream in = IconNames.class.getResourceAsStream("sprite-names.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Couldn't load sprite names", e);
            return "{}";
        }
    }

    // A name -> sprite ID map from sprite-names.json, in order: "sprites", RuneLite's SpriteID constants as "Name
    // (Category)", or "categories". Empty if missing.
    private Map<String, Integer> jsonSprites(String key) {
        Map<String, Integer> sprites = new LinkedHashMap<>();
        JsonObject section = new JsonParser().parse(spriteText).getAsJsonObject().getAsJsonObject(key);
        if (section != null) {
            for (Map.Entry<String, JsonElement> sprite : section.entrySet()) {
                sprites.put(sprite.getKey(), sprite.getValue().getAsInt());
            }
        }
        return sprites;
    }

    // Each of a game table's rows with a name and an icon, e.g. a hiscores skill's or boss's.
    private void tableRows(int table, int nameColumn, int iconColumn, BiConsumer<String, Integer> row) {
        try {
            for (int id : client.getDBTableRows(table)) {
                Object[] name = client.getDBTableField(id, nameColumn, 0);
                Object[] icon = client.getDBTableField(id, iconColumn, 0);
                if (name.length > 0 && icon.length > 0 && name[0] instanceof String && icon[0] instanceof Integer) {
                    row.accept((String) name[0], (Integer) icon[0]);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Couldn't read table {}", table, e);
        }
    }

    private static void addSprite(Visit visit, @Nullable String rawName, int id) {
        String name = clean(rawName);
        if (name != null && id > 0) {
            visit.accept(id, name, false);
        }
    }

    // Only NPCs with a model of their own.
    @Nullable
    private String npcName(int id) {
        NPCComposition npc = client.getNpcDefinition(id);
        return npc == null || npc.getModels() == null ? null : clean(npc.getName());
    }

    // Not noted items or bank placeholders.
    @Nullable
    private String itemName(int id) {
        ItemComposition item = client.getItemDefinition(id);
        return item == null || item.getNote() != -1 || item.getPlaceholderTemplateId() != -1 ? null : clean(item.getName());
    }

    // Null for unnamed definitions and names the tags can't hold.
    @Nullable
    private static String clean(@Nullable String name) {
        if (name == null) {
            return null;
        }
        name = Text.removeTags(name).trim();
        return name.isEmpty() || name.equalsIgnoreCase("null") || !name.matches(NAME_CHARS + "+") ? null : name;
    }
}
