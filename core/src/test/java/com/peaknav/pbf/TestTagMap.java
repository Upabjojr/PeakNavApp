package com.peaknav.pbf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** A place's tags read through the tile's list answer as the HashMap copy of them did. */
class TestTagMap {

    @Test
    @DisplayName("lookups, size and entries match a HashMap of the same tags")
    void sameAsHashMap() {
        Tag[] tags = {
                new Tag("name", "Monte Baldo"), new Tag("natural", "peak"),
                new Tag("ele", "2218"), new Tag("wikidata", "Q1"),
        };
        Map<String, String> copy = new HashMap<>();
        for (Tag t : tags) {
            copy.put(t.key, t.value);
        }
        TagMap view = new TagMap(Arrays.asList(tags));
        assertEquals(copy, view);
        assertEquals(copy.hashCode(), view.hashCode());
        assertEquals("2218", view.get("ele"));
        assertTrue(view.containsKey("wikidata"));
        assertFalse(view.containsKey("wikipedia"));
        assertNull(view.get("population"));
        assertNull(view.get(null));
    }

    @Test
    @DisplayName("a key given twice counts once, with its last value")
    void repeatedKey() {
        TagMap view = new TagMap(Arrays.asList(
                new Tag("name", "old"), new Tag("ele", "1"), new Tag("name", "new")));
        assertEquals("new", view.get("name"));
        assertEquals(2, view.size());
        Map<String, String> expected = new HashMap<>();
        expected.put("ele", "1");
        expected.put("name", "new");
        assertEquals(expected, view);
    }

    @Test
    @DisplayName("no tags: an empty map")
    void empty() {
        TagMap view = new TagMap(Collections.<Tag>emptyList());
        assertTrue(view.isEmpty());
        assertEquals(0, view.size());
        assertFalse(view.entrySet().iterator().hasNext());
    }
}
