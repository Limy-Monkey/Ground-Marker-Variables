package com.groundmarkervariables.variables.meta;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.experimental.UtilityClass;

import com.groundmarkervariables.variables.label.ConditionalVariable;
import com.groundmarkervariables.variables.label.MetronomeLabelVariable;

// {tileCol}, {highlight}, {borderWidth}, {metronome}, {ground}
//
// A marker's label goes through three steps:
// 1. protect() (LabelResolver#prepareMarker)
//     - Find all protected variables (listed above).
//     - Loop outwards through all containing variables { }
//     - Check if conditions are based on {group}, replace protected variable with placeholder
// 2. LabelResolver#resolve:
//     - Processes conditions and variables, using those placeholders
// 3. restore() (LabelResolver#resolveMarker):
//     - Look through resolved text
//     - Find placeholders from step 1
//     - Only run protected variable code on placeholders that made it through
//
// These steps of course block the basic "{cond ? {tileCol}}"
// It also blocks more complex "{metronome{lvl_attack}}" obfuscation attempts
//
// {ground[@dir]} and {/ground} only apply where those may too, around content with no conditional (?, || or &&) but one on
// {group} alone. Others are removed before resolving (stripGround()), leaving their content as normal label text.
@UtilityClass
public final class TileMetaGuard {
    private final List<Pattern> TILE_META = List.of(TileColMetaVariable.ARGS.pattern(), HighlightMetaVariable.ARGS.pattern(),
        BorderWidthMetaVariable.ARGS.pattern(), MetronomeLabelVariable.ARGS.pattern());
    private final char PLACEHOLDER_START = '';
    private final char PLACEHOLDER_END = '';
    private final Pattern COMPARISON = Pattern.compile("(.+?)\\s*(==|!=|<=|>=|<|>)\\s*(.*)");
    private final Pattern GROUP = Pattern.compile("group\\s+[^{}?:<>=!,|&()]+", Pattern.CASE_INSENSITIVE);

    // isVariable: whether text resolves as a variable, so a comparison against it isn't on {group} alone.
    public String protect(String label, List<String> tokens, Predicate<String> isVariable) {
        List<int[]> allowed = new ArrayList<>();
        for (Pattern pattern : TILE_META) {
            Matcher matcher = pattern.matcher(label);
            while (matcher.find()) {
                if (allowed(label, matcher.start(), isVariable)) {
                    allowed.add(new int[] {matcher.start(), matcher.end()});
                }
            }
        }
        allowed.sort((a, b) -> Integer.compare(a[0], b[0]));

        StringBuilder out = new StringBuilder();
        int last = 0;
        for (int[] range : allowed) {
            out.append(label, last, range[0]).append(PLACEHOLDER_START).append(tokens.size()).append(PLACEHOLDER_END);
            tokens.add(label.substring(range[0], range[1]));
            last = range[1];
        }
        return out.append(label.substring(last)).toString();
    }

    public String restore(String resolved, List<String> tokens) {
        if (resolved == null) {
            return null;
        }

        for (Pattern pattern : TILE_META) {
            resolved = pattern.matcher(resolved).replaceAll("");
        }
        return putBack(resolved, tokens, PLACEHOLDER_START, PLACEHOLDER_END);
    }

    // The {ground} tags not allowed (see above) removed. isVariable: as protect().
    public String stripGround(String label, Predicate<String> isVariable) {
        if (label == null || !GroundIcons.TAG.matcher(label).find()) {
            return label;
        }

        // Tags as {start, end, open}, split by whether they're outside every token (or {group}-only conditions).
        List<int[]> topLevel = new ArrayList<>();
        List<int[]> removed = new ArrayList<>();
        Matcher tag = GroundIcons.TAG.matcher(label);
        int depth = 0;
        for (int i = 0; i < label.length(); i++) {
            char c = label.charAt(i);
            if (c == '{') {
                tag.region(i, label.length());
                if (tag.lookingAt()) {
                    int[] found = {i, tag.end(), label.charAt(i + 1) == '/' ? 0 : 1};
                    (depth == 0 || allowed(label, i, isVariable) ? topLevel : removed).add(found);
                    i = tag.end() - 1;
                    continue;
                }
                depth++;
            } else if (c == '}' && depth > 0) {
                depth--;
            }
        }

        // A block runs from an open tag to the next close (or the end), as GroundIcons reads it.
        for (int k = 0; k < topLevel.size(); k++) {
            if (topLevel.get(k)[2] != 1) {
                continue;
            }
            int last = k;
            while (last < topLevel.size() - 1 && topLevel.get(last)[2] != 0) {
                last++;
            }
            int end = topLevel.get(last)[2] == 0 ? topLevel.get(last)[0] : label.length();
            if (hasConditional(label, topLevel.get(k)[1], end, isVariable)) {
                removed.addAll(topLevel.subList(k, last + 1));
            }
            k = last;
        }

        if (removed.isEmpty()) {
            return label;
        }
        removed.sort((a, b) -> Integer.compare(a[0], b[0]));
        StringBuilder out = new StringBuilder();
        int last = 0;
        for (int[] range : removed) {
            out.append(label, last, range[0]);
            last = range[1];
        }
        return out.append(label.substring(last)).toString();
    }

    // A {<condition> ? <branches>} or {a || b} / {a && b} token not on {group} alone, at any depth, between from and to.
    private boolean hasConditional(String label, int from, int to, Predicate<String> isVariable) {
        for (int i = from; i < to; i++) {
            if (label.charAt(i) != '{') {
                continue;
            }
            int close = ConditionalVariable.matchingBrace(label, i);
            if (close < 0) {
                continue;
            }
            String inner = label.substring(i + 1, close);
            int question = topLevelQuestion(inner);
            boolean conditional = question > 0 && !inner.substring(0, question).trim().isEmpty() && !inner.substring(question + 1).trim().isEmpty();
            if (conditional ? !groupOnly(inner.substring(0, question), isVariable)
                : (ConditionalVariable.topLevel(inner, 0, "||") >= 0 || ConditionalVariable.topLevel(inner, 0, "&&") >= 0)
                && !groupOnly(inner, isVariable)) {
                return true;
            }
        }
        return false;
    }

    // True if every token enclosing pos is a condition on {group} alone, with pos in a branch.
    private boolean allowed(String label, int pos, Predicate<String> isVariable) {
        Deque<Integer> open = new ArrayDeque<>();
        for (int i = 0; i < pos; i++) {
            char c = label.charAt(i);
            if (c == '{') {
                open.push(i);
            } else if (c == '}' && !open.isEmpty()) {
                open.pop();
            }
        }

        for (int start : open) {
            int close = ConditionalVariable.matchingBrace(label, start);
            if (close < 0) {
                return false;
            }

            String inner = label.substring(start + 1, close);
            int question = topLevelQuestion(inner);
            if (question < 0 || start + 1 + question > pos || !groupOnly(inner.substring(0, question), isVariable)) {
                return false;
            }
        }
        return true;
    }

    // Each &&/|| part is "group <name>", or one compared with a literal (or [list]).
    private boolean groupOnly(String condition, Predicate<String> isVariable) {
        if (condition.contains("{")) {
            return false;
        }

        for (String part : condition.split("&&|\\|\\|")) {
            String leaf = part.replace('(', ' ').replace(')', ' ').trim();
            Matcher comparison = COMPARISON.matcher(leaf);
            boolean compared = comparison.matches();
            if (!GROUP.matcher(compared ? comparison.group(1).trim() : leaf).matches()) {
                return false;
            }

            String value = compared ? comparison.group(3).trim() : "";
            if (!value.startsWith("[") && !value.isEmpty() && isVariable.test(value)) {
                return false;
            }
        }
        return true;
    }

    private int topLevelQuestion(String text) {
        return ConditionalVariable.topLevel(text, 0, "?");
    }

    // Each placeholder (start, its index in parts, end) back to its part; last first, as one may hold an earlier one's.
    public String putBack(String text, List<String> parts, char start, char end) {
        for (int i = parts.size() - 1; i >= 0; i--) {
            text = text.replace(start + String.valueOf(i) + end, parts.get(i));
        }
        return text;
    }
}
