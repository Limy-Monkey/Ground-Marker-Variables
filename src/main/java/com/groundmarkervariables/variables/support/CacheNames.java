/*
 * Ported from Creator's Kit's ItemLoader and NpcLoader (https://github.com/ScreteMonge/creators-kit):
 *
 * BSD 2-Clause License
 *
 * Copyright (c) 2023, ScreteMonge
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package com.groundmarkervariables.variables.support;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import lombok.experimental.UtilityClass;

// An item or NPC definition's raw bytes from the game's cache (see IconNames#scan), read for only what IconNames needs: the
// name; for an item, whether it's a noted copy or a bank placeholder, and Grand Exchange tradeable (visited as head); for
// an NPC, whether it has models and a chathead.
// Every other opcode is skipped by its size in Creator's Kit's loaders. Any thread.
@UtilityClass
class CacheNames {
    private final Charset CP1252 = Charset.forName("windows-1252");
    // By opcode, its values: that many bytes ('0'-'9'), a string (s), a byte count of ints (a) / shorts (b), a short count of
    // shorts (c), a byte then strings until a 0 (o), params (p), 2 / 13 / 15 bytes then a string (x / y / z), an NPC's head
    // icons (q), or 4 / 6 bytes then a byte count of shorts and one more (r / t); '-' is unknown, so not read.
    private final String ITEM_OPS = "-2ss22222s-041100------32321--ssssssssssaa1o45445444444----------0---------2--22----------222222-22244"
        + "44444444222111-----------------------22-------22----------0c--------------------------------------xyz-------------------"
        + "---------------------------p-0----";
    private final String NPC_OPS = "-bs---------1222282-----------sssss-----aa0-----------------baa-----------222222-------------0-2-22011q2"
        + "--r0-0-0--2828t---002-2--00--------------020-------------------------------------------------------------------------"
        + "----------------------------p-xyz--";

    // To visit (id, name, head) unless data has no name, is a noted item, a placeholder or an NPC without models, or has an
    // opcode not known here.
    void read(boolean npc, int id, byte[] data, IconNames.Visit visit) {
        ByteBuffer in = ByteBuffer.wrap(data);
        String name = null;
        boolean models = !npc;
        boolean head = false;
        try {
            for (int op; in.hasRemaining() && (op = in.get() & 0xFF) != 0; ) {
                char code = (npc ? NPC_OPS : ITEM_OPS).charAt(op);
                if (code == '-' || !npc && (op == 98 || op == 149)) {
                    return;
                }
                // An item's: tradeable on the Grand Exchange.
                head |= !npc && op == 65;
                if (code == 's') {
                    String read = string(in);
                    name = op == 2 ? read : name;
                } else if (code == 'a' || code == 'b') {
                    int count = in.get() & 0xFF;
                    models |= count > 0 && (op == 1 || op == 61);
                    head |= npc && count > 0 && (op == 60 || op == 62);
                    skip(in, count * (code == 'a' ? 4 : 2));
                } else if (code == 'c') {
                    skip(in, 2 * (in.getShort() & 0xFFFF));
                } else if (code == 'o') {
                    for (in.get(); in.get() != 0; ) {
                        string(in);
                    }
                } else if (code == 'p') {
                    for (int count = in.get() & 0xFF; count > 0; count--) {
                        int type = in.get();
                        skip(in, 3);
                        if (type == 1) {
                            string(in);
                        } else {
                            skip(in, type == 2 ? 8 : 4);
                        }
                    }
                } else if (code >= 'x') {
                    skip(in, code == 'x' ? 2 : code == 'y' ? 13 : 15);
                    string(in);
                } else if (code == 'q') {
                    for (int bits = in.get() & 0xFF; bits != 0; bits >>= 1) {
                        if ((bits & 1) != 0) {
                            skip(in, in.get(in.position()) < 0 ? 4 : 2);
                            skip(in, (in.get(in.position()) & 0xFF) < 128 ? 1 : 2);
                        }
                    }
                } else if (code == 'r' || code == 't') {
                    skip(in, code == 'r' ? 4 : 6);
                    skip(in, 2 * ((in.get() & 0xFF) + 1));
                } else {
                    skip(in, code - '0');
                }
            }
        } catch (BufferUnderflowException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return;
        }
        if (name != null && models) {
            visit.accept(id, name, head);
        }
    }

    private void skip(ByteBuffer in, int bytes) {
        in.position(in.position() + bytes);
    }

    // A 0-terminated string, as the game's cp1252.
    private String string(ByteBuffer in) {
        int start = in.position();
        while (in.get() != 0) {
            continue;
        }
        return new String(in.array(), start, in.position() - start - 1, CP1252);
    }
}
