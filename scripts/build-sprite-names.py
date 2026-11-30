#!/usr/bin/env python3
# Prints sprite-names.json with Resource Packs' sprite list (melkypie/resource-packs SpriteOverride, latest master) added:
# each sprite ID we don't have yet, named like ours, "Words (Category)". Existing entries are kept as they are. Disabled,
# locked, hovered, selected and resized variants and pure interface chrome are left out, and "other" sprites only go in
# once OTHER gives them a category; the rest are listed on stderr for review.
#   python3 scripts/build-sprite-names.py > sprite-names.new.json
# then review and replace src/main/resources/com/groundmarkervariables/variables/support/sprite-names.json with it.
# Re-running it adds whatever Resource Packs has added since. Optional local copies:
#   --resource-packs <SpriteOverride.java> --gameval <runelite gameval SpriteID.java>
# --review adds every one, uncategorised "other" sprites as (Other), each name ending " (resource packs)", for checking
# them in game.
#
# The game's own prayer, spell, skill and boss icons aren't from here: IconNames used to read them from the client at
# runtime, and now relies on sprite-names.json having them (first in "sprites", so they win a shared name). To add new
# ones (a new boss, spell or prayer), read them from the decoded game cache, statically, with no client running:
#   - The cache: <RuneLite dir>/jagexcache/oldschool/LIVE/main_file_cache.dat2 and .idx files (read only). It's JS5: an
#     .idx<archive> entry per group (3-byte size, 3-byte first 520-byte sector in .dat2), each group a container (1-byte
#     compression 0 none / 1 bzip2 ("BZh1" prepended) / 2 gzip, then lengths); idx255 group 2 is archive 2's reference
#     table (group and file ids), and a group of several files ends in a chunk table of file sizes.
#   - Archive 2 (config) groups: 8 enums (opcode 5 / 6: a short count of int keys and string / int values), 10 items
#     (read as CacheNames does; their params are opcode 249: a count, then per param a type, a 24-bit key, then a string if
#     the type is 1, a long if 2, else an int), 38 DB rows (opcode 3: per column until 255, a count of type ids (short
#     smarts, 36 = string, else int) then a short smart count of values; opcode 4: the row's table id, a var int).
#   - Prayers: enum 4956 (EnumID.PRAYERS_NORMAL) lists prayer items; each one's params 1752 name, 1757 icon, and 1760 the
#     prayer it leads to (follow those too): "<name> (Prayer)".
#   - Spells: enum 1981 (EnumID.SPELLBOOKS) lists one enum per spellbook, each listing spell items; params 601 name
#     (ParamID.SPELL_NAME) and 597 icon: "<name> (Spell)".
#   - Hiscores: DB table 79 (DBTableID.HiscoresSkillInfo), column 0 name and 2 icon: "<name> (Skill)"; table 81
#     (HiscoresBossesInfo), column 0 name and 1 icon: "<name> (Hiscore)".
# Add any name missing from sprite-names.json, or listed with another ID, at the top of "sprites". Names keep the game's
# own text, e.g. "Obor chests opened (Hiscore)", as IconNames' clean() would; ones it rejects (tags, "null", <>{}=,@) skip.
import argparse
import json
import os
import re
import sys
import urllib.request

RESOURCE_PACKS = "https://raw.githubusercontent.com/melkypie/resource-packs/master/src/main/java/melky/resourcepacks/model/SpriteOverride.java"
GAMEVAL = "https://raw.githubusercontent.com/runelite/runelite/master/runelite-api/src/main/java/net/runelite/api/gameval/SpriteID.java"
OURS = os.path.join(os.path.dirname(__file__), "..", "src", "main", "resources", "com", "groundmarkervariables", "variables", "support",
    "sprite-names.json")
CREDIT = "Resource Packs' SpriteOverride (melkypie/resource-packs), Copyright (c) 2020, Melky (BSD 2-Clause)"

# Folder -> our category; folders not here are left out (interface chrome).
CATEGORIES = {
    "tab": "Tab", "skill": "Skill", "prayer": "Prayer", "emote": "Emote", "equipment": "Equipment", "bank": "Bank",
    "combat": "Combat", "stats": "Stats", "hitsplat": "Hitsplat", "ge": "Ge", "quests_tab": "Quests",
    "normal_spell": "Spell", "ancient_spell": "Spell", "lunar_spell": "Spell", "arceuus_spell": "Spell",
    "clans_tab": "Clan", "sailing": "Sailing", "minigame_teleport": "Minigame Teleport",
    "combat_achievements": "Combat Achievement", "chevron": "Arrow", "icon": "Interface", "bonds_pouch": "Bond",
    "tfa": "TFA", "impling": "Impling",
}
# "other" sprites by name prefix -> (category, the start of the name dropped, as the folder is elsewhere).
OTHER = {
    "LOGOUT_": ("Logout", "LOGOUT_"),
    "WORLD_SWITCHER_": ("World", "WORLD_SWITCHER_"),
    "WORLD_FILTER_": ("World", "WORLD_"),
    "MINIMAP_ORB_": ("Minimap", "MINIMAP_"),
    "SPECTATE_ORB_": ("Minimap", ""),
    "WINDOW_": ("Window", "WINDOW_"),
    "MORTIMER_": ("Mortimer", "MORTIMER_"),
}
# Other "other" sprites: "..._ARROW" ones in Arrow, the rest in Other.
OTHER_ARROW = ("Arrow", "")
OTHER_REST = ("Other", "")
# Our own names, by sprite ID, for Resource Packs sprites; None leaves one out.
NAMES = {
    5246: "Fortis Salute (Emote)",
    3563: "Minigames grouping (Tab)",
    1258: None,
}
# Renames of our existing entries, by sprite ID.
RENAMES = {
    5251: "Fortis Salute Locked (Emote)",
    1544: "Armour Other (Hitsplat)",
}
# Resource Packs has its hitsplats commented out (it can't swap them), but they're real sprites: read those lines too.
ENTRY = re.compile(r"^\s*(?://\s*(?=HITSPLAT_))?([A-Z0-9_]+)\(([^,]+),\s*Folder\.([A-Z_]+)", re.M)
REVIEW_SUFFIX = " (resource packs)"
VARIANT = re.compile(r"_(DISABLED|LOCKED|HOVERED|SELECTED|RESIZED|PRESSED|CHECKED|CROSSED)(_|$)|\d$")
CHROME = re.compile(r"BORDER|EDGE|_MIDDLE|LEFT_RIGHT|_FRAME|_TILE|NUMBER_FIELD|TASK_SELECT|SIDE_PANEL|CORNER|CLASP|BACKGROUND|SPINE|DECO|SCROLLBAR")
UPPER = {"GE", "POH", "HC", "XP", "PVP", "TFA", "MVP", "V"}
FIXES = {"Ressurect": "Resurrect", "Sorceresss": "Sorceress's"}


def read(path, url):
    if path:
        with open(path, encoding="utf-8") as file:
            return file.read()
    with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "gmv-sprite-names"})) as response:
        return response.read().decode("utf-8")


# gameval SpriteID: "Class.NAME" -> value (a number, or another constant of the same class).
def gameval_constants(source):
    constants = {}
    owner = None
    for line in source.splitlines():
        match = re.match(r"\tpublic static final class (\w+)", line)
        if match:
            owner = match.group(1)
            continue
        match = re.match(r"\t(\t?)public static final int (\w+) = ([\w-]+);", line)
        if match:
            constants[(owner + "." if match.group(1) else "") + match.group(2)] = match.group(3)
    return constants


def resolve(expression, constants):
    expression = expression.strip().replace("SpriteID.", "")
    if re.fullmatch(r"-?\d+", expression):
        return int(expression)
    value = constants.get(expression)
    if value is None:
        return None
    return int(value) if re.fullmatch(r"-?\d+", value) else resolve(expression.split(".")[0] + "." + value, constants)


def words(name):
    out = []
    for word in name.split("_"):
        word = word.upper() if word in UPPER else word.capitalize()
        out.append(FIXES.get(word, word))
    return " ".join(out)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--resource-packs")
    parser.add_argument("--gameval")
    parser.add_argument("--review", action="store_true")
    args = parser.parse_args()
    suffix = REVIEW_SUFFIX if args.review else ""

    constants = gameval_constants(read(args.gameval, GAMEVAL))
    entries = ENTRY.findall(read(args.resource_packs, RESOURCE_PACKS))
    with open(OURS, encoding="utf-8") as file:
        ours = json.load(file)
    # A previous --review run's entries are added again from scratch.
    sprites = {RENAMES.get(sprite, name): sprite for name, sprite in ours["sprites"].items() if not name.endswith(REVIEW_SUFFIX)}
    ours["sprites"] = sprites
    have = set(sprites.values())

    added, unplaced, clashes, unresolved = [], [], [], []
    for enum, expression, folder in entries:
        folder = folder.lower()
        sprite = resolve(expression, constants)
        if sprite is None:
            unresolved.append(enum)
            continue
        # A hitsplat's trailing digit is part of its name ("Charged 2"), not a variant.
        variant = VARIANT.search(enum.rstrip("0123456789") if folder == "hitsplat" else enum)
        if sprite < 0 or sprite in have or variant or CHROME.search(enum):
            continue
        if folder == "other":
            prefix = next((p for p in OTHER if enum.startswith(p)), None)
            category, dropped = OTHER[prefix] if prefix else OTHER_ARROW if enum.endswith("_ARROW") else OTHER_REST
            if category == OTHER_REST[0]:
                unplaced.append(f"{enum} ({sprite})")
            name = enum[len(dropped):]
        elif folder in CATEGORIES:
            name, category = enum[len(folder) + 1:] if enum.startswith(folder.upper() + "_") else enum, CATEGORIES[folder]
        else:
            continue
        if sprite in NAMES and NAMES[sprite] is None:
            continue
        key = (NAMES.get(sprite) or f"{words(name)} ({category})") + suffix
        if key in sprites:
            clashes.append(f"{key}: ours {sprites[key]}, Resource Packs {sprite}")
            continue
        sprites[key] = sprite
        have.add(sprite)
        added.append(key)

    if CREDIT not in ours["source"]:
        ours["source"] += " Plus " + CREDIT + "."
    sys.stdout.write(json.dumps(ours, indent=2, ensure_ascii=False) + "\n")

    report = sys.stderr
    print(f"Added {len(added)} sprites.", file=report)
    for title, items in (("In (Other): \"other\" sprites without a category (add a prefix to OTHER to place them)", unplaced),
            ("Name clashes, left out", clashes), ("Unresolved (constant missing from gameval SpriteID)", unresolved)):
        if items:
            print(f"\n{title}: {len(items)}", file=report)
            for item in items:
                print("  " + item, file=report)


if __name__ == "__main__":
    main()
