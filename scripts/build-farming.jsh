// Prints farming.json for {farming}, from RuneLite's Time Tracking farming data (runelite/runelite, BSD 2-Clause), read
// by reflection since it's package-private. With the RuneLite client, runelite-api, guava and gson jars:
//   jshell -q --class-path <jars, : separated> scripts/build-farming.jsh > src/main/resources/com/groundmarkervariables/variables/support/farming.json
// "types": each patch kind's varbit values, comma separated by value: "" unknown, "E" empty (weeds, raked, a bin filling),
// else "<growth ticks left>/<minutes a tick>/<crop's item id>", as Time Tracking predicts it ("0/0/..": done), then "/D"
// if diseased or "/X" if dead (both done too: waiting on you). "patches": [farm, patch, kind, Time Tracking's key].
import java.lang.reflect.*;
import java.util.*;
import com.google.gson.*;

String P = "net.runelite.client.plugins.timetracking.farming.";

Object call(Object target, String method) throws Exception {
    Class<?> type = target.getClass();
    while (type != null) {
        try {
            Method found = type.getDeclaredMethod(method);
            found.setAccessible(true);
            return found.invoke(target);
        } catch (NoSuchMethodException e) {
            type = type.getSuperclass();
        }
    }
    throw new NoSuchMethodException(method);
}

// Time Tracking's own names where it has them, else these.
Map<String, String> NAMES = Map.of("ALLOTMENT", "Allotments", "HERB", "Herbs", "FLOWER", "Flowers", "BUSH", "Bushes",
    "FRUIT_TREE", "Fruit Trees", "TREE", "Trees", "HOPS", "Hops", "GRAPES", "Grapes", "MUSHROOM", "Mushroom", "HESPORI", "Hespori");

String kind(Enum<?> implementation) throws Exception {
    String name = (String) call(implementation, "getName");
    if (name.isEmpty()) {
        name = NAMES.getOrDefault(implementation.name(), implementation.name().charAt(0) + implementation.name().substring(1).toLowerCase());
    }
    return name.endsWith("Bin") ? name + "s" : name;
}

String code(Enum<?> implementation, int value) throws Exception {
    Method forValue = Class.forName(P + "PatchImplementation").getDeclaredMethod("forVarbitValue", int.class);
    forValue.setAccessible(true);
    Object state = forValue.invoke(implementation, value);
    if (state == null) {
        return "";
    }
    Enum<?> produce = (Enum<?>) call(state, "getProduce");
    if ((int) call(produce, "getItemID") < 0) {
        return "";
    }
    String crop = ((Enum<?>) call(state, "getCropState")).name();
    if (produce.name().equals("WEEDS") || produce.name().equals("SCARECROW") || crop.equals("EMPTY") || crop.equals("FILLING")) {
        return "E";
    }
    int rate = (int) call(state, "getTickRate");
    int left = rate > 0 ? (int) call(state, "getStages") - 1 - (int) call(state, "getStage") : 0;
    return left + "/" + rate + "/" + call(produce, "getItemID") + (crop.equals("DISEASED") ? "/D" : crop.equals("DEAD") ? "/X" : "");
}

Constructor<?> make = Class.forName(P + "FarmingWorld").getDeclaredConstructor();
make.setAccessible(true);
Object world = make.newInstance();
Field regionsField = world.getClass().getDeclaredField("regions");
regionsField.setAccessible(true);
Collection<?> regions = ((com.google.common.collect.Multimap<?, ?>) regionsField.get(world)).values();

JsonObject out = new JsonObject();
out.addProperty("source", "From RuneLite's Time Tracking plugin (runelite/runelite, BSD 2-Clause), by scripts/build-farming.jsh");
JsonObject types = new JsonObject();
JsonArray patches = new JsonArray();
Set<String> seen = new HashSet<>();
// A region may be listed under several region ids: each once, by name.
Set<Object> unique = Collections.newSetFromMap(new IdentityHashMap<>());
unique.addAll(regions);
List<Object> sorted = new ArrayList<>(unique);
sorted.sort(Comparator.comparing(region -> region.toString()));
for (Object region : sorted) {
    for (Object patch : (Object[]) call(region, "getPatches")) {
        Enum<?> implementation = (Enum<?>) call(patch, "getImplementation");
        String key = call(region, "getRegionID") + "." + call(patch, "getVarbit");
        if (!seen.add(key)) {
            continue;
        }
        String kind = kind(implementation);
        if (!types.has(kind)) {
            List<String> codes = new ArrayList<>();
            for (int value = 0; value < 256; value++) {
                codes.add(code(implementation, value));
            }
            while (codes.get(codes.size() - 1).isEmpty()) {
                codes.remove(codes.size() - 1);
            }
            types.addProperty(kind, String.join(",", codes));
        }
        JsonArray entry = new JsonArray();
        entry.add((String) call(region, "getName"));
        entry.add((String) call(patch, "getName"));
        entry.add(kind);
        entry.add(key);
        patches.add(entry);
    }
}
out.add("types", types);
out.add("patches", patches);
System.out.println(new GsonBuilder().setPrettyPrinting().create().toJson(out));
/exit
