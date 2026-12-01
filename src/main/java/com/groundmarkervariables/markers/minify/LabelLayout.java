package com.groundmarkervariables.markers.minify;

import com.groundmarkervariables.variables.label.ConditionalVariable;
import javax.inject.Inject;
import lombok.RequiredArgsConstructor;

// A published "gmv" label over indented lines: long conditionals open blocks. Breaks come only before non-whitespace, so
// reading drops them (see MarkerMinifier#normalizeStrings).
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class LabelLayout {
    private static final int WIDTH = 80;

    private final ConditionalVariable conditional;

    public String layout(String label) {
        if (label.length() <= WIDTH) {
            return label;
        }
        StringBuilder out = new StringBuilder();
        // Inside its marker's line.
        items(label, 1, out);
        return out.toString();
    }

    // text's {...} tokens and the text between, from the current line, which a top-level \n ends.
    private void items(String text, int indent, StringBuilder out) {
        int depth = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{' && depth++ == 0) {
                append(out, text.substring(start, i));
                start = i;
            } else if (c == '}' && depth > 0 && --depth == 0) {
                token(text.substring(start, i + 1), indent, out);
                start = i + 1;
            } else if (depth == 0 && text.startsWith("\\n", i) && i + 2 < text.length()) {
                append(out, text.substring(start, i + 2));
                start = ++i + 1;
                newline(out, indent);
            }
        }
        append(out, text.substring(start));
    }

    private void token(String token, int indent, StringBuilder out) {
        String inner = token.substring(1, token.length() - 1);
        int question = ConditionalVariable.topLevel(inner, 0, "?");
        if (out.length() - out.lastIndexOf("\n") + token.length() <= WIDTH || inner.indexOf('?') < 0) {
            append(out, token);
            return;
        }
        int split = question < 0 ? inner.indexOf('{') : question + 1;
        int colon = question < 0 ? -1 : conditional.colon(inner, split);
        String body = inner.substring(split, colon < 0 ? inner.length() : colon);
        newline(out, indent);
        append(out, "{" + inner.substring(0, split));
        block(body, indent, out);
        if (colon >= 0) {
            // An empty true branch keeps its ":" on the "?" line.
            if (!body.isBlank()) {
                newline(out, indent);
            }
            append(out, ":");
            block(inner.substring(colon + 1), indent, out);
        }
        newline(out, indent);
        append(out, "}");
    }

    private void block(String text, int indent, StringBuilder out) {
        if (!text.isBlank()) {
            newline(out, indent + 1);
        }
        items(text, indent + 1, out);
    }

    // A new line, unless the current one is still empty.
    private static void newline(StringBuilder out, int indent) {
        int last = out.lastIndexOf("\n");
        if (out.substring(last + 1).isBlank()) {
            if (last < 0) {
                return;
            }
            out.setLength(last);
        }
        out.append('\n').append("  ".repeat(indent));
    }

    // Whitespace can't start a line (reading would drop it with the break), so it ends the line before.
    private static void append(StringBuilder out, String text) {
        int last = out.lastIndexOf("\n");
        if (last >= 0 && out.substring(last + 1).isBlank()) {
            String rest = text.stripLeading();
            out.insert(last, text.substring(0, text.length() - rest.length()));
            text = rest;
        }
        out.append(text);
    }
}
