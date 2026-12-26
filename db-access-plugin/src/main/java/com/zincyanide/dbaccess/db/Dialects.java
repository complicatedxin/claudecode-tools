package com.zincyanide.dbaccess.db;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Registry of supported database dialects. MySQL first; others plug in here. */
public final class Dialects {

    private static final Map<String, Dialect> REGISTRY;

    static {
        Map<String, Dialect> m = new HashMap<String, Dialect>();
        m.put("mysql", new MySqlDialect());
        REGISTRY = Collections.unmodifiableMap(m);
    }

    private Dialects() {
    }

    public static Dialect forType(String type) {
        return type == null ? null : REGISTRY.get(type.toLowerCase());
    }
}