package com.groundmarkervariables.variables.meta;

import java.util.List;
import javax.inject.Inject;
import javax.inject.Singleton;

// Every registered MetaVariable -- add a new implementation here as it's built.
@Singleton
public class MetaVariableRegistry {
    private final List<MetaVariable> variables;

    @Inject
    private MetaVariableRegistry(TileColMetaVariable tileCol, HighlightMetaVariable highlight, BorderWidthMetaVariable borderWidth,
        HoverMetaVariable hover, SetGroupMetaVariable setGroup) {
        this.variables = List.of(tileCol, highlight, borderWidth, hover, setGroup);
    }

    public List<MetaVariable> all() {
        return variables;
    }
}
